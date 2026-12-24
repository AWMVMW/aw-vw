package org.aw.console.server

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 内嵌持久化层：命令记录、审计事件、设备档案。
 * 语义对齐 Python 后端 storage.py；JSON 字段入库为字符串，读出时解析为对象。
 */
class Storage(context: Context) {

    private val dbHelper = DbHelper(context.applicationContext)
    private val lock = Any()

    private val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    fun nowIso(): String = isoFmt.format(Date())

    // ==================== 审计事件 ====================

    fun addEvent(
        event: String,
        deviceId: String = "",
        commandId: String = "",
        level: String = "info",
        detail: Any? = null,
    ) {
        try {
            val detailJson = if (detail is JSONObject) detail.toString() else JSONObject().apply {
                if (detail != null) put("value", detail.toString())
            }.toString()
            synchronized(lock) {
                val values = ContentValues().apply {
                    put("ts", nowIso())
                    put("device_id", deviceId)
                    put("command_id", commandId)
                    put("level", level)
                    put("event", event)
                    put("detail_json", detailJson)
                }
                dbHelper.writableDatabase.insert("audit_events", null, values)
            }
        } catch (_: Exception) {
            // 审计失败不应影响主流程。
        }
    }

    fun listEvents(limit: Int = 100, deviceId: String = ""): JSONArray {
        val capped = limit.coerceIn(1, 500)
        val out = JSONArray()
        synchronized(lock) {
            val cur = if (deviceId.isNotBlank()) {
                dbHelper.readableDatabase.rawQuery(
                    "SELECT * FROM audit_events WHERE device_id = ? ORDER BY id DESC LIMIT ?",
                    arrayOf(deviceId, capped.toString())
                )
            } else {
                dbHelper.readableDatabase.rawQuery(
                    "SELECT * FROM audit_events ORDER BY id DESC LIMIT ?",
                    arrayOf(capped.toString())
                )
            }
            while (cur.moveToNext()) {
                out.put(eventToJson(cur))
            }
            cur.close()
        }
        return out
    }

    private fun eventToJson(cur: android.database.Cursor): JSONObject {
        return JSONObject().apply {
            put("id", cur.getInt(cur.getColumnIndexOrThrow("id")))
            put("timestamp", cur.getString(cur.getColumnIndexOrThrow("ts")))
            put("ts", cur.getString(cur.getColumnIndexOrThrow("ts")))
            put("device_id", cur.getString(cur.getColumnIndexOrThrow("device_id")) ?: "")
            put("command_id", cur.getString(cur.getColumnIndexOrThrow("command_id")) ?: "")
            put("level", cur.getString(cur.getColumnIndexOrThrow("level")) ?: "info")
            put("type", cur.getString(cur.getColumnIndexOrThrow("event")) ?: "")
            put("event", cur.getString(cur.getColumnIndexOrThrow("event")) ?: "")
            val detail = loadsOpt(cur.getString(cur.getColumnIndexOrThrow("detail_json")))
            put("detail", detail ?: JSONObject())
            put("detail_json", cur.getString(cur.getColumnIndexOrThrow("detail_json")) ?: "")
        }
    }

    // ==================== 命令记录 ====================

    fun createCommand(
        rowId: String,
        commandId: String,
        deviceId: String,
        command: JSONObject,
        status: String = "queued",
    ) {
        val ts = nowIso()
        synchronized(lock) {
            val values = ContentValues().apply {
                put("row_id", rowId)
                put("command_id", commandId)
                put("device_id", deviceId)
                put("command_json", command.toString())
                put("status", status)
                put("attempts", 0)
                put("created_at", ts)
                put("updated_at", ts)
            }
            dbHelper.writableDatabase.insertWithOnConflict(
                "command_records", null, values, SQLiteDatabase.CONFLICT_REPLACE
            )
        }
    }

    fun updateCommandStatus(
        rowId: String,
        status: String,
        attempts: Int? = null,
        error: String? = null,
        result: Any? = null,
        delivered: Boolean = false,
        acked: Boolean = false,
        completed: Boolean = false,
    ) {
        val sets = mutableListOf<String>("status = ?", "updated_at = ?")
        val params = mutableListOf<Any?>(status, nowIso())
        if (attempts != null) {
            sets.add("attempts = ?"); params.add(attempts)
        }
        if (error != null) {
            sets.add("error = ?"); params.add(error.take(2000))
        }
        if (result != null) {
            sets.add("result_json = ?")
            params.add(if (result is JSONObject) result.toString() else JSONObject().put("value", result.toString()).toString())
        }
        if (delivered) {
            sets.add("delivered_at = COALESCE(delivered_at, ?)"); params.add(nowIso())
        }
        if (acked) {
            sets.add("acked_at = COALESCE(acked_at, ?)"); params.add(nowIso())
        }
        if (completed) {
            sets.add("completed_at = ?"); params.add(nowIso())
        }
        params.add(rowId)
        synchronized(lock) {
            dbHelper.writableDatabase.execSQL(
                "UPDATE command_records SET ${sets.joinToString(", ")} WHERE row_id = ?",
                params.toTypedArray()
            )
        }
    }

    /** 已投递但超过 seconds 仍未 ACK、重试次数未超上限的命令（对齐后端 list_stale_unacked）。 */
    fun listStaleUnacked(seconds: Int, maxAttempts: Int): JSONArray {
        val cutoff = isoMinus(seconds.toLong())
        val out = JSONArray()
        synchronized(lock) {
            val cur = dbHelper.readableDatabase.rawQuery(
                "SELECT * FROM command_records WHERE status = 'delivered' AND acked_at IS NULL " +
                    "AND attempts < ? AND updated_at < ? ORDER BY updated_at ASC LIMIT 50",
                arrayOf(maxAttempts.toString(), cutoff)
            )
            while (cur.moveToNext()) out.put(commandToJson(cur))
            cur.close()
        }
        return out
    }

    /** 已投递/已 ACK 但超过 seconds 仍无结果的命令置为 timeout（已有错误/完成时间不覆盖）。 */
    fun expireWithoutResult(seconds: Int) {
        val cutoff = isoMinus(seconds.toLong())
        val now = nowIso()
        synchronized(lock) {
            dbHelper.writableDatabase.execSQL(
                "UPDATE command_records SET status = 'timeout', " +
                    "error = COALESCE(error, ?), updated_at = ?, " +
                    "completed_at = COALESCE(completed_at, ?) " +
                    "WHERE status IN ('delivered','acked') AND updated_at < ?",
                arrayOf("设备已接收但未在超时时间内返回结果", now, now, cutoff)
            )
        }
    }

    private fun isoMinus(seconds: Long): String =
        isoFmt.format(Date(System.currentTimeMillis() - seconds * 1000))

    fun listCommands(limit: Int = 100, deviceId: String = ""): JSONArray {
        val capped = limit.coerceIn(1, 500)
        val out = JSONArray()
        synchronized(lock) {
            val cur = if (deviceId.isNotBlank()) {
                dbHelper.readableDatabase.rawQuery(
                    "SELECT * FROM command_records WHERE device_id = ? ORDER BY created_at DESC, row_id DESC LIMIT ?",
                    arrayOf(deviceId, capped.toString())
                )
            } else {
                dbHelper.readableDatabase.rawQuery(
                    "SELECT * FROM command_records ORDER BY created_at DESC, row_id DESC LIMIT ?",
                    arrayOf(capped.toString())
                )
            }
            while (cur.moveToNext()) {
                out.put(commandToJson(cur))
            }
            cur.close()
        }
        return out
    }

    private fun commandToJson(cur: android.database.Cursor): JSONObject {
        return JSONObject().apply {
            put("row_id", cur.getString(cur.getColumnIndexOrThrow("row_id")))
            put("command_id", cur.getString(cur.getColumnIndexOrThrow("command_id")))
            put("device_id", cur.getString(cur.getColumnIndexOrThrow("device_id")))
            put("command", loadsOpt(cur.getString(cur.getColumnIndexOrThrow("command_json"))))
            put("command_json", cur.getString(cur.getColumnIndexOrThrow("command_json")))
            put("status", cur.getString(cur.getColumnIndexOrThrow("status")))
            put("attempts", cur.getInt(cur.getColumnIndexOrThrow("attempts")))
            put("result", loadsOpt(cur.getString(cur.getColumnIndexOrThrow("result_json"))))
            put("result_json", cur.getString(cur.getColumnIndexOrThrow("result_json")))
            put("error", cur.getString(cur.getColumnIndexOrThrow("error")))
            put("created_at", cur.getString(cur.getColumnIndexOrThrow("created_at")))
            put("updated_at", cur.getString(cur.getColumnIndexOrThrow("updated_at")))
            put("delivered_at", cur.getString(cur.getColumnIndexOrThrow("delivered_at")))
            put("acked_at", cur.getString(cur.getColumnIndexOrThrow("acked_at")))
            put("completed_at", cur.getString(cur.getColumnIndexOrThrow("completed_at")))
        }
    }

    // ==================== 设备档案 ====================

    private val scalarColumns = listOf(
        "device_type", "device_name", "brand", "model",
        "android_version", "app_version", "app_code"
    )

    fun touchDevice(deviceId: String) {
        if (deviceId.isBlank()) return
        val ts = nowIso()
        synchronized(lock) {
            dbHelper.writableDatabase.insertWithOnConflict(
                "device_profiles", null, ContentValues().apply {
                    put("device_id", deviceId); put("first_seen", ts); put("last_seen", ts)
                }, SQLiteDatabase.CONFLICT_IGNORE
            )
            dbHelper.writableDatabase.update(
                "device_profiles",
                ContentValues().apply { put("last_seen", ts) },
                "device_id = ?", arrayOf(deviceId)
            )
        }
    }

    fun recordRegistration(
        deviceId: String,
        fields: JSONObject,
        raw: JSONObject,
        legacy: Boolean,
    ) {
        if (deviceId.isBlank()) return
        val ts = nowIso()
        synchronized(lock) {
            val values = ContentValues().apply {
                put("last_seen", ts)
                put("last_heartbeat", ts)
                put("registered_json", raw.toString())
                put("legacy", if (legacy) 1 else 0)
                for (col in scalarColumns) {
                    val v = fields.optString(col, "")
                    if (v.isNotBlank()) put(col, v.take(200))
                }
            }
            dbHelper.writableDatabase.insertWithOnConflict(
                "device_profiles", null, ContentValues().apply {
                    put("device_id", deviceId); put("first_seen", ts)
                }, SQLiteDatabase.CONFLICT_IGNORE
            )
            dbHelper.writableDatabase.update(
                "device_profiles", values, "device_id = ?", arrayOf(deviceId)
            )
        }
    }

    fun recordHeartbeat(deviceId: String, status: JSONObject) {
        if (deviceId.isBlank()) return
        val ts = nowIso()
        val merged = JSONObject()
        synchronized(lock) {
            dbHelper.writableDatabase.insertWithOnConflict(
                "device_profiles", null, ContentValues().apply {
                    put("device_id", deviceId); put("first_seen", ts)
                }, SQLiteDatabase.CONFLICT_IGNORE
            )
            val cur = dbHelper.readableDatabase.rawQuery(
                "SELECT status_json FROM device_profiles WHERE device_id = ?", arrayOf(deviceId)
            )
            if (cur.moveToFirst()) {
                val prev = loadsOpt(cur.getString(0))
                if (prev is JSONObject) mergeInto(merged, prev)
            }
            cur.close()
            mergeInto(merged, status)
            dbHelper.writableDatabase.update(
                "device_profiles",
                ContentValues().apply {
                    put("last_seen", ts)
                    put("last_heartbeat", ts)
                    put("status_json", merged.toString())
                },
                "device_id = ?", arrayOf(deviceId)
            )
        }
    }

    /** 服务重启后把持久化档案恢复成面板使用的扁平 device_info。 */
    fun loadDeviceInfoCache(): JSONObject {
        val cache = JSONObject()
        synchronized(lock) {
            val cur = dbHelper.readableDatabase.rawQuery(
                "SELECT * FROM device_profiles ORDER BY last_seen DESC, device_id ASC", null
            )
            while (cur.moveToNext()) {
                val deviceId = cur.getString(cur.getColumnIndexOrThrow("device_id")) ?: continue
                val info = JSONObject()
                for (col in scalarColumns) {
                    val v = cur.getString(cur.getColumnIndex(col))
                    if (!v.isNullOrBlank()) info.put(col, v)
                }
                val status = loadsOpt(cur.getString(cur.getColumnIndexOrThrow("status_json")))
                if (status is JSONObject) mergeInto(info, status)
                val lastHeartbeat = cur.getString(cur.getColumnIndexOrThrow("last_heartbeat"))
                if (!lastHeartbeat.isNullOrBlank()) info.put("last_heartbeat", lastHeartbeat)
                val firstSeen = cur.getString(cur.getColumnIndexOrThrow("first_seen"))
                if (!firstSeen.isNullOrBlank()) info.put("registered_at", firstSeen)
                if (cur.getInt(cur.getColumnIndexOrThrow("legacy")) != 0) info.put("legacy", true)
                cache.put(deviceId, info)
            }
            cur.close()
        }
        return cache
    }

    private fun mergeInto(target: JSONObject, source: JSONObject) {
        val keys = source.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            target.put(key, source.get(key))
        }
    }

    private fun loadsOpt(raw: String?): Any? {
        if (raw.isNullOrBlank()) return null
        return runCatching { org.json.JSONTokener(raw).nextValue() }.getOrNull()
    }
}
