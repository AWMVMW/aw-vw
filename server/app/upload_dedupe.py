"""上传文件内容去重。

使用 SHA-256 判断字节内容是否完全相同。索引文件放在对应上传目录中；
即使索引缺失，也会先用“文件大小相同 + 哈希相同”兜底扫描一次。
"""

from __future__ import annotations

import hashlib
import json
import os
from typing import Iterable

INDEX_FILENAME = ".hash-index.json"


def hash_bytes(content: bytes) -> str:
    return hashlib.sha256(content).hexdigest()


def _index_path(directory: str) -> str:
    return os.path.join(directory, INDEX_FILENAME)


def _load_index(directory: str) -> dict[str, str]:
    path = _index_path(directory)
    if not os.path.isfile(path):
        return {}
    try:
        with open(path, "r", encoding="utf-8") as f:
            data = json.load(f)
        if isinstance(data, dict):
            return {str(k): str(v) for k, v in data.items()}
    except (OSError, ValueError):
        pass
    return {}


def _save_index(directory: str, index: dict[str, str]) -> None:
    path = _index_path(directory)
    tmp_path = path + ".tmp"
    try:
        with open(tmp_path, "w", encoding="utf-8") as f:
            json.dump(index, f, ensure_ascii=False, indent=2)
        os.replace(tmp_path, path)
    except OSError:
        # 索引写入失败不应影响正常上传。
        try:
            if os.path.exists(tmp_path):
                os.remove(tmp_path)
        except OSError:
            pass


def _hash_file(path: str) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def find_existing(
    directory: str,
    content: bytes,
    allowed_extensions: Iterable[str] | None = None,
) -> tuple[str, str] | None:
    """返回 (已存在文件名, sha256)；没有重复时返回 None。"""
    if not content:
        return None

    sha256 = hash_bytes(content)
    size = len(content)
    allowed = {ext.lower() for ext in allowed_extensions} if allowed_extensions else None

    index = _load_index(directory)
    indexed_name = index.get(sha256)
    if indexed_name:
        indexed_path = os.path.join(directory, indexed_name)
        if os.path.isfile(indexed_path) and os.path.getsize(indexed_path) == size:
            return indexed_name, sha256
        index.pop(sha256, None)

    # 兼容索引建立前已经上传的文件：先按大小筛选，避免逐个哈希全部大文件。
    for name in os.listdir(directory):
        if name == INDEX_FILENAME or name.startswith("."):
            continue
        path = os.path.join(directory, name)
        if not os.path.isfile(path):
            continue
        if allowed is not None and os.path.splitext(name)[1].lower() not in allowed:
            continue
        try:
            if os.path.getsize(path) != size:
                continue
            if _hash_file(path) == sha256:
                index[sha256] = name
                _save_index(directory, index)
                return name, sha256
        except OSError:
            continue

    return None


def remember(directory: str, sha256: str, filename: str) -> None:
    index = _load_index(directory)
    index[sha256] = filename
    _save_index(directory, index)


def remove_filename(directory: str, filename: str) -> None:
    index = _load_index(directory)
    stale_keys = [key for key, value in index.items() if value == filename]
    if not stale_keys:
        return
    for key in stale_keys:
        index.pop(key, None)
    _save_index(directory, index)
