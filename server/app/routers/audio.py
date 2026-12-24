import os
import re
import shutil

from fastapi import APIRouter, File, HTTPException, UploadFile
from fastapi.responses import FileResponse

from ..upload_dedupe import find_existing, hash_bytes, remember, remove_filename

router = APIRouter()

AUDIO_DIR = os.path.abspath(
    os.path.join(os.path.dirname(__file__), "..", "..", "uploads", "audio")
)
LEGACY_AUDIO_DIR = os.path.abspath(
    os.path.join(os.path.dirname(__file__), "..", "uploads", "audio")
)
os.makedirs(AUDIO_DIR, exist_ok=True)

# 早期版本把音频保存在 server/app/uploads/audio，首次启动时迁移到统一目录。
if os.path.isdir(LEGACY_AUDIO_DIR) and os.path.normpath(LEGACY_AUDIO_DIR) != os.path.normpath(AUDIO_DIR):
    for legacy_name in os.listdir(LEGACY_AUDIO_DIR):
        legacy_path = os.path.join(LEGACY_AUDIO_DIR, legacy_name)
        target_path = os.path.join(AUDIO_DIR, legacy_name)
        if os.path.isfile(legacy_path) and not os.path.exists(target_path):
            try:
                shutil.copy2(legacy_path, target_path)
            except OSError:
                pass

ALLOWED_EXTENSIONS = (".mp3", ".wav", ".ogg", ".aac", ".flac", ".m4a")
ALLOWED_CONTENT_TYPES = {
    "audio/mpeg",
    "audio/mp3",
    "audio/wav",
    "audio/x-wav",
    "audio/ogg",
    "audio/aac",
    "audio/flac",
    "audio/mp4",
    "audio/x-m4a",
}

INVALID_FILENAME_CHARS = re.compile(r'[\\/:*?"<>|\x00-\x1f]+')


def safe_filename(filename: str) -> str:
    """保留中文等可读字符，去掉路径和 Windows 非法字符。"""
    name = os.path.basename(filename or "audio")
    name = INVALID_FILENAME_CHARS.sub("_", name).strip().strip(".")
    return name or "audio"


def unique_path(filename: str) -> tuple[str, str]:
    original = safe_filename(filename)
    base, ext = os.path.splitext(original)
    ext = ext.lower()
    candidate = original
    save_path = os.path.join(AUDIO_DIR, candidate)
    counter = 1

    while os.path.exists(save_path):
        candidate = f"{base}_{counter}{ext}"
        save_path = os.path.join(AUDIO_DIR, candidate)
        counter += 1

    return candidate, save_path


@router.post("/api/audio/upload")
async def upload_audio(file: UploadFile = File(...)):
    """上传音频文件。"""
    original_name = file.filename or "audio"
    ext = os.path.splitext(original_name)[1].lower()
    content_type = (file.content_type or "").lower()

    if ext not in ALLOWED_EXTENSIONS and content_type not in ALLOWED_CONTENT_TYPES:
        raise HTTPException(
            status_code=400,
            detail=f"不支持的音频格式：{ext or content_type}。支持 MP3/WAV/OGG/AAC/FLAC/M4A。",
        )

    content = await file.read()
    if not content:
        raise HTTPException(status_code=400, detail="音频文件为空")

    duplicate = find_existing(AUDIO_DIR, content, ALLOWED_EXTENSIONS)
    if duplicate:
        existing_name, sha256 = duplicate
        raise HTTPException(
            status_code=409,
            detail={
                "message": "检测到内容完全相同的音频，已阻止重复上传",
                "filename": existing_name,
                "url": f"/api/audio/{existing_name}",
                "sha256": sha256,
                "duplicate": True,
            },
        )

    filename, save_path = unique_path(original_name)
    sha256 = hash_bytes(content)
    with open(save_path, "wb") as f:
        f.write(content)
    remember(AUDIO_DIR, sha256, filename)

    return {
        "filename": filename,
        "original_filename": safe_filename(original_name),
        "size": len(content),
        "sha256": sha256,
        "url": f"/api/audio/{filename}",
    }


@router.get("/api/audio/list")
async def list_audio_files():
    """列出已上传的音频文件。"""
    files = []
    for filename in sorted(os.listdir(AUDIO_DIR), reverse=True):
        path = os.path.join(AUDIO_DIR, filename)
        if not os.path.isfile(path):
            continue
        if not filename.lower().endswith(ALLOWED_EXTENSIONS):
            continue

        files.append(
            {
                "name": filename,
                "size": os.path.getsize(path),
                "url": f"/api/audio/{filename}",
            }
        )

    return {"files": files}


@router.get("/api/audio/{filename}")
async def serve_audio(filename: str):
    """提供音频文件播放/下载。"""
    filename = safe_filename(filename)
    filepath = os.path.join(AUDIO_DIR, filename)

    if not os.path.isfile(filepath):
        raise HTTPException(status_code=404, detail="文件不存在")

    return FileResponse(filepath)


@router.delete("/api/audio/{filename}")
async def delete_audio(filename: str):
    """删除已上传音频；只允许删除统一音频目录内的音频文件。"""
    filename = safe_filename(filename)
    if not filename.lower().endswith(ALLOWED_EXTENSIONS):
        raise HTTPException(status_code=400, detail="只能删除音频文件")

    audio_root = os.path.realpath(AUDIO_DIR)
    filepath = os.path.realpath(os.path.join(audio_root, filename))
    if os.path.commonpath([audio_root, filepath]) != audio_root:
        raise HTTPException(status_code=400, detail="非法文件路径")

    if not os.path.isfile(filepath):
        raise HTTPException(status_code=404, detail="文件不存在")

    try:
        os.remove(filepath)
        remove_filename(AUDIO_DIR, filename)
    except OSError as exc:
        raise HTTPException(status_code=500, detail=f"删除失败：{exc}") from exc

    return {"success": True, "filename": filename}
