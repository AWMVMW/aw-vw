from fastapi import APIRouter, Query, HTTPException

from app import auth

router = APIRouter()

# 活跃连接与设备缓存由 main.py 管理，这里只提供查询 API。


def _require_session(token: str) -> str:
    username = auth.verify_session(token)
    if username is None:
        raise HTTPException(status_code=401, detail="未登录或登录已过期")
    return username


@router.get("/api/devices")
async def list_devices(token: str = Query(default="")):
    """获取设备列表（devices 为当前在线 id，device_info 含全部已知档案）。"""
    _require_session(token)
    from app.main import active_connections, device_info

    return {
        "devices": list(active_connections.keys()),
        "device_info": device_info,
    }


@router.get("/api/devices/{device_id}")
async def get_device(device_id: str, token: str = Query(default="")):
    """获取单个设备信息。"""
    _require_session(token)
    from app.main import active_connections, device_info

    info = device_info.get(device_id, {})
    is_online = device_id in active_connections
    return {"device_id": device_id, "online": is_online, "info": info}
