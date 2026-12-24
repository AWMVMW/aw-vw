package org.aw.agent

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 面板下发并写入本机剪贴板的历史（clipboard_set）。
 *
 * 仅保存在应用私有 SharedPreferences，不写入操作审计日志、不上报；
 * 最多保留最近 [MAX_RECORDS] 条，相同内容只保留最新一次。
 */
object ClipboardHistoryStore {
    private const val PREFS_NAME = "clipboard_history"
    private const val KEY_RECORDS = "records_json"
    private const val MAX_RECORDS = 50

    fun add(context: Context, text: String) {
        val content = text.trim()
        if (content.isEmpty()) return

        val appContext = context.applicationContext
        val list = readArray(appContext)

        val deduped = JSONArray()
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            if (item.optString("text") != content) deduped.put(item)
        }

        deduped.put(
            JSONObject().apply {
                put("time", System.currentTimeMillis())
                put("text", content)
            }
        )

        while (deduped.length() > MAX_RECORDS) {
            val trimmed = JSONArray()
            for (i in 1 until deduped.length()) trimmed.put(deduped.getJSONObject(i))
            writeArray(appContext, trimmed)
            return
        }
        writeArray(appContext, deduped)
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
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(timeMs))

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
