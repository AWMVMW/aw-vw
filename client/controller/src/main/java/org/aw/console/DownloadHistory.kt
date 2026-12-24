package org.aw.console

import android.content.Context
import org.json.JSONArray
import org.aw.console.R
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 壳内下载历史。
 *
 * 仅保存在本机 SharedPreferences，最多保留最近 100 条；记录的是主控端壳通过
 * DownloadManager 直链下载和 blob 桥落盘（CSV/ZIP 导出）产生的文件，不等同于
 * 系统 DownloadManager 的完整数据库。
 */
object DownloadHistory {
    private const val PREFS_NAME = "console_download_history"
    private const val KEY_RECORDS = "records_json"
    private const val MAX_RECORDS = 100

    const val STATUS_QUEUED = "已加入下载"
    const val STATUS_SUCCESS = "下载完成"
    const val STATUS_FAILED = "下载失败"
    private const val STATUS_PAUSED = "已暂停，等待系统下载器继续"
    private const val STATUS_DOWNLOADING = "下载中"

    fun add(
        context: Context,
        fileName: String,
        location: String = "",
        status: String = STATUS_QUEUED,
        url: String = "",
        downloadId: Long = -1L
    ) {
        val appContext = context.applicationContext
        val list = readArray(appContext)
        val now = System.currentTimeMillis()
        val item = JSONObject().apply {
            put("id", "${now}_${downloadId}_${(0..9999).random()}")
            put("time", now)
            put("name", fileName)
            put("type", typeOf(fileName))
            put("location", location)
            put("status", status)
            put("url", url)
            put("download_id", downloadId)
        }
        list.put(item)
        while (list.length() > MAX_RECORDS) {
            // JSONArray 没有 removeAt；重建时跳过最旧的第 0 条。
            val trimmed = JSONArray()
            for (i in 1 until list.length()) trimmed.put(list.getJSONObject(i))
            writeArray(appContext, trimmed)
            return
        }
        writeArray(appContext, list)
    }

    fun updateStatusByDownloadId(context: Context, downloadId: Long, status: String, location: String? = null) {
        if (downloadId < 0) return
        val appContext = context.applicationContext
        val list = readArray(appContext)
        var changed = false
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            if (item.optLong("download_id", -1L) == downloadId) {
                item.put("status", status)
                if (!location.isNullOrBlank()) item.put("location", location)
                changed = true
            }
        }
        if (changed) writeArray(appContext, list)
    }

    /** 回查系统下载器，刷新在途任务的状态与本地地址。 */
    fun refreshDownloadStatuses(context: Context) {
        val appContext = context.applicationContext
        val list = readArray(appContext)
        var changed = false
        val dm = appContext.getSystemService(Context.DOWNLOAD_SERVICE) as? android.app.DownloadManager ?: return

        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val downloadId = item.optLong("download_id", -1L)
            if (downloadId < 0) continue

            try {
                dm.query(android.app.DownloadManager.Query().setFilterById(downloadId))?.use { cursor ->
                    if (!cursor.moveToFirst()) return@use
                    val statusIndex = cursor.getColumnIndex(android.app.DownloadManager.COLUMN_STATUS)
                    val uriIndex = cursor.getColumnIndex(android.app.DownloadManager.COLUMN_LOCAL_URI)
                    if (statusIndex < 0) return@use

                    when (cursor.getInt(statusIndex)) {
                        android.app.DownloadManager.STATUS_SUCCESSFUL -> {
                            item.put("status", STATUS_SUCCESS)
                            if (uriIndex >= 0) {
                                cursor.getString(uriIndex)?.takeIf { it.isNotBlank() }?.let {
                                    item.put("location", it)
                                }
                            }
                            changed = true
                        }
                        android.app.DownloadManager.STATUS_FAILED -> {
                            item.put("status", STATUS_FAILED)
                            changed = true
                        }
                        android.app.DownloadManager.STATUS_PAUSED -> {
                            item.put("status", STATUS_PAUSED)
                            changed = true
                        }
                        android.app.DownloadManager.STATUS_PENDING,
                        android.app.DownloadManager.STATUS_RUNNING -> {
                            item.put("status", STATUS_DOWNLOADING)
                            changed = true
                        }
                    }
                }
            } catch (_: Exception) {
                // 单条记录查询失败不影响整个历史列表。
            }
        }

        if (changed) writeArray(appContext, list)
    }

    fun getAll(context: Context): List<JSONObject> {
        val list = readArray(context.applicationContext)
        val result = ArrayList<JSONObject>(list.length())
        for (i in 0 until list.length()) {
            list.optJSONObject(i)?.let(result::add)
        }
        return result.reversed()
    }

    fun clear(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_RECORDS)
            .apply()
    }

    fun formatTime(timeMs: Long): String =
        SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(timeMs))

    fun typeLabel(context: Context, type: String): String = when (type.lowercase(Locale.getDefault())) {
        "image" -> context.getString(R.string.type_image)
        "video" -> context.getString(R.string.type_video)
        "audio" -> context.getString(R.string.type_audio)
        "text" -> context.getString(R.string.type_text)
        "document" -> context.getString(R.string.type_document)
        "apk" -> context.getString(R.string.type_apk)
        "archive" -> context.getString(R.string.type_archive)
        else -> context.getString(R.string.type_file)
    }

    fun statusLabel(context: Context, raw: String): String = when (raw) {
        STATUS_QUEUED -> context.getString(R.string.status_queued)
        STATUS_SUCCESS -> context.getString(R.string.status_success)
        STATUS_FAILED -> context.getString(R.string.status_failed)
        STATUS_PAUSED -> context.getString(R.string.status_paused)
        STATUS_DOWNLOADING -> context.getString(R.string.status_downloading)
        else -> raw
    }

    fun formatFileSize(bytes: Long): String = when {
        bytes >= 1073741824 -> String.format("%.2f GB", bytes / 1073741824.0)
        bytes >= 1048576 -> String.format("%.2f MB", bytes / 1048576.0)
        bytes >= 1024 -> String.format("%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun typeOf(fileName: String): String {
        val mime = OpenFileCompat.guessMime(fileName) ?: return "file"
        return when {
            mime.startsWith("video/") -> "video"
            mime.startsWith("audio/") -> "audio"
            mime.startsWith("image/") -> "image"
            mime == "application/vnd.android.package-archive" -> "apk"
            mime in listOf("application/zip", "application/x-rar-compressed", "application/x-7z-compressed") -> "archive"
            mime.startsWith("text/") || mime == "application/pdf" || mime.startsWith("application/vnd.ms") -> "document"
            else -> "file"
        }
    }

    private fun readArray(context: Context): JSONArray {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_RECORDS, null)
        if (raw.isNullOrBlank()) return JSONArray()
        return try {
            JSONArray(raw)
        } catch (_: Exception) {
            JSONArray()
        }
    }

    private fun writeArray(context: Context, array: JSONArray) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_RECORDS, array.toString())
            .apply()
    }
}
