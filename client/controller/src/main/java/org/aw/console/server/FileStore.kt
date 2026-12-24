package org.aw.console.server

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale

/**
 * 内嵌媒体文件存储：图片 / 音频 / 普通文件三类，落 App 私有 files 目录。
 * 结构与返回字段对齐 Python 后端 routers/images.py、audio.py、files.py；
 * 去重索引为内存态（重启重建），同名文件自动追加序号，避免覆盖。
 */
class FileStore(context: Context) {

    private val root = File(context.filesDir, "uploads").apply { mkdirs() }

    /** 分类键 -> 子目录与扩展名白名单。 */
    private val kinds: Map<String, Kind> = listOf(
        Kind("images", setOf(".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp"), File(root, "images")),
        Kind("audio", setOf(".mp3", ".wav", ".ogg", ".aac", ".flac", ".m4a"), File(root, "audio")),
        Kind("files", setOf(
            ".mp4", ".mkv", ".mov", ".webm", ".3gp", ".m4v", ".ts",
            ".txt", ".md", ".pdf", ".doc", ".docx", ".xls", ".xlsx",
            ".ppt", ".pptx", ".csv", ".json", ".xml", ".log",
            ".zip", ".rar", ".7z", ".tar", ".gz", ".apk"
        ), File(root, "files")),
    ).associateBy { it.key }

    /** 内存态 sha256 -> 文件名（按分类），用于内容去重提示。 */
    private val dedupe = HashMap<String, String>()

    private val INVALID = Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]+")

    private data class Kind(val key: String, val exts: Set<String>, val dir: File)

    fun allowedExt(kind: String, ext: String): Boolean {
        val k = kinds[kind] ?: return false
        return ext.lowercase(Locale.US) in k.exts
    }

    fun classify(kind: String, filename: String): String {
        if (kind != "files") return kind
        val ext = extOf(filename)
        return when {
            ext in setOf(".mp4", ".mkv", ".mov", ".webm", ".3gp", ".m4v", ".ts") -> "video"
            ext in setOf(".txt", ".md", ".csv", ".json", ".xml", ".log") -> "text"
            else -> "document"
        }
    }

    /** 保存上传字节；返回对齐后端的结果对象。 */
    fun save(kind: String, originalName: String, content: ByteArray): JSONObject {
        val k = kinds[kind] ?: throw IllegalArgumentException("未知分类")
        k.dir.mkdirs()
        val safe = safeName(originalName, fallback = kind)
        val ext = extOf(safe)
        val sha = sha256(content)

        val existing = dedupe["$kind:$sha"]
        if (existing != null && File(k.dir, existing).exists()) {
            return JSONObject().apply {
                put("duplicate", true)
                put("filename", existing)
                put("size", content.size)
                put("sha256", sha)
                put("url", "/api/$kind/$existing")
            }
        }

        val (name, path) = uniquePath(k.dir, safe, ext)
        path.writeBytes(content)
        dedupe["$kind:$sha"] = name

        val out = JSONObject().apply {
            put("filename", name)
            put("size", content.size)
            put("sha256", sha)
            put("url", "/api/$kind/$name")
        }
        if (kind == "files") out.put("kind", classify(kind, name))
        return out
    }

    fun list(kind: String): JSONArray {
        val k = kinds[kind] ?: return JSONArray()
        val dir = k.dir
        val out = JSONArray()
        val files = dir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() } ?: return out
        for (f in files) {
            if (f.name.startsWith(".")) continue
            if (!allowedExt(kind, extOf(f.name))) continue
            out.put(JSONObject().apply {
                put("name", f.name)
                put("size", f.length())
                put("url", "/api/$kind/${f.name}")
                if (kind == "files") put("kind", classify(kind, f.name))
            })
        }
        return out
    }

    fun resolve(kind: String, filename: String): File? {
        val k = kinds[kind] ?: return null
        val safe = safeName(filename, fallback = kind)
        val path = File(k.dir, safe).canonicalFile
        val rootDir = k.dir.canonicalFile
        if (!path.path.startsWith(rootDir.path + File.separator) && path != rootDir) return null
        return if (path.isFile) path else null
    }

    fun delete(kind: String, filename: String): Boolean {
        val k = kinds[kind] ?: return false
        val safe = safeName(filename, fallback = kind)
        val path = File(k.dir, safe).canonicalFile
        val rootDir = k.dir.canonicalFile
        if (!path.path.startsWith(rootDir.path + File.separator)) return false
        if (!path.isFile) return false
        dedupe.values.removeIf { it == safe }
        return path.delete()
    }

    fun mimeOf(filename: String): String {
        return when (extOf(filename).lowercase(Locale.US)) {
            ".jpg", ".jpeg" -> "image/jpeg"
            ".png" -> "image/png"
            ".gif" -> "image/gif"
            ".webp" -> "image/webp"
            ".bmp" -> "image/bmp"
            ".mp3" -> "audio/mpeg"
            ".wav" -> "audio/wav"
            ".ogg" -> "audio/ogg"
            ".aac" -> "audio/aac"
            ".flac" -> "audio/flac"
            ".m4a" -> "audio/mp4"
            ".mp4" -> "video/mp4"
            ".webm" -> "video/webm"
            ".mov" -> "video/quicktime"
            ".pdf" -> "application/pdf"
            ".apk" -> "application/vnd.android.package-archive"
            ".zip" -> "application/zip"
            ".json" -> "application/json"
            ".txt", ".md", ".csv", ".log" -> "text/plain; charset=utf-8"
            else -> "application/octet-stream"
        }
    }

    private fun uniquePath(dir: File, safe: String, ext: String): Pair<String, File> {
        val base = safe.removeSuffix(ext)
        var candidate = safe
        var counter = 1
        var path = File(dir, candidate)
        while (path.exists()) {
            candidate = "${base}_$counter$ext"
            path = File(dir, candidate)
            counter++
        }
        return candidate to path
    }

    private fun safeName(name: String, fallback: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = INVALID.replace(base, "_").trim().trim('.')
        return cleaned.ifBlank { fallback }
    }

    private fun extOf(name: String): String {
        val idx = name.lastIndexOf('.')
        return if (idx >= 0) name.substring(idx).lowercase(Locale.US) else ""
    }

    private fun sha256(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
