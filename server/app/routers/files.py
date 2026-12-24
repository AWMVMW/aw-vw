import os
import re

from fastapi import APIRouter, File, HTTPException, UploadFile
from fastapi.responses import FileResponse

from ..upload_dedupe import find_existing, hash_bytes, remember, remove_filename

router = APIRouter()

FILE_DIR = os.path.abspath(
    os.path.join(os.path.dirname(__file__), "..", "..", "uploads", "files")
)
os.makedirs(FILE_DIR, exist_ok=True)

ALLOWED_EXTENSIONS = {
    # 视频
    ".mp4", ".mkv", ".mov", ".webm", ".3gp", ".m4v", ".ts",
    # 文档/文本
    ".txt", ".md", ".pdf", ".doc", ".docx", ".xls", ".xlsx",
    ".ppt", ".pptx", ".csv", ".json", ".xml", ".log",
    # 压缩包和常见文件
    ".zip", ".rar", ".7z", ".tar", ".gz", ".apk",
}

ALLOWED_CONTENT_PREFIXES = ("video/", "text/")
ALLOWED_CONTENT_TYPES = {
    "application/pdf",
    "application/msword",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "application/vnd.ms-excel",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "application/vnd.ms-powerpoint",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    "application/zip",
    "application/x-zip-compressed",
    "application/x-rar-compressed",
    "application/x-7z-compressed",
    "application/json",
    "application/xml",
    "application/vnd.android.package-archive",
}

INVALID_FILENAME_CHARS = re.compile(r'[\\/:*?"<>|\x00-\x1f]+')


def safe_filename(filename: str) -> str:
    name = os.path.basename(filename or "file")
    name = INVALID_FILENAME_CHARS.sub("_", name).strip().strip(".")
    return name or "file"


def unique_path(filename: str) -> tuple[str, str]:
    original = safe_filename(filename)
    base, ext = os.path.splitext(original)
    candidate = original
    save_path = os.path.join(FILE_DIR, candidate)
    counter = 1
    while os.path.exists(save_path):
        candidate = f"{base}_{counter}{ext}"
        save_path = os.path.join(FILE_DIR, candidate)
        counter += 1
    return candidate, save_path


def file_kind(filename: str, content_type: str = "") -> str:
    ext = os.path.splitext(filename)[1].lower()
    if ext in {".mp4", ".mkv", ".mov", ".webm", ".3gp", ".m4v", ".ts"} or content_type.startswith("video/"):
        return "video"
    if ext in {".txt", ".md", ".csv", ".json", ".xml", ".log"} or content_type.startswith("text/"):
        return "text"
    return "document"


@router.post("/api/files/upload")
async def upload_file(file: UploadFile = File(...)):
    original = safe_filename(file.filename or "file")
    ext = os.path.splitext(original)[1].lower()
    content_type = (file.content_type or "").lower()

    allowed = (
        ext in ALLOWED_EXTENSIONS
        or any(content_type.startswith(prefix) for prefix in ALLOWED_CONTENT_PREFIXES)
        or content_type in ALLOWED_CONTENT_TYPES
    )
    if not allowed:
        raise HTTPException(status_code=400, detail=f"暂不支持该文件类型：{ext or content_type}")

    content = await file.read()
    if not content:
        raise HTTPException(status_code=400, detail="文件为空")

    duplicate = find_existing(FILE_DIR, content, ALLOWED_EXTENSIONS)
    if duplicate:
        existing_name, sha256 = duplicate
        raise HTTPException(
            status_code=409,
            detail={
                "message": "检测到内容完全相同的文件，已阻止重复上传",
                "filename": existing_name,
                "url": f"/api/files/{existing_name}",
                "sha256": sha256,
                "duplicate": True,
            },
        )

    filename, save_path = unique_path(original)
    sha256 = hash_bytes(content)
    with open(save_path, "wb") as f:
        f.write(content)
    remember(FILE_DIR, sha256, filename)

    return {
        "filename": filename,
        "size": len(content),
        "kind": file_kind(filename, content_type),
        "sha256": sha256,
        "url": f"/api/files/{filename}",
    }


@router.get("/api/files/list")
async def list_files():
    files = []
    for filename in sorted(os.listdir(FILE_DIR), reverse=True):
        if filename.startswith(".") or filename == ".hash-index.json":
            continue
        path = os.path.join(FILE_DIR, filename)
        if not os.path.isfile(path):
            continue
        ext = os.path.splitext(filename)[1].lower()
        if ext not in ALLOWED_EXTENSIONS:
            continue
        files.append({
            "name": filename,
            "size": os.path.getsize(path),
            "kind": file_kind(filename),
            "url": f"/api/files/{filename}",
        })
    return {"files": files}


@router.get("/api/files/{filename}")
async def serve_file(filename: str):
    filename = safe_filename(filename)
    path = os.path.join(FILE_DIR, filename)
    if not os.path.isfile(path):
        raise HTTPException(status_code=404, detail="文件不存在")
    return FileResponse(path)


@router.delete("/api/files/{filename}")
async def delete_file(filename: str):
    filename = safe_filename(filename)
    root = os.path.realpath(FILE_DIR)
    path = os.path.realpath(os.path.join(root, filename))
    if os.path.commonpath([root, path]) != root:
        raise HTTPException(status_code=400, detail="非法文件路径")
    if not os.path.isfile(path):
        raise HTTPException(status_code=404, detail="文件不存在")

    try:
        os.remove(path)
        remove_filename(FILE_DIR, filename)
    except OSError as exc:
        raise HTTPException(status_code=500, detail=f"删除失败：{exc}") from exc

    return {"success": True, "filename": filename}
