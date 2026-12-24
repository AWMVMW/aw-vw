"""面板账号、登录会话与设备独立 Token。

设计要点：
- 面板端强制用账号密码登录，登录后拿到短期会话 token（默认 12 小时），WS 用这个 token 连接。
- 设备端每台设备有自己的 Token；首次接入用全局注册密钥（CONNECT_KEY）换取，
  之后用 Token 连接。旧版本 App 仍带 key，服务端保留兼容但会标成 legacy。
- 密码只存 PBKDF2 哈希；会话和 Token 只存 SHA-256，数据库泄露也拿不到明文。
"""
from __future__ import annotations

import hashlib
import hmac
import os
import secrets
import sqlite3
import threading
from datetime import datetime, timedelta
from typing import Optional

BASE_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
DATA_DIR = os.path.join(BASE_DIR, "data")
DB_PATH = os.path.join(DATA_DIR, "remote_manager.db")

SESSION_HOURS = int(os.getenv("PANEL_SESSION_HOURS", "12"))
ADMIN_USER = os.getenv("PANEL_ADMIN_USER", "admin")
ADMIN_PASSWORD = os.getenv("PANEL_ADMIN_PASSWORD", "12345678")

_PBKDF2_ROUNDS = 120_000
_lock = threading.RLock()

# 登录失败限流：{(ip or username): [失败时间戳...]}
_fail_buckets: dict[str, list[float]] = {}
MAX_FAILS = 5
FAIL_WINDOW_SEC = 300


def _connect() -> sqlite3.Connection:
    os.makedirs(DATA_DIR, exist_ok=True)
    conn = sqlite3.connect(DB_PATH, check_same_thread=False)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode=WAL")
    return conn


def init_db() -> None:
    with _lock:
        conn = _connect()
        try:
            conn.executescript(
                """
                CREATE TABLE IF NOT EXISTS panel_accounts (
                    username TEXT PRIMARY KEY,
                    pwd_hash TEXT NOT NULL,
                    salt TEXT NOT NULL,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL
                );

                CREATE TABLE IF NOT EXISTS panel_sessions (
                    token_hash TEXT PRIMARY KEY,
                    username TEXT NOT NULL,
                    created_at TEXT NOT NULL,
                    expires_at TEXT NOT NULL
                );

                CREATE TABLE IF NOT EXISTS device_tokens (
                    device_id TEXT PRIMARY KEY,
                    token_hash TEXT NOT NULL,
                    created_at TEXT NOT NULL,
                    last_seen TEXT,
                    legacy INTEGER NOT NULL DEFAULT 0
                );
                """
            )
            # 账号资料列（老库平滑补列）
            existing = {r["name"] for r in conn.execute("PRAGMA table_info(panel_accounts)").fetchall()}
            for col, ddl in (
                ("display_name", "ALTER TABLE panel_accounts ADD COLUMN display_name TEXT"),
                ("avatar", "ALTER TABLE panel_accounts ADD COLUMN avatar TEXT"),
                ("email", "ALTER TABLE panel_accounts ADD COLUMN email TEXT"),
            ):
                if col not in existing:
                    conn.execute(ddl)
            conn.commit()
            row = conn.execute("SELECT username FROM panel_accounts WHERE username = ?", (ADMIN_USER,)).fetchone()
            if row is None:
                salt = secrets.token_hex(16)
                conn.execute(
                    "INSERT INTO panel_accounts (username, pwd_hash, salt, created_at, updated_at) VALUES (?,?,?,?,?)",
                    (ADMIN_USER, _hash_password(ADMIN_PASSWORD, salt), salt, _now(), _now()),
                )
                conn.commit()
        finally:
            conn.close()


def _now() -> str:
    return datetime.now().isoformat(timespec="seconds")


def _hash_password(password: str, salt: str) -> str:
    return hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), bytes.fromhex(salt), _PBKDF2_ROUNDS).hex()


def _hash_token(token: str) -> str:
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


# ==================== 面板登录 ====================

def login(username: str, password: str, client_key: str = "") -> tuple[Optional[str], str]:
    """成功返回 (token, "")，失败返回 (None, 原因)。"""
    username = (username or "").strip()
    bucket = client_key or username
    now = datetime.now().timestamp()
    with _lock:
        fails = [t for t in _fail_buckets.get(bucket, []) if now - t < FAIL_WINDOW_SEC]
        if len(fails) >= MAX_FAILS:
            _fail_buckets[bucket] = fails
            return None, "登录失败次数过多，请 5 分钟后再试"
        _fail_buckets[bucket] = fails

    conn = _connect()
    try:
        row = conn.execute("SELECT * FROM panel_accounts WHERE username = ?", (username,)).fetchone()
        if row is None or not hmac.compare_digest(
            _hash_password(password or "", row["salt"]), row["pwd_hash"]
        ):
            with _lock:
                _fail_buckets.setdefault(bucket, []).append(now)
            return None, "用户名或密码不正确"

        token = secrets.token_urlsafe(32)
        expires = (datetime.now() + timedelta(hours=SESSION_HOURS)).isoformat(timespec="seconds")
        conn.execute(
            "INSERT INTO panel_sessions (token_hash, username, created_at, expires_at) VALUES (?,?,?,?)",
            (_hash_token(token), username, _now(), expires),
        )
        conn.execute("DELETE FROM panel_sessions WHERE expires_at < ?", (_now(),))
        conn.commit()
        with _lock:
            _fail_buckets.pop(bucket, None)
        return token, expires
    finally:
        conn.close()


def verify_session(token: str) -> Optional[str]:
    if not token:
        return None
    conn = _connect()
    try:
        row = conn.execute(
            "SELECT username, expires_at FROM panel_sessions WHERE token_hash = ?", (_hash_token(token),)
        ).fetchone()
        if row is None:
            return None
        if row["expires_at"] < _now():
            return None
        return row["username"]
    finally:
        conn.close()


def logout(token: str) -> None:
    if not token:
        return
    conn = _connect()
    try:
        conn.execute("DELETE FROM panel_sessions WHERE token_hash = ?", (_hash_token(token),))
        conn.commit()
    finally:
        conn.close()


# ==================== 设备 Token ====================

def issue_device_token(device_id: str) -> str:
    """首次注册或重装后重新注册时下发新 Token；旧 Token 立即失效。"""
    token = secrets.token_urlsafe(32)
    conn = _connect()
    try:
        conn.execute(
            """
            INSERT INTO device_tokens (device_id, token_hash, created_at, last_seen, legacy)
            VALUES (?,?,?,?,0)
            ON CONFLICT(device_id) DO UPDATE SET token_hash=excluded.token_hash, legacy=0
            """,
            (device_id, _hash_token(token), _now(), _now()),
        )
        conn.commit()
        return token
    finally:
        conn.close()


def verify_device(device_id: str, token: str, legacy_key: str, connect_key: str) -> Optional[str]:
    """返回校验方式：'token' / 'legacy' / None。"""
    if token:
        conn = _connect()
        try:
            row = conn.execute(
                "SELECT token_hash FROM device_tokens WHERE device_id = ?", (device_id,)
            ).fetchone()
            if row is not None and hmac.compare_digest(row["token_hash"], _hash_token(token)):
                conn.execute(
                    "UPDATE device_tokens SET last_seen = ?, legacy = 0 WHERE device_id = ?",
                    (_now(), device_id),
                )
                conn.commit()
                return "token"
        finally:
            conn.close()

    if legacy_key and hmac.compare_digest(legacy_key, connect_key):
        # 兼容旧版 App：允许用全局密钥接入，但标记成 legacy，面板会提示升级
        conn = _connect()
        try:
            conn.execute(
                """
                INSERT INTO device_tokens (device_id, token_hash, created_at, last_seen, legacy)
                VALUES (?,?,?,?,1)
                ON CONFLICT(device_id) DO UPDATE SET last_seen=excluded.last_seen, legacy=1
                """,
                (device_id, _hash_token("legacy"), _now(), _now()),
            )
            conn.commit()
        finally:
            conn.close()
        return "legacy"

    return None


def device_legacy_flags() -> dict[str, bool]:
    conn = _connect()
    try:
        rows = conn.execute("SELECT device_id, legacy FROM device_tokens").fetchall()
        return {row["device_id"]: bool(row["legacy"]) for row in rows}
    finally:
        conn.close()


def verify_password(username: str, password: str) -> bool:
    conn = _connect()
    try:
        row = conn.execute("SELECT * FROM panel_accounts WHERE username = ?", (username,)).fetchone()
        if row is None:
            return False
        return hmac.compare_digest(_hash_password(password or "", row["salt"]), row["pwd_hash"])
    finally:
        conn.close()


def set_admin_password(username: str, new_password: str) -> None:
    salt = secrets.token_hex(16)
    conn = _connect()
    try:
        conn.execute(
            "UPDATE panel_accounts SET pwd_hash = ?, salt = ?, updated_at = ? WHERE username = ?",
            (_hash_password(new_password, salt), salt, _now(), username),
        )
        conn.execute("DELETE FROM panel_sessions WHERE username = ?", (username,))
        conn.commit()
    finally:
        conn.close()


# ==================== 账号资料（显示名 / 头像 / 邮箱） ====================

DEFAULT_AVATARS = ["🦊", "🐼", "🐯", "🐧", "🦉", "🐬", "🚀", "🛠️", "🌙", "🐨", "🦄", "🌵"]
MAX_AVATAR_LEN = 1_400_000  # 头像存本地库，限制在约 1MB 原图对应的 data URL 以内


def get_profile(username: str) -> Optional[dict]:
    conn = _connect()
    try:
        row = conn.execute(
            "SELECT username, display_name, avatar, email, created_at, updated_at "
            "FROM panel_accounts WHERE username = ?",
            (username,),
        ).fetchone()
        if row is None:
            return None
        return {
            "username": row["username"],
            "display_name": row["display_name"] or row["username"],
            "avatar": row["avatar"] or "🦊",
            "email": row["email"] or "",
            "created_at": row["created_at"],
            "updated_at": row["updated_at"],
        }
    finally:
        conn.close()


def update_profile(
    username: str,
    display_name: Optional[str] = None,
    avatar: Optional[str] = None,
    email: Optional[str] = None,
) -> dict:
    """只更新传入的字段；头像支持 emoji 或 data:image/...base64 小图。"""
    sets, params = [], []
    if display_name is not None:
        name = display_name.strip()[:24]
        sets.append("display_name = ?")
        params.append(name or username)
    if avatar is not None:
        av = avatar.strip()
        if len(av) > MAX_AVATAR_LEN:
            raise ValueError("头像文件过大，请换小一点的图片（1MB 以内）")
        sets.append("avatar = ?")
        params.append(av)
    if email is not None:
        mail = email.strip()[:120]
        if mail and ("@" not in mail or "." not in mail.split("@")[-1]):
            raise ValueError("邮箱格式不正确")
        sets.append("email = ?")
        params.append(mail)
    if not sets:
        return get_profile(username) or {}
    sets.append("updated_at = ?")
    params.append(_now())
    params.append(username)
    conn = _connect()
    try:
        conn.execute(f"UPDATE panel_accounts SET {', '.join(sets)} WHERE username = ?", params)
        conn.commit()
    finally:
        conn.close()
    return get_profile(username) or {}


def change_username(old_username: str, new_username: str, password: str) -> tuple[bool, str]:
    """改登录名，同时把现有会话迁到新名字上（不断线）。"""
    new_username = (new_username or "").strip()
    if not new_username:
        return False, "新账号名不能为空"
    if not new_username.replace("_", "").replace("-", "").replace(".", "").isalnum():
        return False, "账号名只能包含字母、数字、下划线、短横线和点"
    if len(new_username) > 32:
        return False, "账号名不能超过 32 位"
    if new_username == old_username:
        return False, "新账号名与当前相同"

    conn = _connect()
    try:
        row = conn.execute("SELECT * FROM panel_accounts WHERE username = ?", (old_username,)).fetchone()
        if row is None:
            return False, "账号不存在"
        if not hmac.compare_digest(_hash_password(password or "", row["salt"]), row["pwd_hash"]):
            return False, "密码不正确"
        if conn.execute("SELECT 1 FROM panel_accounts WHERE username = ?", (new_username,)).fetchone():
            return False, "这个账号名已被占用"
        conn.execute(
            "INSERT INTO panel_accounts (username, pwd_hash, salt, created_at, updated_at, display_name, avatar, email) "
            "VALUES (?,?,?,?,?,?,?,?)",
            (
                new_username, row["pwd_hash"], row["salt"], row["created_at"], _now(),
                row["display_name"], row["avatar"], row["email"],
            ),
        )
        conn.execute("DELETE FROM panel_accounts WHERE username = ?", (old_username,))
        conn.execute("UPDATE panel_sessions SET username = ? WHERE username = ?", (new_username, old_username))
        conn.commit()
        return True, new_username
    finally:
        conn.close()


def operator_badge(username: str) -> dict:
    """给设备下发的“谁在控制”标识。"""
    p = get_profile(username) or {}
    return {
        "username": username,
        "display_name": p.get("display_name") or username,
        "avatar": p.get("avatar") or "🦊",
    }
