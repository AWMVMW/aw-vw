package org.aw.console.server

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Base64
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.KeySpec
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 面板账号 / 会话 / 设备令牌鉴权。
 * 语义对齐 Python 后端 auth.py：密码 PBKDF2 哈希，令牌与会话只存 SHA-256。
 */
class AuthStore(context: Context) {

    private val dbHelper = DbHelper(context.applicationContext)
    private val secureRandom = SecureRandom()

    private val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    fun nowIso(): String = isoFmt.format(Date())

    /** 确保出厂初始账号存在（幂等）。 */
    fun initDefaultAccount() = synchronized(this) {
        val db = dbHelper.writableDatabase
        val row = db.rawQuery(
            "SELECT username FROM panel_accounts WHERE username = ?",
            arrayOf(ServerConfig.PANEL_ADMIN_USER)
        ).use { it.moveToFirst() }
        if (!row) {
            val salt = randomHex(16)
            val values = ContentValues().apply {
                put("username", ServerConfig.PANEL_ADMIN_USER)
                put("pwd_hash", pbkdf2(ServerConfig.PANEL_ADMIN_PASSWORD, salt))
                put("salt", salt)
                put("created_at", nowIso())
                put("updated_at", nowIso())
            }
            db.insert("panel_accounts", null, values)
        }
    }

    /** 登录：成功返回 (token, expires_at)，失败返回 (null, 原因)。 */
    fun login(username: String, password: String): Pair<String?, String?> = synchronized(this) {
        val db = dbHelper.readableDatabase
        val cur = db.rawQuery(
            "SELECT pwd_hash, salt FROM panel_accounts WHERE username = ?",
            arrayOf(username.trim())
        )
        if (!cur.moveToFirst()) {
            cur.close()
            return null to "用户名或密码不正确"
        }
        val pwdHash = cur.getString(0)
        val salt = cur.getString(1)
        cur.close()
        if (!constantEquals(pbkdf2(password, salt), pwdHash)) {
            return null to "用户名或密码不正确"
        }
        val token = randomToken()
        val expires = Date(Date().time + ServerConfig.SESSION_HOURS * 3_600_000L)
        val expiresIso = isoFmt.format(expires)
        val values = ContentValues().apply {
            put("token_hash", sha256Hex(token))
            put("username", username.trim())
            put("created_at", nowIso())
            put("expires_at", expiresIso)
        }
        dbHelper.writableDatabase.insert("panel_sessions", null, values)
        return token to expiresIso
    }

    /** 校验会话 token，返回用户名；无效或过期返回 null。 */
    fun verifySession(token: String?): String? {
        if (token.isNullOrBlank()) return null
        val db = dbHelper.readableDatabase
        val cur = db.rawQuery(
            "SELECT username, expires_at FROM panel_sessions WHERE token_hash = ?",
            arrayOf(sha256Hex(token))
        )
        if (!cur.moveToFirst()) {
            cur.close()
            return null
        }
        val username = cur.getString(0)
        val expiresAt = cur.getString(1)
        cur.close()
        if (expiresAt < nowIso()) return null
        return username
    }

    fun logout(token: String?) {
        if (token.isNullOrBlank()) return
        synchronized(this) {
            dbHelper.writableDatabase.delete(
                "panel_sessions", "token_hash = ?", arrayOf(sha256Hex(token))
            )
        }
    }

    /** 设备注册：签发独立 Token，旧 Token 立即失效。 */
    fun issueDeviceToken(deviceId: String): String = synchronized(this) {
        val token = randomToken()
        val db = dbHelper.writableDatabase
        val values = ContentValues().apply {
            put("device_id", deviceId)
            put("token_hash", sha256Hex(token))
            put("created_at", nowIso())
            put("last_seen", nowIso())
            put("legacy", 0)
        }
        db.insertWithOnConflict(
            "device_tokens", null, values, SQLiteDatabase.CONFLICT_REPLACE
        )
        token
    }

    /** 校验设备连接：返回 "token" / "legacy" / null。 */
    fun verifyDevice(deviceId: String, token: String?, legacyKey: String?): String? {
        if (!token.isNullOrBlank()) {
            val db = dbHelper.readableDatabase
            val cur = db.rawQuery(
                "SELECT token_hash FROM device_tokens WHERE device_id = ?",
                arrayOf(deviceId)
            )
            if (cur.moveToFirst()) {
                val stored = cur.getString(0)
                cur.close()
                if (constantEquals(stored, sha256Hex(token))) {
                    synchronized(this) {
                        dbHelper.writableDatabase.update(
                            "device_tokens",
                            ContentValues().apply { put("last_seen", nowIso()); put("legacy", 0) },
                            "device_id = ?", arrayOf(deviceId)
                        )
                    }
                    return "token"
                }
            } else {
                cur.close()
            }
        }
        if (!legacyKey.isNullOrBlank() && constantEquals(legacyKey, ServerConfig.CONNECT_KEY)) {
            synchronized(this) {
                val db = dbHelper.writableDatabase
                val values = ContentValues().apply {
                    put("device_id", deviceId)
                    put("token_hash", sha256Hex("legacy"))
                    put("created_at", nowIso())
                    put("last_seen", nowIso())
                    put("legacy", 1)
                }
                db.insertWithOnConflict(
                    "device_tokens", null, values, SQLiteDatabase.CONFLICT_REPLACE
                )
            }
            return "legacy"
        }
        return null
    }

    /** 设备 legacy 标记表，供面板 init 报文使用。 */
    fun legacyFlags(): JSONObject {
        val out = JSONObject()
        val cur = dbHelper.readableDatabase.rawQuery(
            "SELECT device_id, legacy FROM device_tokens", null
        )
        while (cur.moveToNext()) {
            out.put(cur.getString(0), cur.getInt(1) != 0)
        }
        cur.close()
        return out
    }

    fun getProfile(username: String): JSONObject? {
        val cur = dbHelper.readableDatabase.rawQuery(
            "SELECT username, display_name, avatar, email, created_at, updated_at " +
                "FROM panel_accounts WHERE username = ?",
            arrayOf(username)
        )
        if (!cur.moveToFirst()) {
            cur.close()
            return null
        }
        val display = cur.getString(1)?.ifBlank { username } ?: username
        val avatar = cur.getString(2)?.ifBlank { "🦊" } ?: "🦊"
        val email = cur.getString(3) ?: ""
        val result = JSONObject().apply {
            put("username", username)
            put("display_name", display)
            put("avatar", avatar)
            put("email", email)
            put("created_at", cur.getString(4))
            put("updated_at", cur.getString(5))
        }
        cur.close()
        return result
    }

    /** 下发给设备的操作者标识。 */
    fun operatorBadge(username: String): JSONObject {
        val profile = getProfile(username)
        return JSONObject().apply {
            put("username", username)
            put("display_name", profile?.optString("display_name", username) ?: username)
            put("avatar", profile?.optString("avatar", "🦊") ?: "🦊")
        }
    }

    /** 校验旧密码是否正确（改密 / 改名前用）。 */
    fun verifyPassword(username: String, password: String): Boolean {
        val cur = dbHelper.readableDatabase.rawQuery(
            "SELECT pwd_hash, salt FROM panel_accounts WHERE username = ?", arrayOf(username)
        )
        if (!cur.moveToFirst()) { cur.close(); return false }
        val pwdHash = cur.getString(0); val salt = cur.getString(1); cur.close()
        return constantEquals(pbkdf2(password, salt), pwdHash)
    }

    /** 重置账号密码：换盐重算哈希，并清除该账号全部会话。 */
    fun setPassword(username: String, newPassword: String) {
        val salt = randomHex(16)
        synchronized(this) {
            dbHelper.writableDatabase.update(
                "panel_accounts",
                ContentValues().apply {
                    put("pwd_hash", pbkdf2(newPassword, salt))
                    put("salt", salt)
                    put("updated_at", nowIso())
                },
                "username = ?", arrayOf(username)
            )
            dbHelper.writableDatabase.delete(
                "panel_sessions", "username = ?", arrayOf(username)
            )
        }
    }

    /**
     * 更新资料。display_name / avatar / email 传 null 表示不更新；
     * 校验不通过抛 IllegalArgumentException（携带中文原因）。
     */
    fun updateProfile(
        username: String,
        displayName: String?,
        avatar: String?,
        email: String?,
    ): JSONObject {
        val values = ContentValues()
        if (displayName != null) {
            val name = displayName.trim().take(24)
            values.put("display_name", name.ifBlank { username })
        }
        if (avatar != null) {
            val av = avatar.trim()
            if (av.length > ServerConfig.MAX_AVATAR_LEN) {
                throw IllegalArgumentException("头像文件过大，请换小一点的图片（200KB 以内）")
            }
            values.put("avatar", av)
        }
        if (email != null) {
            val mail = email.trim().take(120)
            if (mail.isNotBlank() && (!mail.contains("@") || !mail.substringAfter("@").contains("."))) {
                throw IllegalArgumentException("邮箱格式不正确")
            }
            values.put("email", mail)
        }
        if (values.size() > 0) {
            values.put("updated_at", nowIso())
            synchronized(this) {
                dbHelper.writableDatabase.update(
                    "panel_accounts", values, "username = ?", arrayOf(username)
                )
            }
        }
        return getProfile(username) ?: JSONObject().put("username", username)
    }

    /** 改登录名：校验密码与占用，成功后把现有会话迁到新名字。 */
    fun changeUsername(oldUsername: String, newUsername: String, password: String): Pair<Boolean, String> {
        val newName = newUsername.trim()
        if (newName.isBlank()) return false to "新账号名不能为空"
        if (newName.length > 32) return false to "账号名不能超过 32 位"
        if (!newName.replace("_", "").replace("-", "").replace(".", "").matches(Regex("[A-Za-z0-9]+"))) {
            return false to "账号名只能包含字母、数字、下划线、短横线和点"
        }
        if (newName == oldUsername) return false to "新账号名与当前相同"

        val db = dbHelper.readableDatabase
        val cur = db.rawQuery("SELECT * FROM panel_accounts WHERE username = ?", arrayOf(oldUsername))
        if (!cur.moveToFirst()) { cur.close(); return false to "账号不存在" }
        if (!constantEquals(pbkdf2(password, cur.getString(2)), cur.getString(1))) {
            cur.close(); return false to "密码不正确"
        }
        val dup = db.rawQuery("SELECT 1 FROM panel_accounts WHERE username = ?", arrayOf(newName))
        val occupied = dup.moveToFirst(); dup.close()
        if (occupied) { cur.close(); return false to "这个账号名已被占用" }

        val pwdHash = cur.getString(1)
        val salt = cur.getString(2)
        val createdAt = cur.getString(3)
        val displayName = if (cur.columnNames.contains("display_name")) cur.getString(
            cur.getColumnIndexOrThrow("display_name")
        ) else null
        val avatar = if (cur.columnNames.contains("avatar")) cur.getString(
            cur.getColumnIndexOrThrow("avatar")
        ) else null
        val email = if (cur.columnNames.contains("email")) cur.getString(
            cur.getColumnIndexOrThrow("email")
        ) else null
        cur.close()

        synchronized(this) {
            val nv = ContentValues().apply {
                put("username", newName)
                put("pwd_hash", pwdHash)
                put("salt", salt)
                put("created_at", createdAt)
                put("updated_at", nowIso())
                put("display_name", displayName)
                put("avatar", avatar)
                put("email", email)
            }
            dbHelper.writableDatabase.insertWithOnConflict(
                "panel_accounts", null, nv, SQLiteDatabase.CONFLICT_REPLACE
            )
            dbHelper.writableDatabase.delete("panel_accounts", "username = ?", arrayOf(oldUsername))
            dbHelper.writableDatabase.execSQL(
                "UPDATE panel_sessions SET username = ? WHERE username = ?",
                arrayOf(newName, oldUsername)
            )
        }
        return true to newName
    }

    // ==================== 哈希工具 ====================

    private fun sha256Hex(input: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(input.toByteArray(Charsets.UTF_8)).joinToString("") {
            String.format("%02x", it)
        }
    }

    private fun pbkdf2(password: String, saltHex: String): String {
        val salt = hexToBytes(saltHex)
        val spec: KeySpec = PBEKeySpec(
            password.toCharArray(), salt, ServerConfig.PBKDF2_ROUNDS, 256
        )
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val encoded = factory.generateSecret(spec).encoded
        return encoded.joinToString("") { String.format("%02x", it) }
    }

    private fun randomHex(bytes: Int): String {
        val buf = ByteArray(bytes)
        secureRandom.nextBytes(buf)
        return buf.joinToString("") { String.format("%02x", it) }
    }

    /** 对齐 secrets.token_urlsafe(32)：32 字节随机，URL-safe Base64 去填充。 */
    private fun randomToken(): String {
        val buf = ByteArray(32)
        secureRandom.nextBytes(buf)
        return Base64.encodeToString(buf, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
            .trimEnd('=')
    }

    private fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            out[i] = hex.substring(2 * i, 2 * i + 2).toInt(16).toByte()
        }
        return out
    }

    /** 恒定时间比较，避免计时侧信道。 */
    private fun constantEquals(a: String, b: String): Boolean {
        val ha = MessageDigest.getInstance("SHA-256").digest(a.toByteArray())
        val hb = MessageDigest.getInstance("SHA-256").digest(b.toByteArray())
        return MessageDigest.isEqual(ha, hb)
    }
}
