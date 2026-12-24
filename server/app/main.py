"""
VW Server 服务端主入口
FastAPI + WebSocket 服务端（单端口 8000）
"""
import asyncio
import csv
import hmac
import io
import os
import re
import socket
import time
import zipfile
from fastapi import FastAPI, Request, WebSocket, WebSocketDisconnect, UploadFile, File, HTTPException, Query, Response
from fastapi.middleware.cors import CORSMiddleware
from pydantic import BaseModel
from fastapi.staticfiles import StaticFiles
from fastapi.responses import FileResponse
from contextlib import asynccontextmanager
import json
import uuid
import psutil
from datetime import datetime
from dotenv import load_dotenv

# 导入路由
from app.routers import devices, commands, audio, images, files, status, ops
from app import auth, mailer, storage

# 初始化账号/设备 Token 表（幂等）
auth.init_db()

# 加载配置
load_dotenv()
CONNECT_KEY = os.getenv("CONNECT_KEY", "AwAgent2026")
LEGACY_KEY_LOGIN = True  # 旧版 App 用全局密钥接入时允许，但标记 legacy
SERVER_HOST = os.getenv("SERVER_HOST", "0.0.0.0")
SERVER_PORT = int(os.getenv("SERVER_PORT", "8000"))
# 对外基址（VPS / 内网穿透 / 容器场景）填写后覆盖自动探测的局域网 IP，例如 https://example.com:8000
PUBLIC_BASE_URL = os.getenv("PUBLIC_BASE_URL", "").strip().rstrip("/")

# 音频存储目录
AUDIO_DIR = os.path.join(os.path.dirname(__file__), "..", "uploads", "audio")
os.makedirs(AUDIO_DIR, exist_ok=True)

# ==================== 连接管理 ====================

# 设备连接: device_id -> WebSocket
active_connections: dict[str, WebSocket] = {}

# 面板连接: panel_id -> WebSocket
panel_connections: set[WebSocket] = set()

# 设备信息缓存
device_info: dict[str, dict] = {}

# 命令结果缓存: command_id -> {device_id, result, timestamp}
command_results: dict[str, dict] = {}

# 设备最近一次心跳时间（仅内存）。只有发过心跳的设备才参与超时判定，
# 不发心跳的旧版客户端不会被误踢。
last_heartbeat_ts: dict[str, float] = {}
DEVICE_HEARTBEAT_TIMEOUT = int(os.getenv("DEVICE_HEARTBEAT_TIMEOUT", "90"))

# 面板若用 127.0.0.1/localhost 打开，下发给手机的 URL 会指向手机自己，这里统一改写为局域网地址
_LOOPBACK_URL_RE = re.compile(
    r"^(?i:https?)://(?:127\.0\.0\.1|localhost|0\.0\.0\.0)(?::\d{1,5})?(?P<path>/.*)?$"
)
_lan_base_cache: dict[str, str] = {}


def _lan_base_url() -> str:
    """返回手机可访问的服务端基地址，例如 http://192.168.1.100:8000。"""
    if "base" in _lan_base_cache:
        return _lan_base_cache["base"]
    if PUBLIC_BASE_URL:
        _lan_base_cache["base"] = PUBLIC_BASE_URL
        return PUBLIC_BASE_URL
    ip = ""
    try:
        probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            probe.connect(("8.8.8.8", 80))
            ip = probe.getsockname()[0]
        finally:
            probe.close()
    except Exception:
        ip = ""
    if not ip or ip.startswith("127."):
        try:
            for name, addrs in psutil.net_if_addrs().items():
                if name.lower().startswith(("lo", "loopback")):
                    continue
                for addr in addrs:
                    if addr.family == socket.AF_INET and not addr.address.startswith("127."):
                        ip = addr.address
                        break
                if ip and not ip.startswith("127."):
                    break
        except Exception:
            ip = ""
    base = f"http://{ip or '127.0.0.1'}:{SERVER_PORT}"
    _lan_base_cache["base"] = base
    return base


def _rewrite_local_url(value):
    """递归把回环地址 URL 改成局域网地址，避免手机访问 127.0.0.1 失败。"""
    if isinstance(value, str):
        match = _LOOPBACK_URL_RE.match(value.strip())
        if not match:
            return value
        path = match.group("path") or "/"
        return _lan_base_url() + path
    if isinstance(value, dict):
        return {k: _rewrite_local_url(v) for k, v in value.items()}
    if isinstance(value, list):
        return [_rewrite_local_url(v) for v in value]
    return value


# 注册报文字段名兼容：不同版本客户端可能使用不同命名，这里统一抽取。
_DEVICE_FIELD_CANDIDATES = {
    "device_name": ("device_name", "deviceName", "name"),
    "brand": ("brand", "manufacturer", "device_brand"),
    "model": ("model", "device_model"),
    "android_version": ("android_version", "androidVersion", "os_version", "os_version_name"),
    "app_version": ("app_version", "version_name", "versionName"),
    "app_code": ("app_code", "version_code", "versionCode"),
    "device_type": ("device_type", "deviceType", "platform"),
}


def _extract_device_fields(message: dict) -> dict:
    """从 register 消息（顶层优先，data 兜底）提取已知档案字段，缺失字段不臆造。"""
    merged: dict = {}
    for key, value in message.items():
        if key not in ("type", "data"):
            merged[key] = value
    data = message.get("data")
    if isinstance(data, dict):
        for key, value in data.items():
            merged.setdefault(key, value)

    fields: dict[str, str] = {}
    for field, candidates in _DEVICE_FIELD_CANDIDATES.items():
        for key in candidates:
            value = merged.get(key)
            if value not in (None, ""):
                fields[field] = str(value)[:120]
                break
    return fields


async def delivery_monitor():
    """超时未 ACK 的命令在设备仍在线时有限重试。"""
    while True:
        await asyncio.sleep(5)
        try:
            storage.expire_without_result(120)
            stale_rows = storage.list_stale_unacked(seconds=12, max_attempts=3)
            for row in stale_rows:
                device_id = row["device_id"]
                websocket = active_connections.get(device_id)
                if websocket is None:
                    continue

                command_id = row["command_id"]
                command = row.get("command") or {}
                await websocket.send_text(json.dumps({
                    "type": "command",
                    "command_id": command_id,
                    "command": command,
                    "timestamp": datetime.now().isoformat(),
                    "retry": True,
                }, ensure_ascii=False))
                attempts = int(row.get("attempts") or 0) + 1
                storage.update_command_status(
                    row["row_id"],
                    "delivered",
                    attempts=attempts,
                    mark_delivered=True,
                )
                storage.add_event(
                    "command_retry",
                    device_id=device_id,
                    command_id=command_id,
                    level="warning",
                    detail={"attempt": attempts, "command": command.get("command")},
                )
                await broadcast_to_all_panels({
                    "type": "command_retry",
                    "command_id": command_id,
                    "device_id": device_id,
                    "attempt": attempts,
                })
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            print(f"命令投递监控异常: {exc}")


async def heartbeat_monitor():
    """心跳超时判定：对发过心跳且超过阈值的连接主动关闭，由断开分支统一清理与广播。"""
    while True:
        await asyncio.sleep(10)
        try:
            now = time.time()
            for device_id, last_ts in list(last_heartbeat_ts.items()):
                if device_id not in active_connections:
                    last_heartbeat_ts.pop(device_id, None)
                    continue
                if now - last_ts <= DEVICE_HEARTBEAT_TIMEOUT:
                    continue

                storage.add_event(
                    "heartbeat_timeout",
                    device_id=device_id,
                    level="warning",
                    detail={"timeout_sec": DEVICE_HEARTBEAT_TIMEOUT},
                )
                websocket = active_connections.get(device_id)
                if websocket is not None:
                    try:
                        await websocket.close(code=4002, reason="heartbeat timeout")
                    except Exception:
                        pass
                # 防止 close 后接收循环未及时退出导致重复判定；实际连接清理在断开分支完成。
                last_heartbeat_ts.pop(device_id, None)
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            print(f"心跳监控异常: {exc}")


@asynccontextmanager
async def lifespan(app: FastAPI):
    """应用生命周期管理"""
    print(f"[{datetime.now():%Y-%m-%d %H:%M:%S}] VW 服务端启动")
    print(f"控制面板地址: http://localhost:{SERVER_PORT}")
    print(f"WebSocket 地址: ws://localhost:{SERVER_PORT}/ws/device")
    print(f"连接密钥: {CONNECT_KEY[:4]}**** (修改请编辑 .env)")
    # 恢复持久化的设备档案（在线状态仍以实际 WebSocket 连接为准）
    try:
        device_info.update(storage.load_device_info_cache())
        print(f"已恢复 {len(device_info)} 台设备的本地档案")
    except Exception as exc:
        print(f"恢复设备档案失败: {exc}")

    storage.add_event("server_start", detail={"port": SERVER_PORT})
    monitor_task = asyncio.create_task(delivery_monitor())
    heartbeat_task = asyncio.create_task(heartbeat_monitor())
    yield
    monitor_task.cancel()
    heartbeat_task.cancel()
    for task in (monitor_task, heartbeat_task):
        try:
            await task
        except (asyncio.CancelledError, Exception):
            pass
    storage.add_event("server_stop")
    # 关闭时清理
    for conn in panel_connections:
        try:
            await conn.close()
        except:
            pass
    for conn in active_connections.values():
        try:
            await conn.close()
        except:
            pass
    active_connections.clear()
    panel_connections.clear()
    device_info.clear()
    command_results.clear()
    last_heartbeat_ts.clear()


app = FastAPI(
    title="VW Server",
    description="VW 服务端：安卓设备远程控制面板",
    version="1.1.0",
    lifespan=lifespan
)

# CORS 配置 - 生产环境应限制来源
app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)


@app.middleware("http")
async def disable_html_cache(request: Request, call_next):
    response = await call_next(request)
    path = request.url.path
    if path == "/" or path.endswith(".html"):
        response.headers["Cache-Control"] = "no-store, no-cache, must-revalidate, max-age=0"
        response.headers["Pragma"] = "no-cache"
    return response


# 注册路由
app.include_router(devices.router)
app.include_router(commands.router)
app.include_router(audio.router)
app.include_router(images.router)
app.include_router(files.router)
app.include_router(status.router)
app.include_router(ops.router)


# ==================== 广播工具 ====================

async def broadcast_to_all_panels(message: dict):
    """向所有控制面板推送消息"""
    dead = set()
    for panel_ws in panel_connections:
        try:
            await panel_ws.send_text(json.dumps(message, ensure_ascii=False))
        except:
            dead.add(panel_ws)
    panel_connections.difference_update(dead)


# ==================== WebSocket - 设备端 ====================

@app.websocket("/ws/device/{device_id}")
async def websocket_device_endpoint(websocket: WebSocket, device_id: str):
    """设备 WebSocket 连接端点
    
    连接格式: ws://host:8000/ws/device/{device_id}?key={CONNECT_KEY}
    """
    # 验证：优先设备独立 Token，其次旧版全局密钥（标记 legacy）
    token = websocket.query_params.get("token", "")
    key = websocket.query_params.get("key", "")
    how = auth.verify_device(device_id, token, key if LEGACY_KEY_LOGIN else "", CONNECT_KEY)
    if how is None:
        await websocket.close(code=4001, reason="设备 Token 无效")
        return
    legacy_device = how == "legacy"

    await websocket.accept()
    active_connections[device_id] = websocket
    storage.touch_device(device_id)

    # 广播连接更新
    await broadcast_to_all_panels({
        "type": "device_connected",
        "device_id": device_id,
        "legacy_key": legacy_device,
        "timestamp": datetime.now().isoformat()
    })
    storage.add_event(
        "device_connected",
        device_id=device_id,
        level="warning" if legacy_device else "success",
        detail={"auth": how},
    )

    print(f"[{datetime.now():%H:%M:%S}] 设备连接: {device_id}")
    
    try:
        while True:
            data = await websocket.receive_text()
            message = json.loads(data)
            
            msg_type = message.get("type")
            
            if msg_type == "register":
                # 设备注册：兼容多版本字段名，提取后落库并更新内存缓存
                fields = _extract_device_fields(message)
                registered_at = datetime.now().isoformat(timespec="seconds")
                info = {
                    "device_name": fields.get("device_name") or device_id,
                    "model": fields.get("model") or "未知",
                    "android_version": fields.get("android_version") or "未知",
                    "registered_at": registered_at,
                }
                for extra_key in ("brand", "app_version", "app_code", "device_type"):
                    if fields.get(extra_key):
                        info[extra_key] = fields[extra_key]
                device_info[device_id] = info
                storage.record_device_registration(
                    device_id,
                    fields=fields,
                    raw=message,
                    legacy=legacy_device,
                )
                await broadcast_to_all_panels({
                    "type": "device_registered",
                    "device_id": device_id,
                    "data": device_info[device_id]
                })
                storage.add_event(
                    "device_registered",
                    device_id=device_id,
                    detail=device_info[device_id],
                )

            elif msg_type == "heartbeat":
                hb_data = message.get("data", {})
                if not isinstance(hb_data, dict):
                    hb_data = {}
                heartbeat_at = datetime.now().isoformat(timespec="seconds")
                device_info[device_id] = {
                    **device_info.get(device_id, {}),
                    **hb_data,
                    "last_heartbeat": heartbeat_at,
                }
                last_heartbeat_ts[device_id] = time.time()
                storage.record_device_heartbeat(device_id, hb_data)
                await broadcast_to_all_panels({
                    "type": "device_heartbeat",
                    "device_id": device_id,
                    "data": hb_data,
                    "timestamp": heartbeat_at,
                })
            
            elif msg_type == "ping":
                # 供被控端估算与本机（面板所在电脑）的时钟偏差，用于多台同步播放
                try:
                    await websocket.send_text(json.dumps({
                        "type": "pong",
                        "client_ms": message.get("client_ms"),
                        "server_ms": int(time.time() * 1000),
                    }))
                except Exception:
                    pass

            elif msg_type == "command_ack":
                cmd_id = message.get("command_id", "")
                row_id = f"{cmd_id}:{device_id}"
                storage.update_command_status(row_id, "acked", mark_acked=True)
                storage.add_event(
                    "command_acked",
                    device_id=device_id,
                    command_id=cmd_id,
                    detail={"timestamp": message.get("timestamp")},
                )
                await broadcast_to_all_panels({
                    "type": "command_ack",
                    "command_id": cmd_id,
                    "device_id": device_id,
                    "timestamp": datetime.now().isoformat(),
                })

            elif msg_type == "command_result":
                cmd_id = message.get("command_id", "")
                result = message.get("data", {})
                row_id = f"{cmd_id}:{device_id}"
                success = not (isinstance(result, dict) and result.get("success") is False)
                storage.update_command_status(
                    row_id,
                    "succeeded" if success else "failed",
                    result=result,
                    error=None if success else str(result.get("message") or "设备返回失败"),
                    mark_completed=True,
                )
                storage.add_event(
                    "command_succeeded" if success else "command_failed",
                    device_id=device_id,
                    command_id=cmd_id,
                    level="success" if success else "warning",
                    detail=result,
                )
                # 缓存结果
                command_results[cmd_id] = {
                    "device_id": device_id,
                    "result": result,
                    "timestamp": datetime.now().isoformat()
                }
                await broadcast_to_all_panels({
                    "type": "command_result",
                    "command_id": cmd_id,
                    "device_id": device_id,
                    "data": result
                })
            
            elif msg_type == "status_update":
                await broadcast_to_all_panels({
                    "type": "status_update",
                    "device_id": device_id,
                    "data": message.get("data", {})
                })

            elif msg_type == "screen_state":
                # 投屏开始 / 停止 / 失败通知，面板据此切换画面状态
                await broadcast_to_all_panels({
                    "type": "screen_state",
                    "device_id": device_id,
                    "state": message.get("state", "stopped"),
                    "message": message.get("message", ""),
                    "width": message.get("width"),
                    "height": message.get("height"),
                    "fps": message.get("fps"),
                    "real_width": message.get("real_width"),
                    "real_height": message.get("real_height"),
                    "density_dpi": message.get("density_dpi"),
                    "rotation": message.get("rotation"),
                })

            elif msg_type == "screen_frame":
                # 画面帧：只转发给面板，不落库、不写审计，避免把磁盘写满
                frame = {
                    "type": "screen_frame",
                    "device_id": device_id,
                    "seq": message.get("seq"),
                    "width": message.get("width"),
                    "height": message.get("height"),
                    "ts": message.get("ts"),
                    "data": message.get("data"),
                }
                dead = set()
                for panel_ws in panel_connections:
                    try:
                        await panel_ws.send_text(json.dumps(frame))
                    except Exception:
                        dead.add(panel_ws)
                panel_connections.difference_update(dead)

            elif msg_type == "audio_state":
                # 声音回传的开关状态，同样只给面板，不落库
                await broadcast_to_all_panels({
                    "type": "audio_state",
                    "device_id": device_id,
                    "state": message.get("state", "stopped"),
                    "message": message.get("message", ""),
                    "rate": message.get("rate"),
                    "source": message.get("source"),
                })

            elif msg_type == "audio_chunk":
                # 音频块（PCM16 base64）：只转发给面板，不落库、不写审计
                chunk = {
                    "type": "audio_chunk",
                    "device_id": device_id,
                    "rate": message.get("rate") or 16000,
                    "level": message.get("level"),
                    "ts": message.get("ts"),
                    "data": message.get("data"),
                }
                dead = set()
                for panel_ws in panel_connections:
                    try:
                        await panel_ws.send_text(json.dumps(chunk))
                    except Exception:
                        dead.add(panel_ws)
                panel_connections.difference_update(dead)
    
    except WebSocketDisconnect:
        # 心跳监控可能已先移除连接；只有本次真正持有连接时才广播，避免重复下线事件。
        existed = active_connections.pop(device_id, None)
        last_heartbeat_ts.pop(device_id, None)
        if existed is not None:
            await broadcast_to_all_panels({
                "type": "device_disconnected",
                "device_id": device_id,
                "timestamp": datetime.now().isoformat()
            })
            storage.add_event("device_disconnected", device_id=device_id, level="warning")
            print(f"[{datetime.now():%H:%M:%S}] 设备断开: {device_id}")


# ==================== WebSocket - 控制面板 ====================

@app.websocket("/ws/panel")
async def websocket_panel_endpoint(websocket: WebSocket):
    """控制面板 WebSocket 连接
    
    连接格式: ws://host:8000/ws/panel?key={CONNECT_KEY}
    """
    # 面板必须登录：用 /api/login 换来的会话 token 连接
    token = websocket.query_params.get("token", "")
    username = auth.verify_session(token)
    if username is None:
        await websocket.close(code=4001, reason="未登录或登录已过期，请重新登录")
        return
    
    await websocket.accept()
    panel_connections.add(websocket)
    
    # 发送初始设备列表
    await websocket.send_text(json.dumps({
        "type": "init",
        "devices": list(active_connections.keys()),
        "device_info": device_info,
        "username": username,
        "legacy_devices": auth.device_legacy_flags(),
    }))
    
    try:
        while True:
            data = await websocket.receive_text()
            message = json.loads(data)
            
            if message.get("type") == "send_command":
                device_id = message.get("device_id")
                cmd = message.get("command") or {}
                cmd_id = message.get("command_id", str(uuid.uuid4()))
                row_id = f"{cmd_id}:{device_id}"
                command_name = cmd.get("command", "unknown") if isinstance(cmd, dict) else "invalid"

                if not device_id or not isinstance(cmd, dict) or not cmd.get("command"):
                    await websocket.send_text(json.dumps({
                        "type": "error",
                        "message": "命令格式不正确：缺少 device_id 或 command.command"
                    }))
                    continue

                # 面板常以 127.0.0.1 打开，去掉回环地址，手机才下载得到音频/图片/文件
                cmd = _rewrite_local_url(cmd)

                storage.create_command(row_id, cmd_id, device_id, cmd, status="queued")
                storage.add_event(
                    "command_created",
                    device_id=device_id,
                    command_id=cmd_id,
                    detail={"command": command_name, "params": cmd},
                )

                device_ws = active_connections.get(device_id)
                if device_ws is not None:
                    try:
                        # 多台同步播放：用“本机发出时刻”锚定统一开始时刻，
                        # 手机按 (deadline - 发出时刻) 计算剩余等待，避免各机收到命令早晚不同被算进偏差
                        out_cmd = cmd
                        if command_name in ("play_audio", "play_audio_url") and cmd.get("sync_deadline_ms"):
                            out_cmd = dict(cmd)
                            out_cmd["sync_sent_at_ms"] = int(time.time() * 1000)
                        await device_ws.send_text(json.dumps({
                            "type": "command",
                            "command_id": cmd_id,
                            "command": out_cmd,
                            "operator": auth.operator_badge(username),
                            "timestamp": datetime.now().isoformat()
                        }, ensure_ascii=False))
                        storage.update_command_status(
                            row_id,
                            "delivered",
                            attempts=1,
                            mark_delivered=True,
                        )
                        storage.add_event(
                            "command_delivered",
                            device_id=device_id,
                            command_id=cmd_id,
                            detail={"command": command_name},
                        )
                        await websocket.send_text(json.dumps({
                            "type": "command_sent",
                            "command_id": cmd_id,
                            "device_id": device_id,
                            "status": "delivered",
                        }))
                    except Exception as exc:
                        storage.update_command_status(
                            row_id,
                            "failed",
                            error=f"发送失败: {exc}",
                            mark_completed=True,
                        )
                        storage.add_event(
                            "command_send_error",
                            device_id=device_id,
                            command_id=cmd_id,
                            level="error",
                            detail={"error": str(exc)},
                        )
                        await websocket.send_text(json.dumps({
                            "type": "error",
                            "command_id": cmd_id,
                            "device_id": device_id,
                            "message": f"命令发送失败: {exc}"
                        }))
                else:
                    offline_message = f"设备 {device_id} 不在线，命令未入队执行"
                    storage.update_command_status(
                        row_id,
                        "offline",
                        error=offline_message,
                        mark_completed=True,
                    )
                    storage.add_event(
                        "command_offline",
                        device_id=device_id,
                        command_id=cmd_id,
                        level="warning",
                        detail={"command": command_name},
                    )
                    await websocket.send_text(json.dumps({
                        "type": "command_failed",
                        "command_id": cmd_id,
                        "device_id": device_id,
                        "status": "offline",
                        "message": offline_message
                    }))
            
            elif message.get("type") == "get_command_result":
                cmd_id = message.get("command_id", "")
                if cmd_id in command_results:
                    await websocket.send_text(json.dumps({
                        "type": "command_result",
                        **command_results[cmd_id]
                    }))
                else:
                    await websocket.send_text(json.dumps({
                        "type": "error",
                        "message": f"未找到命令结果: {cmd_id}"
                    }))
    
    except WebSocketDisconnect:
        panel_connections.discard(websocket)


# ==================== HTTP API ====================

@app.get("/")
async def root():
    """控制面板首页"""
    return FileResponse(os.path.join(os.path.dirname(__file__), "static", "index.html"))


# 设备列表 / 详情 HTTP 接口统一在 app.routers.devices 中提供（需登录）。


# ==================== 账号登录与设备 Token ====================

class LoginBody(BaseModel):
    username: str = ""
    password: str = ""


class DeviceRegisterBody(BaseModel):
    device_id: str = ""
    key: str = ""


class PasswordBody(BaseModel):
    token: str = ""
    old_password: str = ""
    new_password: str = ""


class ProfileBody(BaseModel):
    token: str = ""
    display_name: str | None = None
    avatar: str | None = None
    email: str | None = None


class UsernameBody(BaseModel):
    token: str = ""
    new_username: str = ""
    password: str = ""


def _client_ip(request: Request) -> str:
    return request.client.host if request.client else ""


@app.post("/api/login")
async def api_login(body: LoginBody, request: Request):
    token, info = auth.login(body.username, body.password, _client_ip(request))
    if token is None:
        raise HTTPException(status_code=401, detail=info)
    storage.add_event("panel_login", detail={"username": body.username, "ip": _client_ip(request)}, level="success")
    return {"token": token, "username": body.username, "expires_at": info}


@app.post("/api/logout")
async def api_logout(body: dict | None = None, token: str = Query(default="")):
    t = token or (body or {}).get("token", "")
    auth.logout(t)
    return {"ok": True}


@app.get("/api/auth/default")
async def api_auth_default():
    """未登录时仅用于找回本机出厂初始凭据；已改密后该凭据不能再登录。"""
    return {"username": auth.ADMIN_USER, "password": auth.ADMIN_PASSWORD}


@app.get("/api/me")
async def api_me(token: str = Query(default="")):
    username = auth.verify_session(token)
    if username is None:
        raise HTTPException(status_code=401, detail="未登录或登录已过期")
    return {"username": username}


@app.post("/api/password")
async def api_change_password(body: PasswordBody):
    username = auth.verify_session(body.token)
    if username is None:
        raise HTTPException(status_code=401, detail="请先登录")
    if not auth.verify_password(username, body.old_password):
        raise HTTPException(status_code=400, detail="原密码不正确")
    if len(body.new_password) < 8:
        raise HTTPException(status_code=400, detail="新密码至少 8 位")
    auth.set_admin_password(username, body.new_password)
    storage.add_event("panel_password_changed", detail={"username": username}, level="warning")
    return {"ok": True, "message": "密码已修改，请用新密码重新登录"}


@app.post("/api/device/register")
async def api_device_register(body: DeviceRegisterBody):
    """设备首次接入：用全局注册密钥换取自己的 Token"""
    if not body.device_id:
        raise HTTPException(status_code=400, detail="缺少 device_id")
    if not hmac.compare_digest(body.key or "", CONNECT_KEY):
        raise HTTPException(status_code=401, detail="注册密钥错误")
    token = auth.issue_device_token(body.device_id)
    storage.add_event("device_token_issued", device_id=body.device_id, level="success")
    return {"device_id": body.device_id, "token": token}


@app.get("/api/security/overview")
async def api_security_overview(token: str = Query(default="")):
    if auth.verify_session(token) is None:
        raise HTTPException(status_code=401, detail="请先登录")
    legacy = auth.device_legacy_flags()
    return {
        "legacy_devices": [d for d, is_legacy in legacy.items() if is_legacy],
        "legacy_key_enabled": LEGACY_KEY_LOGIN,
        "session_hours": auth.SESSION_HOURS,
    }


# ==================== 账号资料 ====================

@app.get("/api/account")
async def api_account(token: str = Query(default="")):
    username = auth.verify_session(token)
    if username is None:
        raise HTTPException(status_code=401, detail="请先登录")
    profile = auth.get_profile(username) or {"username": username}
    profile["preset_avatars"] = auth.DEFAULT_AVATARS
    profile["default_username"] = auth.ADMIN_USER
    profile["default_password"] = auth.ADMIN_PASSWORD
    return profile


@app.post("/api/account/profile")
async def api_account_profile(body: ProfileBody):
    username = auth.verify_session(body.token)
    if username is None:
        raise HTTPException(status_code=401, detail="请先登录")
    try:
        profile = auth.update_profile(
            username,
            display_name=body.display_name,
            avatar=body.avatar,
            email=body.email,
        )
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))
    storage.add_event("account_profile_updated", detail={"username": username}, level="info")
    profile["preset_avatars"] = auth.DEFAULT_AVATARS
    return profile


@app.post("/api/account/username")
async def api_account_username(body: UsernameBody):
    username = auth.verify_session(body.token)
    if username is None:
        raise HTTPException(status_code=401, detail="请先登录")
    ok, result = auth.change_username(username, body.new_username, body.password)
    if not ok:
        raise HTTPException(status_code=400, detail=result)
    storage.add_event(
        "account_renamed",
        detail={"from": username, "to": result},
        level="warning",
    )
    return {"ok": True, "username": result, "message": "账号已修改，会话保持在线"}


@app.post("/api/account/mail")
async def api_account_mail(token: str = Query(default=""), kind: str = Query(default="profile")):
    """把账号资料 / 最近操作摘要发到已保存的邮箱（需要先配 SMTP）。"""
    username = auth.verify_session(token)
    if username is None:
        raise HTTPException(status_code=401, detail="请先登录")
    profile = auth.get_profile(username) or {}
    to_addr = (profile.get("email") or "").strip()
    if not to_addr:
        raise HTTPException(status_code=400, detail="请先在「我的账号」里填写并保存邮箱")
    if not mailer.is_configured():
        raise HTTPException(status_code=400, detail=mailer.send_mail(to_addr, "test", "test")[1])

    if kind == "summary":
        events = storage.list_events(limit=30) or []
        lines = []
        for e in events:
            lines.append(
                f"- [{e.get('timestamp','')}] {e.get('type','')} "
                f"设备={e.get('device_id') or '-'} {e.get('detail') or ''}"
            )
        body = "最近操作摘要：\n" + ("\n".join(lines) if lines else "（暂无记录）")
        subject = "VW 服务端 · 最近操作摘要"
    elif kind == "backup":
        devices = list(active_connections.keys())
        body = (
            f"账号：{profile.get('username')}\n"
            f"显示名：{profile.get('display_name')}\n"
            f"邮箱：{to_addr}\n"
            f"创建时间：{profile.get('created_at')}\n"
            f"当前在线设备：{', '.join(devices) if devices else '无'}\n"
            f"数据存放：服务端本地数据库（不上传云端）\n"
        )
        subject = "VW 服务端 · 账号资料备份"
    else:
        body = (
            f"这是一封测试邮件。\n账号：{profile.get('username')}\n"
            f"显示名：{profile.get('display_name')}\n"
            f"设备端会以「{profile.get('display_name')}」标识操作者。\n"
        )
        subject = "VW 服务端 · 邮件测试"

    ok, msg = mailer.send_mail(to_addr, subject, body)
    if not ok:
        raise HTTPException(status_code=400, detail=msg)
    storage.add_event("account_mail_sent", detail={"to": to_addr, "kind": kind}, level="info")
    return {"ok": True, "message": f"已发送到 {to_addr}"}


@app.get("/api/account/export")
async def api_account_export(token: str = Query(default=""), kind: str = Query(default="zip")):
    """把账号资料、最近操作摘要打包成 CSV / ZIP 直接在浏览器下载，不依赖任何发信服务。"""
    username = auth.verify_session(token)
    if username is None:
        raise HTTPException(status_code=401, detail="请先登录")
    profile = auth.get_profile(username) or {}
    events = storage.list_events(limit=500) or []
    commands = storage.list_commands(limit=500) or []
    stamp = datetime.now().strftime("%Y%m%d-%H%M")

    if kind == "csv":
        rows = [
            ("账号", profile.get("username") or username),
            ("显示名", profile.get("display_name") or ""),
            ("备注邮箱", profile.get("email") or ""),
            ("头像", "自定义图片" if str(profile.get("avatar") or "").startswith("data:image") else (profile.get("avatar") or "")),
            ("创建时间", str(profile.get("created_at") or "")),
            ("更新时间", str(profile.get("updated_at") or "")),
            ("在线设备", ", ".join(active_connections.keys()) or "无"),
            ("导出时间", datetime.now().strftime("%Y-%m-%d %H:%M:%S")),
        ]
        buf = io.StringIO()
        writer = csv.writer(buf)
        writer.writerow(["项目", "内容"])
        writer.writerows(rows)
        payload = buf.getvalue().encode("utf-8-sig")
        filename = f"账号资料-{stamp}.csv"
        return Response(
            content=payload,
            media_type="text/csv; charset=utf-8",
            headers={"Content-Disposition": _attachment(filename)},
        )

    # 默认打 ZIP：账号资料 + 操作摘要 + 命令投递记录 + 说明
    profile_csv = io.StringIO()
    w = csv.writer(profile_csv)
    w.writerow(["项目", "内容"])
    w.writerow(["账号", profile.get("username") or username])
    w.writerow(["显示名", profile.get("display_name") or ""])
    w.writerow(["备注邮箱", profile.get("email") or ""])
    w.writerow(["创建时间", str(profile.get("created_at") or "")])
    w.writerow(["更新时间", str(profile.get("updated_at") or "")])
    w.writerow(["在线设备", ", ".join(active_connections.keys()) or "无"])
    w.writerow(["导出时间", datetime.now().strftime("%Y-%m-%d %H:%M:%S")])

    summary_csv = io.StringIO()
    ws = csv.writer(summary_csv)
    ws.writerow(["时间", "类型", "设备", "级别", "详情"])
    for e in events:
        ws.writerow([
            e.get("timestamp") or "",
            e.get("type") or "",
            e.get("device_id") or "",
            e.get("level") or "",
            e.get("detail") or "",
        ])

    cmd_csv = io.StringIO()
    wc = csv.writer(cmd_csv)
    wc.writerow(["时间", "设备", "命令", "状态", "结果"])
    for c in commands:
        wc.writerow([
            c.get("created_at") or "",
            c.get("device_id") or "",
            c.get("command_json") or "",
            c.get("status") or "",
            c.get("result_json") or "",
        ])

    readme = (
        "VW 服务端 · 本地导出包\r\n"
        f"导出时间：{datetime.now().strftime('%Y-%m-%d %H:%M:%S')}\r\n"
        f"账号：{profile.get('username') or username}\r\n\r\n"
        "包含文件：\r\n"
        "  账号资料.csv        账号、显示名、在线设备等\r\n"
        "  操作摘要.csv        最近的审计事件（登录、投屏、命令等）\r\n"
        "  命令投递记录.csv    每条命令的下发与回执状态\r\n\r\n"
        "说明：这些内容全部来自服务端本地数据库，不会上传到任何第三方，\r\n"
        "      也不需要配置邮件服务器。用 Excel / WPS 直接打开 CSV 即可（已带 BOM，中文不乱码）。\r\n"
    )

    zip_buf = io.BytesIO()
    with zipfile.ZipFile(zip_buf, "w", zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("账号资料.csv", profile_csv.getvalue().encode("utf-8-sig"))
        zf.writestr("操作摘要.csv", summary_csv.getvalue().encode("utf-8-sig"))
        zf.writestr("命令投递记录.csv", cmd_csv.getvalue().encode("utf-8-sig"))
        zf.writestr("说明.txt", readme.encode("utf-8"))
    zip_buf.seek(0)

    storage.add_event(
        "account_exported",
        detail={"username": username, "kind": "zip", "events": len(events), "commands": len(commands)},
        level="info",
    )
    filename = f"VW-导出-{stamp}.zip"
    return Response(
        content=zip_buf.getvalue(),
        media_type="application/zip",
        headers={"Content-Disposition": _attachment(filename)},
    )


def _attachment(filename: str) -> str:
    """中文文件名要用 RFC 5987 的 filename*，否则浏览器拿到的是乱码。"""
    from urllib.parse import quote

    return f"attachment; filename=export.csv; filename*=UTF-8''{quote(filename)}"


@app.get("/api/account/mail/status")
async def api_account_mail_status(token: str = Query(default="")):
    if auth.verify_session(token) is None:
        raise HTTPException(status_code=401, detail="请先登录")
    return {"configured": mailer.is_configured()}


@app.get("/api/commands")
async def list_available_commands():
    """获取可用命令列表"""
    return {
        "commands": [
            # 系统控制
            {"category": "system", "command": "get_volume", "name": "获取音量", "description": "获取当前系统音量"},
            {"category": "system", "command": "set_volume", "name": "设置音量", "description": "设置系统音量 (0-15)", "params": {"level": "0-15"}},
            {"category": "system", "command": "get_brightness", "name": "获取亮度", "description": "获取当前屏幕亮度"},
            {"category": "system", "command": "set_brightness", "name": "设置亮度", "description": "设置屏幕亮度 (0-255)", "params": {"level": "0-255"}},
            {"category": "system", "command": "screenshot", "name": "截屏", "description": "截取设备屏幕（需授权）", "limited": True},
            {"category": "system", "command": "toggle_wifi", "name": "切换WiFi", "description": "开关WiFi（Android 10+ 受限）", "limited": True},
            {"category": "system", "command": "toggle_bluetooth", "name": "切换蓝牙", "description": "开关蓝牙", "params": {}},
            {"category": "system", "command": "toggle_flashlight", "name": "切换闪光灯", "description": "开关闪光灯"},
            {"category": "system", "command": "lock_screen", "name": "锁屏", "description": "锁定设备（需设备管理员权限）", "limited": True},
            {"category": "system", "command": "unlock_screen", "name": "解锁", "description": "解锁设备（非 root 不可用）", "limited": True},
            {"category": "system", "command": "go_home", "name": "返回桌面", "description": "返回主屏幕"},
            {"category": "system", "command": "go_back", "name": "返回", "description": "返回上一页（需 Activity 上下文）", "limited": True},
            {"category": "system", "command": "app_stop", "name": "停止应用", "description": "尝试停止后台进程（能力有限）", "params": {"package": "应用包名"}, "limited": True},
            {"category": "system", "command": "app_launch", "name": "启动应用", "description": "启动指定应用", "params": {"package": "应用包名"}},
            # 通知
            {"category": "notification", "command": "show_toast", "name": "Toast消息", "description": "显示短暂提示", "params": {"message": "提示内容", "duration": "short/long"}},
            {"category": "notification", "command": "show_dialog", "name": "弹窗消息", "description": "显示对话框", "params": {"title": "标题", "message": "内容"}},
            {"category": "notification", "command": "show_notification", "name": "通知栏消息", "description": "在通知栏显示消息", "params": {"title": "标题", "message": "内容", "priority": "high"}},
            # 音频
            {"category": "audio", "command": "play_audio", "name": "播放音频", "description": "播放音频文件", "params": {"url": "音频URL"}},
            {"category": "audio", "command": "stop_audio", "name": "停止播放", "description": "停止当前音频播放"},
            {"category": "audio", "command": "set_ringer_volume", "name": "设置铃声音量", "description": "设置铃声音量 (0-7)", "params": {"level": "0-7"}},
            # 设备信息
            {"category": "info", "command": "get_battery", "name": "获取电量", "description": "获取电池信息"},
            {"category": "info", "command": "get_storage", "name": "获取存储", "description": "获取存储空间信息"},
            {"category": "info", "command": "get_network", "name": "获取网络", "description": "获取网络信息"},
            {"category": "info", "command": "get_device_info", "name": "获取设备信息", "description": "获取设备详细信息"},
            {"category": "info", "command": "get_installed_apps", "name": "获取已装应用", "description": "获取已安装应用列表"},
        ]
    }


# 音频上传、列表和文件访问统一由 app.routers.audio 提供。


# 挂载静态文件
STATIC_DIR = os.path.join(os.path.dirname(__file__), "static")
if os.path.exists(STATIC_DIR):
    app.mount("/static", StaticFiles(directory=STATIC_DIR), name="static")
