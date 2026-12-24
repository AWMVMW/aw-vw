package org.aw.agent

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.FileProvider

/**
 * 打开已下载文件的兼容层。
 *
 * 关键问题：Android 7 起，把 file:// 地址丢给别的应用会被系统拦下
 * （FileUriExposedException），Android 10 之后还叠加了分区存储。
 * 所以调用方给什么地址，这里都先换成可共享的 content:// 地址再发 Intent。
 */
object OpenFileCompat {
    private const val TAG = "OpenFileCompat"

    /** file:// → content://。优先用 MediaStore 的官方媒体地址，其次用自家 FileProvider。 */
    fun resolve(context: Context, uri: Uri): Uri {
        if (!"file".equals(uri.scheme, true)) return uri
        val path = uri.path ?: return uri
        val file = java.io.File(path)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val mediaUri = runCatching { MediaStore.getMediaUri(context, uri) }.getOrNull()
            if (mediaUri != null) return mediaUri
        }

        val provided = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.getOrNull()
        if (provided != null) return provided

        Log.w(TAG, "无法把 $uri 转成 content 地址，部分系统会拒绝打开")
        return uri
    }

    /** 依次尝试 下载器给的 MIME → 按扩展名猜的 MIME → 任意类型，成功打开返回 true。 */
    fun tryOpen(context: Context, uri: Uri, fileName: String, dmMime: String? = null): Boolean {
        val target = resolve(context, uri)
        val candidates = listOfNotNull(
            dmMime?.takeIf { it.isNotBlank() && it != "*/*" },
            guessMime(fileName),
            "*/*"
        ).distinct()

        for (mime in candidates) {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(target, mime)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val result = runCatching { context.startActivity(intent) }
            if (result.isSuccess) return true
            val error = result.exceptionOrNull()
            Log.w(TAG, "打开失败 mime=$mime uri=$target", error)
            // 被权限/URI 暴露策略拦下时，换成别的 MIME 也一样打不开，直接结束
            if (error is SecurityException) return false
        }
        return false
    }

    fun guessMime(fileName: String): String? =
        when (fileName.substringAfterLast('.', "").lowercase()) {
            "mp4" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "3gp" -> "video/3gpp"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "flv" -> "video/x-flv"
            "ts" -> "video/mp2t"
            "m3u8" -> "application/x-mpegURL"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "bmp" -> "image/bmp"
            "heic" -> "image/heic"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/x-wav"
            "m4a" -> "audio/mp4"
            "ogg" -> "audio/ogg"
            "flac" -> "audio/flac"
            "amr" -> "audio/amr"
            "aac" -> "audio/aac"
            "pdf" -> "application/pdf"
            "txt" -> "text/plain"
            "md" -> "text/markdown"
            "html", "htm" -> "text/html"
            "json" -> "application/json"
            "xml" -> "text/xml"
            "csv" -> "text/csv"
            "apk" -> "application/vnd.android.package-archive"
            "zip" -> "application/zip"
            "rar" -> "application/x-rar-compressed"
            "7z" -> "application/x-7z-compressed"
            "doc" -> "application/msword"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "xls" -> "application/vnd.ms-excel"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "ppt" -> "application/vnd.ms-powerpoint"
            "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            else -> null
        }

    fun isMedia(fileName: String): Boolean =
        guessMime(fileName)?.startsWith("video/") == true ||
            guessMime(fileName)?.startsWith("audio/") == true
}
