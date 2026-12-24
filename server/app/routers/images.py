import os
import re

from fastapi import APIRouter, File, HTTPException, UploadFile
from fastapi.responses import FileResponse

from ..upload_dedupe import find_existing, hash_bytes, remember, remove_filename

router = APIRouter()

IMAGE_DIR = os.path.abspath(
    os.path.join(os.path.dirname(__file__), "..", "..", "uploads", "images")
)
os.makedirs(IMAGE_DIR, exist_ok=True)

ALLOWED_EXTENSIONS = (".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp")
ALLOWED_CONTENT_TYPES = {
    "image/jpeg",
    "image/png",
    "image/gif",
    "image/webp",
    "image/bmp",
}
INVALID_FILENAME_CHARS = re.compile(r'[\\/:*?"<>|\x00-\x1f]+')


def safe_filename(filename: str) -> str:
    name = os.path.basename(filename or "image")
    name = INVALID_FILENAME_CHARS.sub("_", name).strip().strip(".")
    return name or "image"


def unique_path(filename: str) -> tuple[str, str]:
    original = safe_filename(filename)
    base, ext = os.path.splitext(original)
    ext = ext.lower()
    candidate = original
    save_path = os.path.join(IMAGE_DIR, candidate)
    counter = 1
    while os.path.exists(save_path):
        candidate = f"{base}_{counter}{ext}"
        save_path = os.path.join(IMAGE_DIR, candidate)
        counter += 1
    return candidate, save_path


@router.post("/api/images/upload")
async def upload_image(file: UploadFile = File(...)):
    ext = os.path.splitext(file.filename or "")[1].lower()
    content_type = (file.content_type or "").lower()
    if ext not in ALLOWED_EXTENSIONS and content_type not in ALLOWED_CONTENT_TYPES:
        raise HTTPException(status_code=400, detail="仅支持 JPG/PNG/GIF/WebP/BMP 图片")

    content = await file.read()
    if not content:
        raise HTTPException(status_code=400, detail="图片为空")

    duplicate = find_existing(IMAGE_DIR, content, ALLOWED_EXTENSIONS)
    if duplicate:
        existing_name, sha256 = duplicate
        raise HTTPException(
            status_code=409,
            detail={
                "message": "检测到内容完全相同的图片，已阻止重复上传",
                "filename": existing_name,
                "url": f"/api/images/{existing_name}",
                "sha256": sha256,
                "duplicate": True,
            },
        )

    filename, save_path = unique_path(file.filename or "image")
    sha256 = hash_bytes(content)
    with open(save_path, "wb") as f:
        f.write(content)
    remember(IMAGE_DIR, sha256, filename)

    return {
        "filename": filename,
        "size": len(content),
        "sha256": sha256,
        "url": f"/api/images/{filename}",
    }


@router.get("/api/images/list")
async def list_images():
    files = []
    for filename in sorted(os.listdir(IMAGE_DIR), reverse=True):
        path = os.path.join(IMAGE_DIR, filename)
        if os.path.isfile(path) and filename.lower().endswith(ALLOWED_EXTENSIONS):
            files.append({
                "name": filename,
                "size": os.path.getsize(path),
                "url": f"/api/images/{filename}",
            })
    return {"files": files}


@router.get("/api/images/{filename}")
async def serve_image(filename: str):
    filename = safe_filename(filename)
    path = os.path.join(IMAGE_DIR, filename)
    if not os.path.isfile(path):
        raise HTTPException(status_code=404, detail="图片不存在")
    return FileResponse(path)


@router.delete("/api/images/{filename}")
async def delete_image(filename: str):
    filename = safe_filename(filename)
    if not filename.lower().endswith(ALLOWED_EXTENSIONS):
        raise HTTPException(status_code=400, detail="只能删除图片文件")

    root = os.path.realpath(IMAGE_DIR)
    path = os.path.realpath(os.path.join(root, filename))
    if os.path.commonpath([root, path]) != root:
        raise HTTPException(status_code=400, detail="非法文件路径")
    if not os.path.isfile(path):
        raise HTTPException(status_code=404, detail="图片不存在")

    try:
        os.remove(path)
        remove_filename(IMAGE_DIR, filename)
    except OSError as exc:
        raise HTTPException(status_code=500, detail=f"删除失败：{exc}") from exc

    return {"success": True, "filename": filename}
