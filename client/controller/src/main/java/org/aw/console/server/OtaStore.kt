package org.aw.console.server

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 内嵌 OTA 清单与安装包存储，对齐后端 routers/ops.py 的 releases 目录约定。
 *
 * 目录：filesDir/ota/releases/
 * 清单：latest-agent.json / latest-console.json（agent 兜底历史 latest.json）
 * 无清单文件时视为未托管更新包，latest 返回 available:false。
 * 上传发布入口后置，此处先就位清单读取与安装包下载框架。
 */
class OtaStore(context: Context) {

    private val releases = File(context.filesDir, "ota/releases").apply { mkdirs() }

    private val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    private fun normalizeProduct(product: String?): String =
        if (product == "console") "console" else "agent"

    /** 读取指定产品的清单；无文件或解析失败返回空对象。 */
    fun readManifest(product: String?): JSONObject {
        val p = normalizeProduct(product)
        var path = File(releases, "latest-$p.json")
        // agent 兜底历史单文件 latest.json
        if (p == "agent" && !path.isFile) path = File(releases, "latest.json")
        if (!path.isFile) return JSONObject()
        return runCatching {
            val raw = path.readText(Charsets.UTF_8)
            JSONObject(raw)
        }.getOrElse { JSONObject() }
    }

    /** 组装 latest 响应；无清单或版本不高于客户端时 available:false。 */
    fun latest(product: String?, clientVersionCode: Int, platform: String?): JSONObject {
        val manifest = readManifest(product)
        if (manifest.length() == 0) return JSONObject().put("available", false)
        val latestCode = manifest.optInt("version_code", 0)
        val manifestPlatform = manifest.optString("platform", "android")
        val platformOk = platform.isNullOrBlank() || platform == manifestPlatform
        val available = platformOk && latestCode > clientVersionCode
        return JSONObject().apply {
            put("available", available)
            put("platform", manifestPlatform)
            put("version_name", manifest.optString("version_name", ""))
            put("version_code", latestCode)
            put("release_notes", manifest.optString("release_notes", ""))
            put("size", manifest.optLong("size", 0))
            put("sha256", manifest.optString("sha256", ""))
            put("download_url", manifest.optString("download_url", ""))
            put("published_at", manifest.optString("published_at", ""))
        }
    }

    /** 发布安装包并写入对应产品清单，返回对齐后端的清单对象。 */
    fun publish(
        product: String?,
        versionName: String,
        versionCode: Int,
        releaseNotes: String,
        content: ByteArray,
    ): JSONObject {
        val p = normalizeProduct(product)
        val prefix = if (p == "console") "aw-console" else "aw-agent"
        val filename = "$prefix-$versionCode.apk"
        File(releases, filename).writeBytes(content)
        val manifest = JSONObject().apply {
            put("platform", "android")
            put("product", p)
            put("version_name", versionName.trim())
            put("version_code", versionCode)
            put("release_notes", releaseNotes.trim())
            put("filename", filename)
            put("download_url", "/api/ota/download/$filename")
            put("size", content.size)
            put("sha256", sha256Hex(content))
            put("published_at", nowIso())
        }
        writeManifest(p, manifest)
        return manifest
    }

    private fun writeManifest(product: String, manifest: JSONObject) {
        val path = File(releases, "latest-$product.json")
        path.writeText(manifest.toString(), Charsets.UTF_8)
    }

    private fun nowIso(): String = isoFmt.format(Date())

    private fun sha256Hex(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    /** 按文件名安全取安装包；路径穿越或不存在返回 null。 */
    fun resolveApk(filename: String?): File? {
        if (filename.isNullOrBlank()) return null
        val base = filename.substringAfterLast('/').substringAfterLast('\\')
        if (base.startsWith(".") || base.contains("..")) return null
        if (!base.lowercase(Locale.US).endsWith(".apk")) return null
        val path = File(releases, base).canonicalFile
        val root = releases.canonicalFile
        if (!path.path.startsWith(root.path + File.separator)) return null
        return if (path.isFile) path else null
    }
}
