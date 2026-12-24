"""
局域网自动发现（UDP 广播 Beacon）。

服务端（电脑版 FastAPI / 手机主控内嵌端）周期性向局域网广播自己的接入地址；
被控端监听固定 UDP 端口，收到 Beacon 后即可在列表里选择，免去手动输入 IP:端口。

Beacon 为 UTF-8 JSON，字段：
    p    固定 "aw"，标识本套件
    v    协议版本
    http HTTP 面板端口（被控端以此拼 ws://host:http 接入）
    ws   设备 WebSocket 端口（与 HTTP 分离时使用；同端口时等于 http）
    name 显示名（可选）

注意：广播只携带地址，不携带连接密钥；密钥仍由扫码 / 手动输入下发。
"""

import json
import socket
import threading
import time

DISCOVER_PORT = 18090
BEACON_INTERVAL_SEC = 3.0
_BEACON_MAGIC = "aw"


def beacon_payload(http_port: int, ws_port: int, name: str = "AW Console") -> bytes:
    body = {"p": _BEACON_MAGIC, "v": 1, "http": http_port, "ws": ws_port, "name": name}
    return json.dumps(body, ensure_ascii=False).encode("utf-8")


def _broadcast_once(sock: socket.socket, payload: bytes) -> None:
    try:
        sock.sendto(payload, ("255.255.255.255", DISCOVER_PORT))
    except Exception:
        # 单帧广播失败（网络瞬时抖动 / 无线隔离）不终止整个循环
        pass


def broadcast_loop(http_port: int, ws_port: int, stop_event: threading.Event,
                   name: str = "AW Console") -> None:
    """守护线程：周期广播 Beacon。退出时调用 stop_event.set()。"""
    payload = beacon_payload(http_port, ws_port, name)
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        while not stop_event.is_set():
            _broadcast_once(sock, payload)
            stop_event.wait(BEACON_INTERVAL_SEC)
    except Exception as exc:  # 线程兜底，避免异常拖垮宿主进程
        print(f"[discover] 广播线程异常: {exc}")
    finally:
        try:
            sock.close()
        except Exception:
            pass
