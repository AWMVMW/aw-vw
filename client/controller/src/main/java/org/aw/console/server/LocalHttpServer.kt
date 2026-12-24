package org.aw.console.server

import android.app.ActivityManager
import android.content.Context
import android.os.Environment
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.Response.Status
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 内嵌 HTTP 服务。托管 assets 内的单文件面板，并实现对齐 Python 后端的
 * 鉴权 / 账号 / 设备 / 命令目录 / 审计 / 历史路由；文件上传下载、二维码、OTA 后续补齐。
 */
@Suppress("DEPRECATION")
class LocalHttpServer(
    private val context: Context,
    port: Int,
    private val hub: Hub,
    private val auth: AuthStore,
    private val storage: Storage,
    private val files: FileStore,
    private val ota: OtaStore,
    private val wsPort: Int,
) : NanoHTTPD(port) {

    private val httpPort: Int = port

    override fun serve(session: IHTTPSession): Response {
        val method = session.method
        val uri = session.uri.trimEnd('/').ifBlank { "/" }
        val parms = session.parms ?: emptyMap()
        val body = readBody(session)
        val bodyJson = runCatching { if (body.isBlank()) JSONObject() else JSONObject(body) }.getOrNull() ?: JSONObject()
        Log.d("AWConsole", "serve: $method $uri")

        return try {
            enrollRoute(method, uri, session)?.let { return it }
            mediaRoute(method, uri, bodyJson)?.let { return it }
            when {
                method == Method.GET && uri == "/" -> panelPage()

                method == Method.GET && uri == "/api/auth/default" -> json(Status.OK, JSONObject().apply {
                    put("username", ServerConfig.PANEL_ADMIN_USER)
                    put("password", ServerConfig.PANEL_ADMIN_PASSWORD)
                })

                method == Method.POST && uri == "/api/login" -> handleLogin(bodyJson)
                method == Method.POST && uri == "/api/logout" -> {
                    auth.logout(resolveToken(parms, bodyJson))
                    storage.addEvent("panel_logout", level="info")
                    json(Status.OK, JSONObject().put("ok", true))
                }

                method == Method.GET && uri == "/api/me" -> {
                    val username = requireSession(resolveToken(parms, bodyJson)) ?: return unauthorized()
                    json(Status.OK, JSONObject().put("username", username))
                }

                // ==================== 账号 ====================
                method == Method.GET && uri == "/api/account/export" -> exportAccount(parms["kind"] ?: "zip", parms["token"])

                method == Method.GET && uri == "/api/account" -> {
                    val username = requireSession(resolveToken(parms, bodyJson)) ?: return unauthorized()
                    val profile = auth.getProfile(username) ?: JSONObject().put("username", username)
                    profile.put("preset_avatars", JSONArray(ServerConfig.PRESET_AVATARS))
                    profile.put("default_username", ServerConfig.PANEL_ADMIN_USER)
                    profile.put("default_password", ServerConfig.PANEL_ADMIN_PASSWORD)
                    json(Status.OK, profile)
                }

                method == Method.POST && uri == "/api/account/profile" -> {
                    val username = requireSession(resolveToken(parms, bodyJson)) ?: return unauthorized()
                    try {
                        val profile = auth.updateProfile(
                            username,
                            bodyJson.optString("display_name", ""),
                            bodyJson.optString("avatar", ""),
                            bodyJson.optString("email", ""),
                        )
                        profile.put("preset_avatars", JSONArray(ServerConfig.PRESET_AVATARS))
                        storage.addEvent("account_profile_updated", detail=JSONObject().put("username", username))
                        json(Status.OK, profile)
                    } catch (e: IllegalArgumentException) {
                        json(Status.BAD_REQUEST, JSONObject().put("detail", e.message))
                    }
                }

                method == Method.POST && uri == "/api/account/username" -> {
                    val username = requireSession(resolveToken(parms, bodyJson)) ?: return unauthorized()
                    val (ok, result) = auth.changeUsername(
                        username, bodyJson.optString("new_username", ""), bodyJson.optString("password", "")
                    )
                    if (!ok) return json(Status.BAD_REQUEST, JSONObject().put("detail", result))
                    storage.addEvent("account_renamed", detail=JSONObject().put("from", username).put("to", result), level="warning")
                    json(Status.OK, JSONObject().apply {
                        put("ok", true); put("username", result); put("message", "账号已修改，会话保持在线")
                    })
                }

                method == Method.POST && uri == "/api/password" -> {
                    val username = requireSession(resolveToken(parms, bodyJson)) ?: return unauthorized()
                    if (!auth.verifyPassword(username, bodyJson.optString("old_password", ""))) {
                        return json(Status.BAD_REQUEST, JSONObject().put("detail", "原密码不正确"))
                    }
                    val newPassword = bodyJson.optString("new_password", "")
                    if (newPassword.length < 8) {
                        return json(Status.BAD_REQUEST, JSONObject().put("detail", "新密码至少 8 位"))
                    }
                    auth.setPassword(username, newPassword)
                    storage.addEvent("panel_password_changed", detail=JSONObject().put("username", username), level="warning")
                    json(Status.OK, JSONObject().apply {
                        put("ok", true); put("message", "密码已修改，请用新密码重新登录")
                    })
                }

                // ==================== 设备 ====================
                method == Method.GET && uri == "/api/devices" -> {
                    requireSession(resolveToken(parms, bodyJson)) ?: return unauthorized()
                    devicesList()
                }

                method == Method.GET && uri.startsWith("/api/devices/") -> {
                    requireSession(resolveToken(parms, bodyJson)) ?: return unauthorized()
                    val deviceId = URLDecoder.decode(uri.removePrefix("/api/devices/"), "UTF-8")
                    val info = hub.deviceInfo[deviceId] ?: JSONObject()
                    json(Status.OK, JSONObject().apply {
                        put("device_id", deviceId)
                        put("online", hub.devices.containsKey(deviceId))
                        put("info", info)
                    })
                }

                method == Method.GET && uri == "/api/commands" ->
                    json(Status.OK, JSONObject().put("commands", CommandCatalog.commands))

                method == Method.POST && uri == "/api/device/register" -> registerDevice(bodyJson)

                method == Method.GET && uri == "/api/security/overview" -> {
                    requireSession(resolveToken(parms, bodyJson)) ?: return unauthorized()
                    val legacy = auth.legacyFlags()
                    val legacyIds = JSONArray()
                    val keys = legacy.keys()
                    while (keys.hasNext()) {
                        val id = keys.next()
                        if (legacy.optBoolean(id)) legacyIds.put(id)
                    }
                    json(Status.OK, JSONObject().apply {
                        put("legacy_devices", legacyIds)
                        put("legacy_key_enabled", true)
                        put("session_hours", ServerConfig.SESSION_HOURS)
                    })
                }

                method == Method.GET && uri == "/api/status" -> {
                    requireSession(resolveToken(parms, bodyJson)) ?: return unauthorized()
                    statusReport()
                }

                // 设备端检查更新：按清单比对版本，无清单时返回已是最新
                method == Method.GET && uri == "/api/ota/latest" -> {
                    val clientCode = parms["version_code"]?.toIntOrNull() ?: 0
                    val product = parms["product"] ?: "agent"
                    val platform = parms["platform"] ?: "android"
                    val resp = ota.latest(product, clientCode, platform)
                    storage.addEvent(
                        "ota_check",
                        deviceId = parms["device_id"] ?: "",
                        detail = JSONObject().apply {
                            put("client_version_code", clientCode)
                            put("latest_version_code", resp.optInt("version_code", 0))
                            put("available", resp.optBoolean("available", false))
                        }
                    )
                    json(Status.OK, resp)
                }

                method == Method.GET && uri.startsWith("/api/ota/download/") -> {
                    val filename = URLDecoder.decode(uri.removePrefix("/api/ota/download/"), "UTF-8")
                    val apk = ota.resolveApk(filename) ?: return json(
                        Status.NOT_FOUND, JSONObject().put("detail", "安装包不存在")
                    )
                    val resp = newFixedLengthResponse(
                        Status.OK, "application/vnd.android.package-archive",
                        apk.inputStream(), apk.length()
                    )
                    resp.addHeader(
                        "Content-Disposition",
                        "attachment; filename=\"${apk.name}\""
                    )
                    resp
                }

                // 发布 OTA 安装包：base64 JSON（与媒体上传一致），清单落私有目录
                method == Method.POST && uri == "/api/ota/upload" -> handleOtaUpload(bodyJson)

                // ==================== 审计 / 历史 ====================
                method == Method.GET && uri == "/api/audit" -> {
                    requireSession(resolveToken(parms, bodyJson)) ?: return unauthorized()
                    val limit = parms["limit"]?.toIntOrNull() ?: 120
                    json(Status.OK, JSONObject().apply {
                        put("events", storage.listEvents(limit))
                        put("commands", storage.listCommands(limit))
                    })
                }

                method == Method.GET && uri == "/api/history/devices" -> {
                    requireSession(resolveToken(parms, bodyJson)) ?: return unauthorized()
                    val events = storage.listEvents(500)
                    json(Status.OK, JSONObject().put("devices", aggregateHistory(events)))
                }

                method == Method.GET && uri == "/api/history/device" -> {
                    requireSession(resolveToken(parms, bodyJson)) ?: return unauthorized()
                    val deviceId = parms["device_id"] ?: ""
                    if (deviceId.isBlank()) return json(Status.BAD_REQUEST, JSONObject().put("detail", "缺少设备标识"))
                    val allEvents = storage.listEvents(500, deviceId)
                    val events = storage.listEvents(80, deviceId)
                    val commands = storage.listCommands(80, deviceId)
                    val summary = aggregateHistory(allEvents)
                    val device = if (summary.length() > 0) summary.getJSONObject(0)
                    else JSONObject().put("device_id", deviceId)
                    json(Status.OK, JSONObject().apply {
                        put("device", device); put("events", events); put("commands", commands)
                    })
                }

                else -> notFound()
            }
        } catch (e: Exception) {
            Log.e("AWConsole", "serve error $uri", e)
            json(Status.INTERNAL_ERROR, JSONObject().put("detail", e.message ?: "server error"))
        }
    }

    private fun panelPage(): Response {
        var html = context.assets.open("index.html").bufferedReader().use { it.readText() }
        // 内嵌场景 HTTP 与 WS 端口分离，注入 WS 端口供面板 JS 拼接 WebSocket 地址。
        val inject = "<script>window.__AW_WS_PORT__=$wsPort;</script>"
        html = html.replace("</head>", "$inject</head>")
        Log.d("AWConsole", "panelPage chars=${html.length}")
        val resp = newFixedLengthResponse(Status.OK, "text/html; charset=utf-8", html)
        resp.addHeader("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0")
        resp.addHeader("Pragma", "no-cache")
        return resp
    }

    private fun handleLogin(bodyJson: JSONObject): Response {
        val username = bodyJson.optString("username", "")
        val password = bodyJson.optString("password", "")
        val (token, expiresAt) = auth.login(username, password)
        if (token == null) {
            storage.addEvent("panel_login", detail=JSONObject().put("username", username), level="warning")
            return json(Status.UNAUTHORIZED, JSONObject().put("detail", expiresAt))
        }
        storage.addEvent("panel_login", detail=JSONObject().put("username", username), level="success")
        return json(Status.OK, JSONObject().apply {
            put("token", token)
            put("username", username.trim())
            put("expires_at", expiresAt)
        })
    }

    // ==================== 接入二维码 ====================

    private fun enrollRoute(method: Method, uri: String, session: IHTTPSession): Response? {
        if (method != Method.GET) return null
        val host = session.parms["host"]
        return when (uri) {
            "/api/enroll/info" -> {
                val rawToken = resolveToken(session.parms, JSONObject())
                requireSession(rawToken) ?: return unauthorized()
                val base = Enroll.httpBase(host, httpPort)
                val info = JSONObject().apply {
                    put("server_http", base)
                    put("payload", Enroll.enrollPayload(base, wsPort))
                    put("console_payload", Enroll.consolePayload(base))
                    put("qr_url", "/api/enroll/qr.png?token=${enc(rawToken ?: "")}&host=${enc(host ?: "")}")
                }
                json(Status.OK, info)
            }
            "/api/enroll/qr.png" -> qrPng(session, enroll = true)
            "/api/console/qr.png" -> qrPng(session, enroll = false)
            else -> null
        }
    }

    private fun qrPng(session: IHTTPSession, enroll: Boolean): Response {
        requireSession(resolveToken(session.parms, JSONObject())) ?: return unauthorized()
        val base = Enroll.httpBase(session.parms["host"], httpPort)
        val payload = if (enroll) Enroll.enrollPayload(base, wsPort) else Enroll.consolePayload(base)
        val bytes = QrCode.png(payload) ?: return json(Status.INTERNAL_ERROR, JSONObject().put("detail", "二维码生成失败"))
        return newFixedLengthResponse(Status.OK, "image/png", bytes.inputStream(), bytes.size.toLong())
    }

    private fun enc(s: String): String =
        java.net.URLEncoder.encode(s, Charsets.UTF_8.name())

    // ==================== 媒体文件路由 ====================

    private fun mediaRoute(method: Method, uri: String, body: JSONObject): Response? {
        val m = Regex("""/api/(images|audio|files)(?:/([^/]+))?""").matchEntire(uri) ?: return null
        val kind = m.groupValues[1]
        val rest = m.groupValues[2]
        return when {
            method == Method.GET && rest == "list" -> listMedia(kind)
            method == Method.POST && rest == "upload" -> uploadMedia(kind, body)
            method == Method.GET && rest.isNotEmpty() -> serveMedia(kind, rest)
            method == Method.DELETE && rest.isNotEmpty() -> deleteMedia(kind, rest)
            else -> null
        }
    }

    private fun listMedia(kind: String): Response =
        json(Status.OK, JSONObject().put("files", files.list(kind)))

    private fun serveMedia(kind: String, filename: String): Response {
        val file = files.resolve(kind, URLDecoder.decode(filename, "UTF-8"))
            ?: return json(Status.NOT_FOUND, JSONObject().put("detail", "文件不存在"))
        val mime = files.mimeOf(file.name)
        return newFixedLengthResponse(Status.OK, mime, file.inputStream(), file.length())
    }

    private fun deleteMedia(kind: String, filename: String): Response {
        val decoded = URLDecoder.decode(filename, "UTF-8")
        val ext = "." + decoded.substringAfterLast('.', "").lowercase()
        if (!files.allowedExt(kind, ext)) {
            return json(Status.BAD_REQUEST, JSONObject().put("detail", "只能删除对应类型的文件"))
        }
        val ok = files.delete(kind, decoded)
        if (!ok) return json(Status.NOT_FOUND, JSONObject().put("detail", "文件不存在"))
        return json(Status.OK, JSONObject().put("success", true).put("filename", decoded))
    }

    private fun uploadMedia(kind: String, body: JSONObject): Response {
        val filename = body.optString("filename", "")
        val raw = body.optString("content", "")
        if (filename.isBlank() || raw.isBlank()) {
            return json(Status.BAD_REQUEST, JSONObject().put("detail", "未收到上传文件"))
        }
        val data = decodeBase64(raw)
        if (data.isEmpty()) {
            return json(Status.BAD_REQUEST, JSONObject().put("detail", "文件为空"))
        }
        val ext = "." + filename.substringAfterLast('.', "").lowercase()
        if (!files.allowedExt(kind, ext)) {
            val hint = when (kind) {
                "images" -> "仅支持 JPG/PNG/GIF/WebP/BMP 图片"
                "audio" -> "不支持的音频格式，支持 MP3/WAV/OGG/AAC/FLAC/M4A"
                else -> "暂不支持该文件类型"
            }
            return json(Status.BAD_REQUEST, JSONObject().put("detail", hint))
        }
        val result = files.save(kind, filename, data)
        if (result.optBoolean("duplicate", false)) {
            val detail = JSONObject().apply {
                put("message", "检测到内容完全相同的文件，已阻止重复上传")
                put("filename", result.optString("filename"))
                put("url", result.optString("url"))
                put("sha256", result.optString("sha256"))
                put("duplicate", true)
            }
            return json(Status.CONFLICT, JSONObject().put("detail", detail))
        }
        return json(Status.OK, result)
    }

    /** 解码 dataURL 或纯 base64 文本；失败返回空数组。 */
    private fun decodeBase64(raw: String): ByteArray {
        val payload = if (raw.startsWith("data:", ignoreCase = true)) {
            raw.substringAfter(',', raw)
        } else raw
        return runCatching {
            android.util.Base64.decode(payload, android.util.Base64.DEFAULT)
        }.getOrDefault(ByteArray(0))
    }

    private fun handleOtaUpload(body: JSONObject): Response {
        requireSession(resolveToken(emptyMap(), body)) ?: return unauthorized()
        val filename = body.optString("filename", "")
        if (!filename.lowercase(Locale.US).endsWith(".apk")) {
            return json(Status.BAD_REQUEST, JSONObject().put("detail", "OTA 仅支持 APK 文件"))
        }
        val data = decodeBase64(body.optString("content", ""))
        if (data.size < 1024) {
            return json(Status.BAD_REQUEST, JSONObject().put("detail", "APK 文件过小，疑似上传失败"))
        }
        val versionName = body.optString("version_name", "")
        val versionCode = body.optInt("version_code", 0)
        if (versionCode <= 0 || versionName.isBlank()) {
            return json(Status.BAD_REQUEST, JSONObject().put("detail", "请填写版本名和 versionCode"))
        }
        val manifest = ota.publish(
            body.optString("product", "agent"),
            versionName, versionCode,
            body.optString("release_notes", ""), data,
        )
        storage.addEvent(
            "ota_published", level = "success",
            detail = JSONObject().apply {
                put("version_name", manifest.optString("version_name"))
                put("version_code", manifest.optInt("version_code"))
                put("size", manifest.optInt("size"))
            },
        )
        val out = JSONObject().put("success", true)
        manifest.keys().forEach { out.put(it, manifest[it]) }
        return json(Status.OK, out)
    }

    private fun registerDevice(body: JSONObject): Response {
        val deviceId = body.optString("device_id", "")
        val key = body.optString("key", "")
        if (deviceId.isBlank()) {
            return json(Status.BAD_REQUEST, JSONObject().put("detail", "缺少 device_id"))
        }
        if (key != ServerConfig.CONNECT_KEY) {
            return json(Status.UNAUTHORIZED, JSONObject().put("detail", "注册密钥错误"))
        }
        val token = auth.issueDeviceToken(deviceId)
        storage.addEvent("device_token_issued", deviceId = deviceId, level = "success")
        return json(Status.OK, JSONObject().apply {
            put("device_id", deviceId)
            put("token", token)
        })
    }

    // ==================== 账号导出（CSV / ZIP） ====================

    private fun exportAccount(kind: String, token: String?): Response {
        val username = requireSession(token) ?: return unauthorized()
        val profile = auth.getProfile(username) ?: JSONObject().put("username", username)
        val events = storage.listEvents(500)
        val commands = storage.listCommands(500)
        val online = hub.onlineDeviceIds().joinToString(", ").ifBlank { "无" }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())

        val avatarRaw = profile.optString("avatar", "")
        val avatarCell = if (avatarRaw.startsWith("data:image")) "自定义图片" else avatarRaw
        val profileRows = listOf(
            listOf("账号", profile.optString("username", username)),
            listOf("显示名", profile.optString("display_name", "")),
            listOf("备注邮箱", profile.optString("email", "")),
            listOf("头像", avatarCell),
            listOf("创建时间", profile.optString("created_at", "")),
            listOf("更新时间", profile.optString("updated_at", "")),
            listOf("在线设备", online),
            listOf("导出时间", now),
        )

        if (kind == "csv") {
            val csv = buildCsv(listOf(listOf("项目", "内容")) + profileRows)
            val bytes = BOM + csv.toByteArray(Charsets.UTF_8)
            storage.addEvent("account_exported", detail = JSONObject().put("username", username).put("kind", "csv"), level = "info")
            return download("text/csv; charset=utf-8", bytes, "账号资料-$stamp.csv")
        }

        val summaryRows = mutableListOf<List<String>>(listOf("时间", "类型", "设备", "级别", "详情"))
        for (i in 0 until events.length()) {
            val e = events.getJSONObject(i)
            summaryRows.add(listOf(
                e.optString("timestamp", ""),
                e.optString("type", e.optString("event", "")),
                e.optString("device_id", ""),
                e.optString("level", ""),
                e.opt("detail")?.toString() ?: "",
            ))
        }
        val cmdRows = mutableListOf<List<String>>(listOf("时间", "设备", "命令", "状态", "结果"))
        for (i in 0 until commands.length()) {
            val c = commands.getJSONObject(i)
            cmdRows.add(listOf(
                c.optString("created_at", ""),
                c.optString("device_id", ""),
                c.optString("command_json", ""),
                c.optString("status", ""),
                c.optString("result_json", ""),
            ))
        }
        val readme = "AW 主控端 · 本地导出包\r\n" +
            "导出时间：$now\r\n账号：${profile.optString("username", username)}\r\n\r\n" +
            "包含文件：\r\n  账号资料.csv        账号、显示名、在线设备等\r\n" +
            "  操作摘要.csv        最近的审计事件（登录、投屏、命令等）\r\n" +
            "  命令投递记录.csv    每条命令的下发与回执状态\r\n\r\n" +
            "说明：内容全部来自服务端本地数据库，不会上传到第三方，也不需要邮件服务器。\r\n"

        val zipBytes = ByteArrayOutputStream().use { bos ->
            ZipOutputStream(bos).use { zos ->
                zipEntry(zos, "账号资料.csv", bomCsv(listOf(listOf("项目", "内容")) + profileRows))
                zipEntry(zos, "操作摘要.csv", bomCsv(summaryRows))
                zipEntry(zos, "命令投递记录.csv", bomCsv(cmdRows))
                zipEntry(zos, "说明.txt", readme.toByteArray(Charsets.UTF_8))
            }
            bos.toByteArray()
        }
        storage.addEvent(
            "account_exported",
            detail = JSONObject().put("username", username).put("kind", "zip")
                .put("events", events.length()).put("commands", commands.length()),
            level = "info",
        )
        return download("application/zip", zipBytes, "AW-导出-$stamp.zip")
    }

    private fun bomCsv(rows: List<List<String>>): ByteArray =
        BOM + buildCsv(rows).toByteArray(Charsets.UTF_8)

    private val BOM: ByteArray = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())

    private fun zipEntry(zos: ZipOutputStream, name: String, bytes: ByteArray) {
        zos.putNextEntry(ZipEntry(name))
        zos.write(bytes)
        zos.closeEntry()
    }

    private fun buildCsv(rows: List<List<String>>): String {
        val sb = StringBuilder()
        for (row in rows) {
            sb.append(row.joinToString(",") { csvEscape(it) }).append("\r\n")
        }
        return sb.toString()
    }

    private fun csvEscape(value: String): String {
        if (value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
            return "\"" + value.replace("\"", "\"\"") + "\""
        }
        return value
    }

    private fun download(mime: String, bytes: ByteArray, filename: String): Response {
        val resp = newFixedLengthResponse(
            Status.OK, mime, ByteArrayInputStream(bytes), bytes.size.toLong()
        )
        val enc = URLEncoder.encode(filename, Charsets.UTF_8.name())
        resp.addHeader("Content-Disposition", "attachment; filename=export.bin; filename*=UTF-8''$enc")
        return resp
    }

    private fun statusReport(): Response {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        val memTotal = memInfo.totalMem
        val memUsed = (memTotal - memInfo.availMem).coerceAtLeast(0)
        val memPercent = if (memTotal > 0) (memUsed * 100.0 / memTotal).toInt() else 0

        val disk = Environment.getDataDirectory()
        val diskTotal = disk.totalSpace
        val diskUsed = (diskTotal - disk.usableSpace).coerceAtLeast(0)
        val diskPercent = if (diskTotal > 0) (diskUsed * 100.0 / diskTotal).toInt() else 0

        val ids = JSONArray(hub.onlineDeviceIds())
        return json(Status.OK, JSONObject().apply {
            put("server_time", auth.nowIso())
            put("online_devices", ids.length())
            put("device_list", ids)
            put("system", JSONObject().apply {
                put("memory", JSONObject().apply {
                    put("total", memTotal); put("used", memUsed); put("percent", memPercent)
                })
                put("disk", JSONObject().apply {
                    put("total", diskTotal); put("used", diskUsed); put("percent", diskPercent)
                })
            })
        })
    }

    private fun devicesList(): Response {
        val info = JSONObject()
        synchronized(hub.deviceInfo) {
            for ((id, payload) in hub.deviceInfo) info.put(id, payload)
        }
        val ids = JSONArray()
        for (id in hub.onlineDeviceIds()) ids.put(id)
        return json(Status.OK, JSONObject().apply {
            put("devices", ids)
            put("device_info", info)
        })
    }

    /** 设备历史聚合，对齐 Python 后端 ops.py _aggregate_device_history。 */
    private fun aggregateHistory(events: JSONArray): JSONArray {
        val groups = LinkedHashMap<String, JSONObject>()
        for (i in 0 until events.length()) {
            val ev = events.getJSONObject(i)
            val deviceId = ev.optString("device_id", "")
            if (deviceId.isBlank()) continue
            val detail = ev.opt("detail")
            val detailObj = if (detail is JSONObject) detail else JSONObject()
            val group = groups.getOrPut(deviceId) {
                JSONObject().apply {
                    put("device_id", deviceId)
                    put("display_name", "")
                    put("device_name", "")
                    put("model", "")
                    put("brand", "")
                    put("android_version", "")
                    put("app_version", "")
                    put("auth", "")
                    put("connection_count", 0)
                    put("event_count", 0)
                    put("last_seen", "")
                    put("last_connected", "")
                    put("last_disconnected", "")
                }
            }
            group.put("event_count", group.optInt("event_count", 0) + 1)
            val ts = ev.optString("ts", ev.optString("timestamp", ""))
            if (ts > group.optString("last_seen", "")) group.put("last_seen", ts)
            for (key in listOf("device_name", "model", "brand", "android_version", "app_version")) {
                if (group.optString(key, "").isBlank()) {
                    val v = detailObj.optString(key, "")
                    if (v.isNotBlank()) group.put(key, v)
                }
            }
            when (ev.optString("event", ev.optString("type", ""))) {
                "device_connected" -> {
                    group.put("connection_count", group.optInt("connection_count", 0) + 1)
                    if (group.optString("last_connected", "").isBlank()) group.put("last_connected", ts)
                    if (group.optString("auth", "").isBlank()) group.put("auth", detailObj.optString("auth", ""))
                }
                "device_disconnected" -> {
                    if (group.optString("last_disconnected", "").isBlank()) group.put("last_disconnected", ts)
                }
            }
        }
        val result = JSONArray()
        for (group in groups.values) {
            val name = group.optString("device_name", "")
            if (name.isBlank()) {
                val label = detailLabel(group, group.optString("device_id", ""))
                group.put("display_name", label)
            } else group.put("display_name", name)
            result.put(group)
        }
        // 按 last_seen 倒序
        val list = (0 until result.length()).map { result.getJSONObject(it) }
        val sorted = list.sortedByDescending { it.optString("last_seen", "") }
        return JSONArray(sorted)
    }

    private fun detailLabel(group: JSONObject, deviceId: String): String {
        for (key in listOf("device_name", "model", "brand")) {
            val v = group.optString(key, "")
            if (v.isNotBlank()) return v.trim()
        }
        val parts = deviceId.split("_")
        return parts.lastOrNull() ?: deviceId
    }

    private fun resolveToken(parms: Map<String, String>, body: JSONObject): String? {
        val q = parms["token"]
        if (!q.isNullOrBlank()) return URLDecoder.decode(q, "UTF-8")
        val b = body.optString("token", "")
        return b.ifBlank { null }
    }

    private fun requireSession(token: String?): String? = auth.verifySession(token)

    /** 读取 JSON 原始报文：parseBody 后原始 body 落在 postData。 */
    private fun readBody(session: IHTTPSession): String {
        val files = HashMap<String, String>()
        return try {
            session.parseBody(files)
            files["postData"] ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun unauthorized(): Response =
        json(Status.UNAUTHORIZED, JSONObject().put("detail", "未登录或登录已过期"))

    private fun notFound(): Response =
        json(Status.NOT_FOUND, JSONObject().put("detail", "接口不存在"))

    private fun json(status: Status, body: JSONObject): Response {
        val payload = body.toString()
        return newFixedLengthResponse(status, "application/json; charset=utf-8", payload)
    }
}
