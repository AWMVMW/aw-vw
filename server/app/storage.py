"""持久化审计日志与可靠命令状态。

当前使用 SQLite 单文件，适合单机/小规模群控；后续迁移 PostgreSQL 时只需替换本模块。
"""
from __future__ import annotations

import json
import os
import sqlite3
import threading
from datetime import datetime, timedelta
from typing import Any

BASE_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
DATA_DIR = os.path.join(BASE_DIR, "data")
DB_PATH = os.path.join(DATA_DIR, "remote_manager.db")

_lock = threading.RLock()
_conn: sqlite3.Connection | None = None


def now_iso() -> str:
    return datetime.now().isoformat(timespec="seconds")


def _connect() -> sqlite3.Connection:
    global _conn
    if _conn is not None:
        return _conn

    os.makedirs(DATA_DIR, exist_ok=True)
    conn = sqlite3.connect(DB_PATH, check_same_thread=False)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode=WAL")
    conn.execute("PRAGMA foreign_keys=ON")
    _conn = conn
    init_db()
    return conn


def init_db() -> None:
    with _lock:
        conn = _connect() if _conn is None else _conn
        conn.executescript(
            """
            CREATE TABLE IF NOT EXISTS command_records (
                row_id TEXT PRIMARY KEY,
                command_id TEXT NOT NULL,
                device_id TEXT NOT NULL,
                command_json TEXT NOT NULL,
                status TEXT NOT NULL,
                attempts INTEGER NOT NULL DEFAULT 0,
                result_json TEXT,
                error TEXT,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                delivered_at TEXT,
                acked_at TEXT,
                completed_at TEXT
            );

            CREATE INDEX IF NOT EXISTS idx_commands_command_id
                ON command_records(command_id);
            CREATE INDEX IF NOT EXISTS idx_commands_device_time
                ON command_records(device_id, created_at DESC);
            CREATE INDEX IF NOT EXISTS idx_commands_status_updated
                ON command_records(status, updated_at);

            CREATE TABLE IF NOT EXISTS audit_events (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                ts TEXT NOT NULL,
                device_id TEXT,
                command_id TEXT,
                level TEXT NOT NULL DEFAULT 'info',
                event TEXT NOT NULL,
                detail_json TEXT
            );

            CREATE INDEX IF NOT EXISTS idx_audit_time
                ON audit_events(id DESC);
            CREATE INDEX IF NOT EXISTS idx_audit_device_time
                ON audit_events(device_id, id DESC);

            CREATE TABLE IF NOT EXISTS device_profiles (
                device_id TEXT PRIMARY KEY,
                device_type TEXT,
                device_name TEXT,
                brand TEXT,
                model TEXT,
                android_version TEXT,
                app_version TEXT,
                app_code TEXT,
                status_json TEXT,
                permissions_json TEXT,
                capabilities_json TEXT,
                registered_json TEXT,
                group_id TEXT,
                notes TEXT,
                legacy INTEGER NOT NULL DEFAULT 0,
                first_seen TEXT NOT NULL,
                last_seen TEXT,
                last_heartbeat TEXT
            );

            CREATE INDEX IF NOT EXISTS idx_device_profiles_seen
                ON device_profiles(last_seen DESC);
            """
        )
        conn.commit()


def _json_dumps(value: Any) -> str:
    try:
        return json.dumps(value, ensure_ascii=False, default=str)
    except Exception:
        return json.dumps({"_serialization_error": str(value)})


def add_event(
    event: str,
    *,
    device_id: str = "",
    command_id: str = "",
    level: str = "info",
    detail: Any = None,
) -> None:
    """写入一条审计事件。审计失败不应影响 WebSocket 主流程。"""
    try:
        with _lock:
            conn = _connect()
            conn.execute(
                """
                INSERT INTO audit_events
                    (ts, device_id, command_id, level, event, detail_json)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                (
                    now_iso(),
                    device_id or "",
                    command_id or "",
                    level,
                    event,
                    _json_dumps(detail if detail is not None else {}),
                ),
            )
            conn.commit()
    except Exception:
        pass


def create_command(
    row_id: str,
    command_id: str,
    device_id: str,
    command: dict[str, Any],
    *,
    status: str = "queued",
) -> None:
    ts = now_iso()
    with _lock:
        conn = _connect()
        conn.execute(
            """
            INSERT OR REPLACE INTO command_records (
                row_id, command_id, device_id, command_json, status, attempts,
                created_at, updated_at
            ) VALUES (?, ?, ?, ?, ?, 0, ?, ?)
            """,
            (row_id, command_id, device_id, _json_dumps(command), status, ts, ts),
        )
        conn.commit()


def update_command_status(
    row_id: str,
    status: str,
    *,
    attempts: int | None = None,
    error: str | None = None,
    result: Any = None,
    mark_delivered: bool = False,
    mark_acked: bool = False,
    mark_completed: bool = False,
) -> None:
    fields = ["status = ?", "updated_at = ?"]
    params: list[Any] = [status, now_iso()]

    if attempts is not None:
        fields.append("attempts = ?")
        params.append(int(attempts))
    if error is not None:
        fields.append("error = ?")
        params.append(error[:2000])
    if result is not None:
        fields.append("result_json = ?")
        params.append(_json_dumps(result))
    if mark_delivered:
        fields.append("delivered_at = COALESCE(delivered_at, ?)")
        params.append(now_iso())
    if mark_acked:
        fields.append("acked_at = COALESCE(acked_at, ?)")
        params.append(now_iso())
    if mark_completed:
        fields.append("completed_at = ?")
        params.append(now_iso())

    params.append(row_id)
    with _lock:
        conn = _connect()
        conn.execute(
            f"UPDATE command_records SET {', '.join(fields)} WHERE row_id = ?",
            params,
        )
        conn.commit()


def get_command(row_id: str) -> dict[str, Any] | None:
    with _lock:
        conn = _connect()
        row = conn.execute(
            "SELECT * FROM command_records WHERE row_id = ?", (row_id,)
        ).fetchone()
        return _row_to_dict(row) if row else None


def list_stale_unacked(seconds: int, max_attempts: int) -> list[dict[str, Any]]:
    cutoff = (datetime.now() - timedelta(seconds=seconds)).isoformat(timespec="seconds")
    with _lock:
        conn = _connect()
        rows = conn.execute(
            """
            SELECT * FROM command_records
            WHERE status = 'delivered'
              AND acked_at IS NULL
              AND attempts < ?
              AND updated_at < ?
            ORDER BY updated_at ASC
            LIMIT 50
            """,
            (max_attempts, cutoff),
        ).fetchall()
        return [_row_to_dict(row) for row in rows]


def expire_without_result(seconds: int) -> int:
    cutoff = (datetime.now() - timedelta(seconds=seconds)).isoformat(timespec="seconds")
    with _lock:
        conn = _connect()
        cur = conn.execute(
            """
            UPDATE command_records
            SET status = 'timeout',
                error = COALESCE(error, '设备已接收但未在超时时间内返回结果'),
                updated_at = ?,
                completed_at = COALESCE(completed_at, ?)
            WHERE status IN ('delivered', 'acked')
              AND updated_at < ?
            """,
            (now_iso(), now_iso(), cutoff),
        )
        conn.commit()
        return cur.rowcount


def list_commands(limit: int = 100, device_id: str = "") -> list[dict[str, Any]]:
    limit = max(1, min(int(limit or 100), 500))
    with _lock:
        conn = _connect()
        if device_id:
            rows = conn.execute(
                """
                SELECT * FROM command_records
                WHERE device_id = ?
                ORDER BY created_at DESC, row_id DESC
                LIMIT ?
                """,
                (device_id, limit),
            ).fetchall()
        else:
            rows = conn.execute(
                """
                SELECT * FROM command_records
                ORDER BY created_at DESC, row_id DESC
                LIMIT ?
                """,
                (limit,),
            ).fetchall()
        return [_row_to_dict(row) for row in rows]


def list_events(limit: int = 100, device_id: str = "") -> list[dict[str, Any]]:
    limit = max(1, min(int(limit or 100), 500))
    with _lock:
        conn = _connect()
        if device_id:
            rows = conn.execute(
                """
                SELECT * FROM audit_events
                WHERE device_id = ?
                ORDER BY id DESC
                LIMIT ?
                """,
                (device_id, limit),
            ).fetchall()
        else:
            rows = conn.execute(
                "SELECT * FROM audit_events ORDER BY id DESC LIMIT ?",
                (limit,),
            ).fetchall()
        return [_row_to_dict(row) for row in rows]


def _row_to_dict(row: sqlite3.Row) -> dict[str, Any]:
    item = dict(row)
    for key in ("command_json", "result_json", "detail_json"):
        raw = item.get(key)
        if isinstance(raw, str) and raw:
            try:
                item[key.removesuffix("_json")] = json.loads(raw)
            except Exception:
                item[key.removesuffix("_json")] = None
    return item


# ==================== 设备档案 ====================

# 允许由设备上报直接写入的标量字段；group_id/notes 等运营字段不在此列，避免被上报覆盖。
_PROFILE_SCALAR_COLUMNS = (
    "device_type",
    "device_name",
    "brand",
    "model",
    "android_version",
    "app_version",
    "app_code",
)


def _loads_json(raw: Any) -> Any:
    if isinstance(raw, str) and raw:
        try:
            return json.loads(raw)
        except Exception:
            return None
    return None


def _profile_row_to_dict(row: sqlite3.Row) -> dict[str, Any]:
    item = dict(row)
    for key in ("status_json", "permissions_json", "capabilities_json", "registered_json"):
        raw = item.pop(key, None)
        item[key.removesuffix("_json")] = _loads_json(raw)
    item["legacy"] = bool(item.get("legacy"))
    return item


def touch_device(device_id: str) -> None:
    """设备建立连接时刷新最后在线时间；档案不存在则先建最小行。"""
    if not device_id:
        return
    ts = now_iso()
    with _lock:
        conn = _connect()
        conn.execute(
            """
            INSERT INTO device_profiles (device_id, first_seen, last_seen)
            VALUES (?, ?, ?)
            ON CONFLICT(device_id) DO UPDATE SET last_seen = excluded.last_seen
            """,
            (device_id, ts, ts),
        )
        conn.commit()


def record_device_registration(
    device_id: str,
    *,
    fields: dict[str, Any] | None = None,
    raw: dict[str, Any] | None = None,
    legacy: bool | None = None,
) -> None:
    """注册/重连上报：更新型号、版本等标量档案与原始注册报文。"""
    if not device_id:
        return
    fields = fields or {}
    ts = now_iso()

    sets = ["last_seen = ?", "last_heartbeat = ?", "registered_json = ?"]
    params: list[Any] = [ts, ts, _json_dumps(raw or {})]

    for col in _PROFILE_SCALAR_COLUMNS:
        value = fields.get(col)
        if value not in (None, ""):
            sets.append(f"{col} = ?")
            params.append(str(value)[:200])

    if legacy is not None:
        sets.append("legacy = ?")
        params.append(1 if legacy else 0)

    params.append(device_id)
    with _lock:
        conn = _connect()
        conn.execute(
            "INSERT OR IGNORE INTO device_profiles (device_id, first_seen) VALUES (?, ?)",
            (device_id, ts),
        )
        conn.execute(
            f"UPDATE device_profiles SET {', '.join(sets)} WHERE device_id = ?",
            params,
        )
        conn.commit()


def record_device_heartbeat(device_id: str, status: dict[str, Any] | None) -> None:
    """心跳/状态快照：与已有 status_json 做一层合并，只更新本次携带的指标。"""
    if not device_id:
        return
    patch = status if isinstance(status, dict) else {}
    ts = now_iso()
    with _lock:
        conn = _connect()
        conn.execute(
            "INSERT OR IGNORE INTO device_profiles (device_id, first_seen) VALUES (?, ?)",
            (device_id, ts),
        )
        row = conn.execute(
            "SELECT status_json FROM device_profiles WHERE device_id = ?",
            (device_id,),
        ).fetchone()
        merged: dict[str, Any] = {}
        if row is not None:
            previous = _loads_json(row["status_json"])
            if isinstance(previous, dict):
                merged.update(previous)
        merged.update(patch)
        conn.execute(
            """
            UPDATE device_profiles
            SET last_seen = ?, last_heartbeat = ?, status_json = ?
            WHERE device_id = ?
            """,
            (ts, ts, _json_dumps(merged), device_id),
        )
        conn.commit()


def get_device_profile(device_id: str) -> dict[str, Any] | None:
    with _lock:
        conn = _connect()
        row = conn.execute(
            "SELECT * FROM device_profiles WHERE device_id = ?",
            (device_id,),
        ).fetchone()
        return _profile_row_to_dict(row) if row else None


def list_device_profiles() -> list[dict[str, Any]]:
    with _lock:
        conn = _connect()
        rows = conn.execute(
            "SELECT * FROM device_profiles ORDER BY last_seen DESC, device_id ASC"
        ).fetchall()
        return [_profile_row_to_dict(row) for row in rows]


def load_device_info_cache() -> dict[str, dict[str, Any]]:
    """服务重启后把持久化档案恢复成面板使用的扁平 device_info 结构。

    在线与否仍以 active_connections（WebSocket 实际连接）为准，这里只恢复资料与最后快照。
    """
    cache: dict[str, dict[str, Any]] = {}
    for profile in list_device_profiles():
        info: dict[str, Any] = {}
        for col in _PROFILE_SCALAR_COLUMNS:
            if profile.get(col):
                info[col] = profile[col]
        status = profile.get("status")
        if isinstance(status, dict):
            info.update(status)
        if profile.get("last_heartbeat"):
            info["last_heartbeat"] = profile["last_heartbeat"]
        if profile.get("first_seen"):
            info.setdefault("registered_at", profile["first_seen"])
        if profile.get("legacy"):
            info["legacy"] = True
        cache[profile["device_id"]] = info
    return cache


init_db()
