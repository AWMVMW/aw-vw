package org.aw.agent

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 推送/下载历史。
 *
 * 仅保存在手机本地 SharedPreferences，最多保留最近 100 条。
 * 这里记录的是“远程面板曾经下发过什么”，不等同于系统 DownloadManager 的完整下载数据库。
 */
object PushHistory {
    private const val PREFS_NAME = "push_history"
    private const val KEY_RECORDS = "records_json"
    private const val MAX_RECORDS = 100

    const val STATUS_QUEUED = "已加入下载"
    const val STATUS_SUCCESS = "下载完成"
    const val STATUS_FAILED = "下载失败"
    const val STATUS_PLAYING = "已下发播放"
    const val STATUS_PLAYED = "播放完成"
    const val STATUS_PLAY_FAILED = "播放失败"
    const val STATUS_PREVIEW = "已请求直接显示"

    fun add(
        context: Context,
        type: String,
        fileName: String,
        location: String,
        status: String,
        url: String = "",
        downloadId: Long = -1L,
        openAfter: Boolean = false
    ) {
        val appContext = context.applicationContext
        val list = readArray(appContext)
        val now = System.currentTimeMillis()
        val item = JSONObject().apply {
            put("id", "${now}_${downloadId}_${(0..9999).random()}")
            put("time", now)
            put("type", type)
            put("name", fileName)
            put("location", location)
            put("status", status)
            put("url", url)
            put("download_id", downloadId)
            put("open_after", openAfter)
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

                    val status = cursor.getInt(statusIndex)
                    when (status) {
                        android.app.DownloadManager.STATUS_SUCCESSFUL -> {
                            item.put("status", STATUS_SUCCESS)
                            if (uriIndex >= 0) {
                                cursor.getString(uriIndex)?.takeIf { it.isNotBlank() }?.let { uri ->
                                    item.put("content_uri", uri)
                                }
                            }
                            changed = true
                        }
                        android.app.DownloadManager.STATUS_FAILED -> {
                            item.put("status", STATUS_FAILED)
                            changed = true
                        }
                        android.app.DownloadManager.STATUS_PAUSED -> {
                            item.put("status", "已暂停，等待系统下载器继续")
                            changed = true
                        }
                        android.app.DownloadManager.STATUS_PENDING,
                        android.app.DownloadManager.STATUS_RUNNING -> {
                            item.put("status", "下载中")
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

    fun shouldOpenAfterComplete(context: Context, downloadId: Long): Boolean {
        if (downloadId < 0) return false
        val list = readArray(context.applicationContext)
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            if (item.optLong("download_id", -1L) == downloadId) {
                return item.optBoolean("open_after", false)
            }
        }
        return false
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

    fun formatTime(timeMs: Long): String {
        return SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(timeMs))
    }

    fun typeLabel(type: String): String = when (type.lowercase(Locale.getDefault())) {
        "image" -> "图片"
        "video" -> "视频"
        "audio" -> "音频"
        "text" -> "文本"
        "document" -> "文档"
        "apk" -> "安装包"
        else -> "文件"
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
