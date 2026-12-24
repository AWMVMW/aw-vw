package org.aw.console.server

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import android.util.Base64

/**
 * 阻塞 IO 模式的内嵌 WebSocket 服务端（RFC6455）。
 *
 * 背景：Java-WebSocket 采用 NIO selector + decoder worker 模型，在 onMessage 回调线程里
 * 主动出站发送不可靠（onOpen 阶段可发，onMessage 阶段跨连接/回执帧均无法送达）。
 * 本实现改用阻塞 Socket：每个连接独立线程，读循环内直接回调；出站消息在连接自己的
 * 输出流上同步组帧 flush，规避 NIO 跨线程写竞态。内网小并发（数台设备 + 一个面板）足够。
 *
 * 端点对齐后端：
 *  - /ws/panel?token=            控制面板，需会话 token
 *  - /ws/device/{id}?token= 或 ?key=   被控设备
 */
class BlockingWsServer(
    private val port: Int,
    private val hub: Hub,
    private val auth: AuthStore,
    private val storage: Storage,
) {
    private val connections = CopyOnWriteArrayList<Conn>()
    private var serverSocket: ServerSocket? = null
    @Volatile private var running = false
    private var acceptThread: Thread? = null
    private var monitorThread: Thread? = null
    private val connSeq = AtomicInteger(0)

    fun start() {
        running = true
        acceptThread = Thread({
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(port))
            serverSocket = ss
            Log.d("AWConsole", "WS(Blocking) listening on $port")
            while (running) {
                val sock = try {
                    ss.accept()
                } catch (e: Exception) {
                    if (running) Log.d("AWConsole", "accept failed: ${e.message}")
                    break
                }
                sock.tcpNoDelay = true
                sock.keepAlive = true
                val conn = Conn(sock)
                connections.add(conn)
                Thread(conn, "AW-WsConn-${connSeq.incrementAndGet()}").start()
            }
        }, "AW-WsAccept").apply { isDaemon = true; start() }
        startMonitor()
    }

    fun stop() {
        running = false
        monitorThread?.interrupt()
        connections.forEach { it.close() }
        connections.clear()
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }

    // ==================== 后台监控：命令超时重试 + 心跳超时踢线 ====================

    private fun startMonitor() {
        monitorThread = Thread({
            while (running) {
                try { Thread.sleep(MONITOR_SCAN_MS) } catch (_: InterruptedException) { break }
                if (!running) break
                runCommandMonitor()
                runHeartbeatMonitor()
            }
        }, "AW-WsMonitor").apply { isDaemon = true; start() }
    }

    private fun runCommandMonitor() {
        try {
            storage.expireWithoutResult(CMD_EXPIRE_SEC)
            val stale = storage.listStaleUnacked(CMD_STALE_SEC, CMD_MAX_ATTEMPTS)
            for (i in 0 until stale.length()) {
                val row = stale.getJSONObject(i)
                val deviceId = row.optString("device_id", "")
                val target = connections.firstOrNull { it.role == ROLE_DEVICE && it.deviceId == deviceId }
                if (target == null) continue
                val cmdId = row.optString("command_id", "")
                val command = row.opt("command") as? JSONObject ?: continue
                val rowId = row.optString("row_id", "")
                val attempts = row.optInt("attempts", 0) + 1
                target.sendText(JSONObject().apply {
                    put("type", "command")
                    put("command_id", cmdId)
                    put("command", command)
                    put("timestamp", auth.nowIso())
                    put("retry", true)
                }.toString())
                storage.updateCommandStatus(rowId, "delivered", attempts = attempts, delivered = true)
                storage.addEvent(
                    "command_retry", deviceId = deviceId, commandId = cmdId, level = "warning",
                    detail = JSONObject().put("attempt", attempts).put("command", command.optString("command", ""))
                )
                broadcastToPanels(JSONObject().apply {
                    put("type", "command_retry")
                    put("command_id", cmdId)
                    put("device_id", deviceId)
                    put("attempt", attempts)
                })
            }
        } catch (e: Exception) {
            Log.d("AWConsole", "命令投递监控异常: ${e.message}")
        }
    }

    private fun broadcastToPanels(message: JSONObject) {
        val payload = message.toString()
        for (p in connections) {
            if (p.role == ROLE_PANEL) p.sendText(payload)
        }
    }

    private fun runHeartbeatMonitor() {
        val now = System.currentTimeMillis()
        for (c in connections) {
            if (c.role != ROLE_DEVICE) continue
            val id = c.deviceId ?: continue
            if (now - c.lastBeatMs <= HEARTBEAT_TIMEOUT_MS) continue
            storage.addEvent(
                "heartbeat_timeout", deviceId = id, level = "warning",
                detail = JSONObject().put("timeout_sec", HEARTBEAT_TIMEOUT_MS / 1000)
            )
            c.close()
        }
    }

    /** 单个连接：握手 + 帧读循环。 */
    inner class Conn(val socket: Socket) : Runnable {
        @Volatile var role = ""
        var deviceId: String? = null
        var username: String? = null
        var legacy: Boolean = false
        @Volatile var lastBeatMs: Long = System.currentTimeMillis()

        private val inp: InputStream = socket.getInputStream()
        private val out: OutputStream = socket.getOutputStream()
        private val sendLock = Any()

        // 分片重组
        private var fragOpcode = 0
        private val fragBuf = ByteArrayOutputStream()

        override fun run() {
            try {
                if (!handshake()) return
                readLoop()
            } catch (e: Exception) {
                Log.d("AWConsole", "conn end: ${e.message}")
            } finally {
                cleanup()
                close()
            }
        }

        // ==================== 握手 ====================

        private fun handshake(): Boolean {
            val headers = readHandshakeHeaders() ?: return false
            val requestLine = headers.firstOrNull() ?: return false
            val parts = requestLine.split(" ")
            if (parts.size < 3) return false
            val target = parts[1]
            val q = target.indexOf('?')
            val path = if (q >= 0) target.substring(0, q) else target
            val query = parseQuery(if (q >= 0) target.substring(q + 1) else "")

            val key = headers.mapNotNull { line ->
                val idx = line.indexOf(':')
                if (idx > 0) line.substring(0, idx).trim().lowercase() to line.substring(idx + 1).trim() else null
            }.toMap()["sec-websocket-key"]

            when {
                path == "/ws/panel" -> {
                    val user = auth.verifySession(query["token"])
                    if (user == null) { reject("未登录或登录已过期"); return false }
                    role = ROLE_PANEL
                    username = user
                    hub.panels.add(this)
                    sendHandshake(key)
                    sendInit()
                }
                path.startsWith("/ws/device/") -> {
                    val id = java.net.URLDecoder.decode(path.removePrefix("/ws/device/"), "UTF-8")
                    val how = auth.verifyDevice(id, query["token"], query["key"])
                    if (how == null) { reject("设备 Token 无效"); return false }
                    role = ROLE_DEVICE
                    deviceId = id
                    legacy = how == "legacy"
                    lastBeatMs = System.currentTimeMillis()
                    hub.devices[id] = this
                    storage.touchDevice(id)
                    if (!hub.deviceInfo.containsKey(id)) {
                        hub.deviceInfo[id] = JSONObject().put("device_name", id)
                    }
                    sendHandshake(key)
                    broadcastPanel(JSONObject().apply {
                        put("type", "device_connected")
                        put("device_id", id)
                        put("legacy_key", legacy)
                        put("timestamp", auth.nowIso())
                    })
                    storage.addEvent("device_connected", deviceId = id,
                        level = if (legacy) "warning" else "success", detail = JSONObject().put("auth", how))
                }
                else -> { reject("未知端点"); return false }
            }
            return true
        }

        /** 逐字节按行读取握手头，直到空行结束；握手阶段不用缓冲流，避免吃掉后续二进制帧。 */
        private fun readHandshakeHeaders(): List<String>? {
            val lines = mutableListOf<String>()
            val lineBuf = ByteArrayOutputStream()
            while (true) {
                val b = readByte() ?: return null
                if (b == '\n'.code) {
                    val line = lineBuf.toString("UTF-8").trimEnd('\r')
                    if (line.isEmpty()) break
                    lines.add(line)
                    lineBuf.reset()
                } else {
                    lineBuf.write(b)
                }
                if (lines.size > 100) return null
            }
            return lines
        }

        private fun sendHandshake(key: String?) {
            val accept = if (key != null) {
                val md = MessageDigest.getInstance("SHA-1")
                val raw = md.digest((key + WS_GUID).toByteArray(Charsets.UTF_8))
                Base64.encodeToString(raw, Base64.NO_WRAP)
            } else ""
            val resp = "HTTP/1.1 101 Switching Protocols\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: $accept\r\n\r\n"
            synchronized(sendLock) { out.write(resp.toByteArray(Charsets.UTF_8)); out.flush() }
        }

        private fun reject(msg: String) {
            try {
                val resp = "HTTP/1.1 401 Unauthorized\r\nContent-Length: ${msg.length}\r\n\r\n$msg"
                synchronized(sendLock) { out.write(resp.toByteArray()); out.flush() }
            } catch (_: Exception) {}
        }

        // ==================== 帧读循环 ====================

        private fun readLoop() {
            while (running && !socket.isClosed) {
                val b0 = readByte() ?: break
                val b1 = readByte() ?: break
                val fin = b0.toInt() and 0x80 != 0
                val opcode = b0.toInt() and 0x0F
                val masked = b1.toInt() and 0x80 != 0
                var len = b1.toInt() and 0x7F
                len = when (len) {
                    126 -> {
                        val h = readByte() ?: break
                        val l = readByte() ?: break
                        (h.toInt() and 0xFF shl 8) or (l.toInt() and 0xFF)
                    }
                    127 -> {
                        var hi = 0L
                        repeat(8) { hi = (hi shl 8) or (readByte()?.toLong() ?: 0L) }
                        hi.toInt()
                    }
                    else -> len
                }
                val mask = if (masked) {
                    val m = ByteArray(4)
                    var miss = false
                    for (i in 0..3) {
                        val b = readByte()
                        if (b == null) { miss = true; break }
                        m[i] = b.toByte()
                    }
                    if (miss) break
                    m
                } else null
                val payload = ByteArray(len)
                readFully(payload)
                if (masked && mask != null) {
                    for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                }

                when (opcode) {
                    OP_CLOSE -> break
                    OP_PING -> sendPong(payload)
                    OP_PONG -> { }
                    OP_TEXT, OP_BINARY -> handleDataFrame(fin, opcode, payload)
                    else -> { }
                }
            }
        }

        private fun handleDataFrame(fin: Boolean, opcode: Int, payload: ByteArray) {
            if (!fin) {
                fragOpcode = opcode
                fragBuf.reset()
                fragBuf.write(payload)
                return
            }
            val data = if (fragBuf.size() > 0) {
                fragBuf.write(payload)
                val merged = fragBuf.toByteArray()
                fragBuf.reset()
                merged
            } else payload
            val text = String(data, Charsets.UTF_8)
            val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
            when (role) {
                ROLE_PANEL -> handlePanelMessage(msg)
                ROLE_DEVICE -> handleDeviceMessage(msg)
            }
        }

        // ==================== 出站 ====================

        fun sendText(text: String) {
            val payload = text.toByteArray(Charsets.UTF_8)
            synchronized(sendLock) {
                try {
                    out.write(encodeHeader(OP_TEXT, payload.size, masked = false))
                    out.write(payload)
                    out.flush()
                } catch (_: Exception) {
                    close()
                }
            }
        }

        private fun sendPong(payload: ByteArray) {
            synchronized(sendLock) {
                try {
                    out.write(encodeHeader(OP_PONG, payload.size, masked = false))
                    out.write(payload)
                    out.flush()
                } catch (_: Exception) {}
            }
        }

        private fun encodeHeader(opcode: Int, len: Int, masked: Boolean): ByteArray {
            val b0 = 0x80 or opcode
            val maskBit = if (masked) 0x80 else 0
            return when {
                len <= 125 -> byteArrayOf(b0.toByte(), (maskBit or len).toByte())
                len <= 65535 -> byteArrayOf(
                    b0.toByte(), (maskBit or 126).toByte(),
                    (len ushr 8).toByte(), (len and 0xFF).toByte()
                )
                else -> {
                    val hi = (len.toLong() ushr 32).toInt()
                    val lo = len.toLong() and 0xFFFFFFFF
                    byteArrayOf(
                        b0.toByte(), (maskBit or 127).toByte(),
                        (hi ushr 24).toByte(), (hi ushr 16).toByte(), (hi ushr 8).toByte(), hi.toByte(),
                        (lo ushr 24).toByte(), (lo ushr 16).toByte(), (lo ushr 8).toByte(), lo.toByte()
                    )
                }
            }
        }

        private fun readByte(): Int? {
            val buf = ByteArray(1)
            val n = inp.read(buf)
            return if (n < 0) null else buf[0].toInt() and 0xFF
        }

        private fun readFully(buf: ByteArray) {
            var off = 0
            while (off < buf.size) {
                val n = inp.read(buf, off, buf.size - off)
                if (n < 0) break
                off += n
            }
        }

        // ==================== 面板消息 ====================

        private fun handlePanelMessage(msg: JSONObject) {
            when (msg.optString("type", "")) {
                "send_command" -> handleSendCommand(msg)
                "get_command_result" -> {
                    val cmdId = msg.optString("command_id", "")
                    val cached = hub.commandResults[cmdId]
                    if (cached != null) {
                        sendText(JSONObject().apply {
                            put("type", "command_result")
                            put("device_id", cached.optString("device_id", ""))
                            put("result", cached.opt("result") ?: JSONObject())
                            put("timestamp", cached.optString("timestamp", ""))
                        }.toString())
                    } else {
                        sendText(JSONObject().apply {
                            put("type", "error"); put("message", "未找到命令结果: $cmdId")
                        }.toString())
                    }
                }
            }
        }

        private fun handleSendCommand(msg: JSONObject) {
            val deviceId = msg.optString("device_id", "")
            val cmd = msg.opt("command")
            val cmdId = msg.optString("command_id", UUID.randomUUID().toString())
            val cmdObj = cmd as? JSONObject

            if (deviceId.isBlank() || cmdObj == null || !cmdObj.has("command")) {
                sendText(JSONObject().apply {
                    put("type", "error"); put("message", "命令格式不正确：缺少 device_id 或 command.command")
                }.toString())
                return
            }

            val rowId = "$cmdId:$deviceId"
            val commandName = cmdObj.optString("command", "unknown")
            storage.createCommand(rowId, cmdId, deviceId, cmdObj, status = "queued")
            storage.addEvent("command_created", deviceId = deviceId, commandId = cmdId,
                detail = JSONObject().put("command", commandName).put("params", cmdObj))

            val target = connections.firstOrNull { it.role == ROLE_DEVICE && it.deviceId == deviceId }
            if (target != null) {
                // 命令内的回环地址改写为局域网基址，避免设备拿到 127.0.0.1 无法下载媒体
                val rewritten = Enroll.rewriteLocalUrl(cmdObj, Enroll.httpBase(null)) as JSONObject
                val outCmd = if (commandName in listOf("play_audio", "play_audio_url") &&
                    rewritten.has("sync_deadline_ms") && !rewritten.has("sync_sent_at_ms")
                ) {
                    JSONObject(rewritten.toString()).apply {
                        put("sync_sent_at_ms", System.currentTimeMillis())
                    }
                } else rewritten
                val operator = auth.operatorBadge(username ?: "")
                val frame = JSONObject().apply {
                    put("type", "command")
                    put("command_id", cmdId)
                    put("command", outCmd)
                    put("operator", operator)
                    put("timestamp", auth.nowIso())
                }
                target.sendText(frame.toString())
                storage.updateCommandStatus(rowId, "delivered", attempts = 1, delivered = true)
                storage.addEvent("command_delivered", deviceId = deviceId, commandId = cmdId,
                    detail = JSONObject().put("command", commandName))
                sendText(JSONObject().apply {
                    put("type", "command_sent")
                    put("command_id", cmdId)
                    put("device_id", deviceId)
                    put("status", "delivered")
                }.toString())
            } else {
                val offlineMessage = "设备 $deviceId 不在线，命令未入队执行"
                storage.updateCommandStatus(rowId, "offline", error = offlineMessage, completed = true)
                storage.addEvent("command_offline", deviceId = deviceId, commandId = cmdId,
                    level = "warning", detail = JSONObject().put("command", commandName))
                sendText(JSONObject().apply {
                    put("type", "command_failed")
                    put("command_id", cmdId)
                    put("device_id", deviceId)
                    put("status", "offline")
                    put("message", offlineMessage)
                }.toString())
            }
        }

        // ==================== 设备消息 ====================

        private fun handleDeviceMessage(msg: JSONObject) {
            val id = deviceId ?: return
            when (msg.optString("type", "")) {
                "register" -> { lastBeatMs = System.currentTimeMillis(); handleRegister(id, msg) }
                "heartbeat" -> { lastBeatMs = System.currentTimeMillis(); handleHeartbeat(id, msg) }
                "ping" -> { lastBeatMs = System.currentTimeMillis(); sendText(JSONObject().apply {
                    put("type", "pong")
                    put("client_ms", msg.opt("client_ms"))
                    put("server_ms", System.currentTimeMillis())
                }.toString()) }
                "command_ack" -> {
                    val cmdId = msg.optString("command_id", "")
                    val rowId = "$cmdId:$id"
                    storage.updateCommandStatus(rowId, "acked", acked = true)
                    storage.addEvent("command_acked", deviceId = id, commandId = cmdId,
                        detail = JSONObject().put("timestamp", msg.optString("timestamp")))
                    broadcastPanel(JSONObject().apply {
                        put("type", "command_ack")
                        put("command_id", cmdId)
                        put("device_id", id)
                        put("timestamp", auth.nowIso())
                    })
                }
                "command_result" -> {
                    val cmdId = msg.optString("command_id", "")
                    val result = msg.opt("data") as? JSONObject ?: JSONObject()
                    val rowId = "$cmdId:$id"
                    val success = !result.has("success") || result.optBoolean("success", true)
                    val status = if (success) "succeeded" else "failed"
                    val error = if (success) null else result.optString("message", "设备返回失败")
                    storage.updateCommandStatus(rowId, status, result = result, error = error, completed = true)
                    storage.addEvent(
                        if (success) "command_succeeded" else "command_failed",
                        deviceId = id, commandId = cmdId,
                        level = if (success) "success" else "warning", detail = result
                    )
                    hub.commandResults[cmdId] = JSONObject().apply {
                        put("device_id", id)
                        put("result", result)
                        put("timestamp", auth.nowIso())
                    }
                    broadcastPanel(JSONObject().apply {
                        put("type", "command_result")
                        put("command_id", cmdId)
                        put("device_id", id)
                        put("data", result)
                    })
                }
                "status_update" -> broadcastPanel(JSONObject().apply {
                    put("type", "status_update")
                    put("device_id", id)
                    put("data", msg.opt("data") ?: JSONObject())
                })
                "screen_state" -> broadcastPanel(JSONObject().apply {
                    put("type", "screen_state")
                    put("device_id", id)
                    put("state", msg.optString("state", "stopped"))
                    put("message", msg.optString("message", ""))
                    put("width", msg.opt("width"))
                    put("height", msg.opt("height"))
                    put("fps", msg.opt("fps"))
                    put("real_width", msg.opt("real_width"))
                    put("real_height", msg.opt("real_height"))
                    put("density_dpi", msg.opt("density_dpi"))
                    put("rotation", msg.opt("rotation"))
                })
                "screen_frame" -> broadcastPanel(JSONObject().apply {
                    put("type", "screen_frame")
                    put("device_id", id)
                    put("seq", msg.opt("seq"))
                    put("width", msg.opt("width"))
                    put("height", msg.opt("height"))
                    put("ts", msg.opt("ts"))
                    put("data", msg.opt("data"))
                })
                "audio_state" -> broadcastPanel(JSONObject().apply {
                    put("type", "audio_state")
                    put("device_id", id)
                    put("state", msg.optString("state", "stopped"))
                    put("message", msg.optString("message", ""))
                    put("rate", msg.opt("rate"))
                    put("source", msg.opt("source"))
                })
                "audio_chunk" -> broadcastPanel(JSONObject().apply {
                    put("type", "audio_chunk")
                    put("device_id", id)
                    put("rate", msg.optInt("rate", 16000))
                    put("level", msg.opt("level"))
                    put("ts", msg.opt("ts"))
                    put("data", msg.opt("data"))
                })
            }
        }

        private fun handleRegister(id: String, msg: JSONObject) {
            val fields = extractDeviceFields(msg)
            val info = JSONObject().apply {
                put("device_name", fields.optString("device_name", id))
                put("model", fields.optString("model", "未知"))
                put("android_version", fields.optString("android_version", "未知"))
                put("registered_at", auth.nowIso())
                if (fields.has("brand")) put("brand", fields.getString("brand"))
                if (fields.has("app_version")) put("app_version", fields.getString("app_version"))
                if (fields.has("app_code")) put("app_code", fields.getString("app_code"))
                if (fields.has("device_type")) put("device_type", fields.getString("device_type"))
            }
            hub.deviceInfo[id] = info
            storage.recordRegistration(id, fields, msg, legacy = legacy)
            broadcastPanel(JSONObject().apply {
                put("type", "device_registered")
                put("device_id", id)
                put("data", info)
            })
            storage.addEvent("device_registered", deviceId = id, detail = info)
        }

        private fun handleHeartbeat(id: String, msg: JSONObject) {
            val hb = msg.opt("data") as? JSONObject ?: JSONObject()
            val heartbeatAt = auth.nowIso()
            val merged = JSONObject()
            synchronized(hub.deviceInfo) {
                val prev = hub.deviceInfo[id] ?: JSONObject()
                mergeInto(merged, prev)
                mergeInto(merged, hb)
                merged.put("last_heartbeat", heartbeatAt)
                hub.deviceInfo[id] = merged
            }
            storage.recordHeartbeat(id, hb)
            broadcastPanel(JSONObject().apply {
                put("type", "device_heartbeat")
                put("device_id", id)
                put("data", hb)
                put("timestamp", heartbeatAt)
            })
        }

        private fun extractDeviceFields(message: JSONObject): JSONObject {
            val merged = JSONObject()
            val keys = message.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (k != "type" && k != "data") merged.put(k, message.get(k))
            }
            val data = message.opt("data")
            if (data is JSONObject) {
                val dk = data.keys()
                while (dk.hasNext()) {
                    val k = dk.next()
                    if (!merged.has(k)) merged.put(k, data.get(k))
                }
            }
            val candidates = mapOf(
                "device_name" to listOf("device_name", "deviceName", "name"),
                "brand" to listOf("brand", "manufacturer", "device_brand"),
                "model" to listOf("model", "device_model"),
                "android_version" to listOf("android_version", "androidVersion", "os_version", "os_version_name"),
                "app_version" to listOf("app_version", "version_name", "versionName"),
                "app_code" to listOf("app_code", "version_code", "versionCode"),
                "device_type" to listOf("device_type", "deviceType", "platform"),
            )
            val out = JSONObject()
            for ((field, names) in candidates) {
                for (name in names) {
                    val v = merged.optString(name, "")
                    if (v.isNotBlank()) { out.put(field, v.take(120)); break }
                }
            }
            return out
        }

        // ==================== 广播 / 清理 ====================

        private fun broadcastPanel(message: JSONObject) {
            val payload = message.toString()
            for (p in connections) {
                if (p.role == ROLE_PANEL) p.sendText(payload)
            }
        }

        private fun sendInit() {
            val info = JSONObject()
            synchronized(hub.deviceInfo) {
                for ((id, payload) in hub.deviceInfo) info.put(id, payload)
            }
            val ids = JSONArray()
            for (id in hub.onlineDeviceIds()) ids.put(id)
            sendText(JSONObject().apply {
                put("type", "init")
                put("devices", ids)
                put("device_info", info)
                put("username", username)
                put("legacy_devices", auth.legacyFlags())
            }.toString())
        }

        private fun cleanup() {
            connections.remove(this)
            when (role) {
                ROLE_PANEL -> hub.removePanel(this)
                ROLE_DEVICE -> {
                    val id = deviceId ?: return
                    hub.removeDevice(id)
                    broadcastPanel(JSONObject().apply {
                        put("type", "device_disconnected")
                        put("device_id", id)
                        put("timestamp", auth.nowIso())
                    })
                    storage.addEvent("device_disconnected", deviceId = id, level = "warning")
                }
            }
        }

        internal fun close() {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val out = mutableMapOf<String, String>()
        for (pair in raw.split('&')) {
            val eq = pair.indexOf('=')
            val key = if (eq >= 0) pair.substring(0, eq) else pair
            val value = if (eq >= 0) pair.substring(eq + 1) else ""
            out[java.net.URLDecoder.decode(key, "UTF-8")] = java.net.URLDecoder.decode(value, "UTF-8")
        }
        return out
    }

    private fun mergeInto(target: JSONObject, source: JSONObject) {
        val keys = source.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            target.put(key, source.get(key))
        }
    }

    companion object {
        private const val ROLE_PANEL = "panel"
        private const val ROLE_DEVICE = "device"
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val OP_CONT = 0x0
        private const val OP_TEXT = 0x1
        private const val OP_BINARY = 0x2
        private const val OP_CLOSE = 0x8
        private const val OP_PING = 0x9
        private const val OP_PONG = 0xA

        private const val MONITOR_SCAN_MS = 5_000L
        private const val CMD_EXPIRE_SEC = 120
        private const val CMD_STALE_SEC = 12
        private const val CMD_MAX_ATTEMPTS = 3
        private const val HEARTBEAT_TIMEOUT_MS = 90_000L
    }
}
