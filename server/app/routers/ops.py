"""接入二维码、操作审计和 OTA 发布接口。"""
from __future__ import annotations

import hashlib
import io
import json
import os
import re
import socket
from datetime import datetime
from urllib.parse import urlencode

import qrcode
from fastapi import APIRouter, File, HTTPException, Query, Request, UploadFile
from fastapi.responses import FileResponse, Response

from .. import apkmeta, auth, storage

router = APIRouter()

RELEASE_DIR = os.path.abspath(
    os.path.join(os.path.dirname(__file__), "..", "..", "uploads", "releases")
)
MANIFEST_PATH = os.path.join(RELEASE_DIR, "latest.json")
os.makedirs(RELEASE_DIR, exist_ok=True)

INVALID_FILENAME_CHARS = re.compile(r'[\\/:*?"<>|\x00-\x1f]+')


_LOOPBACK_RE = re.compile(
    r"(?i)^https?://(?:127\.0\.0\.1|localhost|0\.0\.0\.0)(?::\d{1,5})?"
)


def _lan_ip() -> str:
    """探测本机用于对外连接的局域网 IP（不实际发包）。"""
    try:
        probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            probe.connect(("8.8.8.8", 80))
            return probe.getsockname()[0]
        finally:
            probe.close()
    except Exception:
        return "127.0.0.1"


def _http_base(request: Request, override: str = "") -> str:
    raw = (override or "").strip()
    if raw:
        if not re.match(r"^https?://", raw, re.I):
            raw = "http://" + raw
        base = raw.rstrip("/")
    else:
        base = str(request.base_url).rstrip("/")
    # 面板若用 127.0.0.1/localhost 打开，下发给手机的回环地址会指向手机自己，
    # 这里统一改写为服务端局域网地址，手机在同一网段即可访问。
    if _LOOPBACK_RE.match(base):
        port = request.url.port or int(os.getenv("SERVER_PORT", "8000"))
        base = f"http://{_lan_ip()}:{port}"
    return base


def _enroll_payload(http_base: str, key: str, autoconnect: bool = True) -> str:
    query = urlencode(
        {
            "server": http_base,
            "key": key,
            "autoconnect": "1" if autoconnect else "0",
        }
    )
    return f"awconnect://connect?{query}"


def _console_payload(http_base: str) -> str:
    """主控端扫码只需服务端地址，不含接入密钥。"""
    return f"awconsole://connect?{urlencode({'server': http_base})}"


def _render_qr_png(payload: str) -> bytes:
    qr = qrcode.QRCode(
        version=None,
        error_correction=qrcode.constants.ERROR_CORRECT_M,
        box_size=8,
        border=3,
    )
    qr.add_data(payload)
    qr.make(fit=True)
    image = qr.make_image(fill_color="#0f172a", back_color="white")
    buf = io.BytesIO()
    image.save(buf, format="PNG")
    return buf.getvalue()


def _register_key() -> str:
    """设备首次注册用的全局密钥，只在已登录面板中下发。"""
    return os.getenv("CONNECT_KEY", "AwAgent2026")


@router.get("/api/enroll/info")
async def enroll_info(
    request: Request,
    token: str = Query(default=""),
    host: str = Query(default=""),
):
    if auth.verify_session(token) is None:
        raise HTTPException(status_code=401, detail="请先登录面板")
    base = _http_base(request, host)
    key = _register_key()
    payload = _enroll_payload(base, key)
    return {
        "server_http": base,
        "payload": payload,
        "console_payload": _console_payload(base),
        "qr_url": f"/api/enroll/qr.png?{urlencode({'token': token, 'host': host})}",
    }


@router.get("/api/enroll/qr.png")
async def enroll_qr(
    request: Request,
    token: str = Query(default=""),
    host: str = Query(default=""),
):
    if auth.verify_session(token) is None:
        raise HTTPException(status_code=401, detail="请先登录面板")
    base = _http_base(request, host)
    key = _register_key()
    payload = _enroll_payload(base, key)
    return Response(content=_render_qr_png(payload), media_type="image/png")


@router.get("/api/console/qr.png")
async def console_qr(
    request: Request,
    token: str = Query(default=""),
    host: str = Query(default=""),
):
    """主控端（AW Console）扫码接入二维码：只携带服务端地址，不含接入密钥。"""
    if auth.verify_session(token) is None:
        raise HTTPException(status_code=401, detail="请先登录面板")
    base = _http_base(request, host)
    return Response(content=_render_qr_png(_console_payload(base)), media_type="image/png")


@router.get("/api/audit")
async def audit_list(limit: int = 100, device_id: str = "", token: str = Query(default="")):
    if auth.verify_session(token) is None:
        raise HTTPException(status_code=401, detail="请先登录面板")
    return {
        "events": storage.list_events(limit=limit, device_id=device_id),
        "commands": storage.list_commands(limit=limit, device_id=device_id),
    }


def _history_label(detail: dict, device_id: str) -> str:
    for key in ("device_name", "model", "brand"):
        value = detail.get(key)
        if isinstance(value, str) and value.strip():
            return value.strip()
    parts = device_id.split("_")
    return parts[-1] if parts else device_id


def _aggregate_device_history(events: list[dict]) -> list[dict]:
    groups: dict[str, dict] = {}
    for event in events:
        device_id = event.get("device_id") or ""
        if not device_id:
            continue
        detail = event.get("detail") if isinstance(event.get("detail"), dict) else {}
        group = groups.setdefault(
            device_id,
            {
                "device_id": device_id,
                "display_name": "",
                "device_name": "",
                "model": "",
                "brand": "",
                "android_version": "",
                "app_version": "",
                "auth": "",
                "connection_count": 0,
                "event_count": 0,
                "last_seen": "",
                "last_connected": "",
                "last_disconnected": "",
            },
        )
        group["event_count"] += 1
        group["last_seen"] = max(group["last_seen"], event.get("ts") or "")
        for key in ("device_name", "model", "brand", "android_version", "app_version"):
            value = detail.get(key)
            if not group.get(key) and isinstance(value, str) and value.strip():
                group[key] = value.strip()
        if event.get("event") == "device_connected":
            group["connection_count"] += 1
            group["last_connected"] = group["last_connected"] or event.get("ts") or ""
            group["auth"] = group["auth"] or detail.get("auth") or ""
        elif event.get("event") == "device_disconnected":
            group["last_disconnected"] = group["last_disconnected"] or event.get("ts") or ""

    result = []
    for group in groups.values():
        group["display_name"] = group["device_name"] if group.get("device_name") else _history_label(group, group["device_id"])
        result.append(group)
    result.sort(key=lambda item: item.get("last_seen") or "", reverse=True)
    return result


@router.get("/api/history/devices")
async def history_devices(token: str = Query(default=""), limit: int = 500):
    if auth.verify_session(token) is None:
        raise HTTPException(status_code=401, detail="请先登录面板")
    events = storage.list_events(limit=limit)
    return {"devices": _aggregate_device_history(events)}


@router.get("/api/history/device")
async def history_device(device_id: str = Query(default=""), token: str = Query(default=""), limit: int = 80):
    if auth.verify_session(token) is None:
        raise HTTPException(status_code=401, detail="请先登录面板")
    if not device_id:
        raise HTTPException(status_code=400, detail="缺少设备标识")
    all_events = storage.list_events(limit=500, device_id=device_id)
    events = storage.list_events(limit=limit, device_id=device_id)
    commands = storage.list_commands(limit=limit, device_id=device_id)
    summary = _aggregate_device_history(all_events)
    return {"device": summary[0] if summary else {"device_id": device_id}, "events": events, "commands": commands}


def _normalize_product(product: str) -> str:
    return "console" if product == "console" else "agent"


def _manifest_path(product: str) -> str:
    return os.path.join(RELEASE_DIR, f"latest-{_normalize_product(product)}.json")


def _read_manifest(product: str = "agent") -> dict:
    product = _normalize_product(product)
    path = _manifest_path(product)
    # 旧版单文件 latest.json 仅作为 agent 的兜底，兼容历史已发布的包。
    if product == "agent" and not os.path.isfile(path) and os.path.isfile(MANIFEST_PATH):
        path = MANIFEST_PATH
    if not os.path.isfile(path):
        return {}
    try:
        with open(path, "r", encoding="utf-8") as f:
            data = json.load(f)
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}


def _write_manifest(product: str, data: dict) -> None:
    path = _manifest_path(_normalize_product(product))
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, indent=2)
    os.replace(tmp, path)


@router.get("/api/ota/latest")
async def ota_latest(
    version_code: int = Query(default=0),
    platform: str = Query(default="android"),
    product: str = Query(default="agent"),
    device_id: str = Query(default=""),
):
    manifest = _read_manifest(product)
    if not manifest or manifest.get("platform") != platform:
        return {"available": False}

    latest_code = int(manifest.get("version_code") or 0)
    available = latest_code > int(version_code or 0)
    storage.add_event(
        "ota_check",
        device_id=device_id,
        level="info",
        detail={
            "client_version_code": version_code,
            "latest_version_code": latest_code,
            "available": available,
        },
    )
    return {
        "available": available,
        "platform": platform,
        "version_name": manifest.get("version_name", ""),
        "version_code": latest_code,
        "release_notes": manifest.get("release_notes", ""),
        "size": manifest.get("size", 0),
        "sha256": manifest.get("sha256", ""),
        "download_url": manifest.get("download_url", ""),
        "published_at": manifest.get("published_at", ""),
    }


@router.get("/api/ota/download/{filename}")
async def ota_download(filename: str):
    safe_name = INVALID_FILENAME_CHARS.sub("_", os.path.basename(filename))
    path = os.path.join(RELEASE_DIR, safe_name)
    root = os.path.realpath(RELEASE_DIR)
    real_path = os.path.realpath(path)
    if os.path.commonpath([root, real_path]) != root or not os.path.isfile(real_path):
        raise HTTPException(status_code=404, detail="安装包不存在")
    return FileResponse(
        real_path,
        media_type="application/vnd.android.package-archive",
        filename=safe_name,
    )


@router.post("/api/ota/upload")
async def ota_upload(
    file: UploadFile | None = File(None),
    version_name: str = Query(default=""),
    version_code: int = Query(default=0),
    release_notes: str = Query(default=""),
    product: str = Query(default="agent"),
    token: str = Query(default=""),
):
    if auth.verify_session(token) is None:
        raise HTTPException(status_code=401, detail="请先登录面板")
    if file is None:
        raise HTTPException(status_code=400, detail="请选择 APK 文件")
    original = os.path.basename(file.filename or "app.apk")
    if not original.lower().endswith(".apk"):
        raise HTTPException(status_code=400, detail="OTA 仅支持 APK 文件")

    content = await file.read()
    if len(content) < 1024:
        raise HTTPException(status_code=400, detail="APK 文件过小，疑似上传失败")

    # 没填版本号就从 APK 自己的 AndroidManifest 里读，省得手动记 versionCode
    if version_code <= 0 or not version_name.strip():
        tmp_path = os.path.join(RELEASE_DIR, f".inspect-{os.getpid()}.apk")
        with open(tmp_path, "wb") as f:
            f.write(content)
        try:
            apk_name, apk_code = apkmeta.read_apk_version(tmp_path)
        finally:
            try:
                os.remove(tmp_path)
            except OSError:
                pass
        if not version_name.strip() and apk_name:
            version_name = apk_name
        if version_code <= 0 and apk_code:
            version_code = apk_code

    if version_code <= 0 or not version_name.strip():
        raise HTTPException(
            status_code=400,
            detail="没能从 APK 里读出版本号，请手动填写版本名和 versionCode",
        )

    product = _normalize_product(product)
    sha256 = hashlib.sha256(content).hexdigest()
    prefix = "aw-console" if product == "console" else "aw-agent"
    filename = f"{prefix}-{version_code}.apk"
    path = os.path.join(RELEASE_DIR, filename)
    with open(path, "wb") as f:
        f.write(content)

    manifest = {
        "platform": "android",
        "product": product,
        "version_name": version_name.strip(),
        "version_code": int(version_code),
        "release_notes": release_notes.strip(),
        "filename": filename,
        "download_url": f"/api/ota/download/{filename}",
        "size": len(content),
        "sha256": sha256,
        "published_at": datetime.now().isoformat(timespec="seconds"),
    }
    _write_manifest(product, manifest)
    storage.add_event(
        "ota_published",
        level="success",
        detail={
            "version_name": manifest["version_name"],
            "version_code": manifest["version_code"],
            "size": manifest["size"],
        },
    )
    return {"success": True, **manifest}
