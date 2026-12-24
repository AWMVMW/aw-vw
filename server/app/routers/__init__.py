from fastapi import APIRouter

router = APIRouter()

@router.get("/api/devices")
async def get_devices():
    """获取设备列表（由主路由统一处理）"""
    return {"devices": []}
