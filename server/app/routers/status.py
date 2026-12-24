from fastapi import APIRouter, Query, HTTPException

from app import auth

router = APIRouter()


@router.get("/api/status")
async def get_server_status(token: str = Query(default="")):
    """获取服务端运行状态（需登录）。"""
    if auth.verify_session(token) is None:
        raise HTTPException(status_code=401, detail="未登录或登录已过期")

    import psutil
    from app.main import active_connections

    return {
        "server_time": __import__("datetime").datetime.now().isoformat(),
        "online_devices": len(active_connections),
        "device_list": list(active_connections.keys()),
        "system": {
            "cpu_percent": psutil.cpu_percent(interval=1),
            "memory": {
                "total": psutil.virtual_memory().total,
                "used": psutil.virtual_memory().used,
                "percent": psutil.virtual_memory().percent,
            },
            "disk": {
                "total": psutil.disk_usage("/").total,
                "used": psutil.disk_usage("/").used,
                "percent": psutil.disk_usage("/").percent,
            },
        },
    }
