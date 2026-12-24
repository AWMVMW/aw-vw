"""从 APK 里读 versionName / versionCode（纯 Python 解析二进制 AndroidManifest.xml）。

面板上传 OTA 时如果没填版本号，就用这里的解析结果，避免用户还要手动记 versionCode。
解析失败一律返回 (None, None)，由调用方兜底，不抛异常。
"""
from __future__ import annotations

import struct
import zipfile
from typing import Optional

ATTR_VERSION_CODE = "versionCode"
ATTR_VERSION_NAME = "versionName"


class _StringPool:
    def __init__(self, chunk: bytes) -> None:
        self.strings: list[str] = []
        try:
            (_type, header_size, _size, count, _style_count,
             flags, strings_start, _styles_start) = struct.unpack_from("<HHIIIIII", chunk, 0)
            self.utf8 = bool(flags & 0x100)
            offsets = struct.unpack_from(f"<{count}I", chunk, header_size)
            base = strings_start
            for off in offsets:
                self.strings.append(self._read(chunk, base + off))
        except Exception:
            self.strings = []

    def _read(self, chunk: bytes, pos: int) -> str:
        try:
            if self.utf8:
                # 两段变长长度（UTF-16 字符数 + UTF-8 字节数）
                n = chunk[pos]
                pos += 2 if n & 0x80 else 1
                n = chunk[pos]
                if n & 0x80:
                    n = ((n & 0x7F) << 8) | chunk[pos + 1]
                    pos += 2
                else:
                    pos += 1
                return chunk[pos:pos + n].decode("utf-8", "replace")
            n = struct.unpack_from("<H", chunk, pos)[0]
            pos += 2
            if n & 0x8000:
                n = ((n & 0x7FFF) << 16) | struct.unpack_from("<H", chunk, pos)[0]
                pos += 2
            return chunk[pos:pos + n * 2].decode("utf-16-le", "replace")
        except Exception:
            return ""

    def get(self, index: int) -> str:
        if 0 <= index < len(self.strings):
            return self.strings[index]
        return ""


def _typed_value(data_type: int, data: int, pool: _StringPool) -> Optional[str]:
    if data_type == 0x03:  # STRING
        return pool.get(data)
    if data_type in (0x10, 0x11):  # INT_DEC / INT_HEX
        return str(data)
    return None


def read_manifest_attrs(data: bytes) -> dict[str, str]:
    """返回 AndroidManifest <manifest> 上的属性字典（只取字符串/整数）。"""
    try:
        if len(data) < 8:
            return {}
        _t, _hs, total = struct.unpack_from("<HHI", data, 0)
        data = data[:total] if total and total <= len(data) else data
    except Exception:
        return {}

    pool = _StringPool(b"")
    pos = 8
    result: dict[str, str] = {}
    while pos + 8 <= len(data):
        try:
            ctype, header_size, csize = struct.unpack_from("<HHI", data, pos)
        except Exception:
            break
        if csize <= 0 or pos + csize > len(data):
            break
        chunk = data[pos:pos + csize]

        if ctype == 0x0001:  # string pool
            pool = _StringPool(chunk)
        elif ctype == 0x0102:  # start element
            try:
                (_ns, name_idx, attr_start, attr_size, attr_count,
                 _id, _cls, _style) = struct.unpack_from("<IIHHHHHH", chunk, 16)
            except Exception:
                pos += csize
                continue
            if pool.get(name_idx) == "manifest":
                for i in range(attr_count):
                    # attributeStart 是相对 attrExt（chunk 偏移 16）的偏移
                    off = 16 + attr_start + i * attr_size
                    try:
                        (_ans, aname, raw, _vsize, _res0,
                         dtype, vdata) = struct.unpack_from("<IIIHBBI", chunk, off)
                    except Exception:
                        continue
                    key = pool.get(aname)
                    val = _typed_value(dtype, vdata, pool)
                    if key and val is not None:
                        result[key] = val
                return result
        pos += csize
    return result


def read_apk_version(path: str) -> tuple[Optional[str], Optional[int]]:
    try:
        with zipfile.ZipFile(path) as zf:
            manifest = zf.read("AndroidManifest.xml")
    except Exception:
        return None, None
    attrs = read_manifest_attrs(manifest)
    name = attrs.get(ATTR_VERSION_NAME)
    code_text = attrs.get(ATTR_VERSION_CODE)
    code = None
    if code_text:
        try:
            code = int(code_text)
        except ValueError:
            code = None
    return name, code
