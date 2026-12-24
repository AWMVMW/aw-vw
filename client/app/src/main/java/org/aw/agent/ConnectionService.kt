// ==================== WebSocket 连接服务（前台服务）====================
package org.aw.agent

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.core.content.ContextCompat
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

class ConnectionService : Service() {
    
    companion object {
        const val TAG = "ConnectionService"

        /** 面板常见以 127.0.0.1/localhost 形式下发地址，手机上需要换成服务器实际地址 */
        private val LOOPBACK_URL_PREFIX = Regex(
            "^(?i:https?)://(?:127\\.0\\.0\\.1|localhost|0\\.0\\.0\\.0)(?::\\d{1,5})?"
        )
        const val ACTION_CONNECT = "action_connect"
        const val ACTION_DISCONNECT = "action_disconnect"
        /** 本地广播：连接状态变化，供快捷设置磁贴刷新。 */
        const val ACTION_STATE_CHANGED = "action_state_changed"
        const val ACTION_START_SCREEN = "action_start_screen"
        const val ACTION_STOP_SCREEN = "action_stop_screen"
        const val ACTION_START_AUDIO = "action_start_audio"
        const val ACTION_STOP_AUDIO = "action_stop_audio"
        const val EXTRA_SERVER_URL = "extra_server_url"
        const val EXTRA_CONNECT_KEY = "extra_connect_key"
        const val EXTRA_WS_PORT = "extra_ws_port"
        const val EXTRA_FORCE_RECONNECT = "extra_force_reconnect"
        const val EXTRA_SCREEN_RESULT_CODE = "extra_screen_result_code"
        const val EXTRA_SCREEN_RESULT_DATA = "extra_screen_result_data"
        const val NOTIFICATION_ID = 1001

        /** 有没有正在跑的投屏，供首页按钮和设置页显示状态 */
        @Volatile
        var isScreenCasting = false
            private set

        /** 有没有正在回传声音 */
        @Volatile
        var isAudioStreaming = false
            private set
        
        // 全局连接状态
        var isConnected = false
            private set

        /** 是否正在发起连接（供快捷磁贴显示“连接中”）。 */
        val isConnecting: Boolean get() = connecting
        
        // 全局设备信息
        var currentBattery = 0
        var currentStorage = "未知"
        var currentNetwork = "未知"
        var deviceName: String = ""

        /** 最近一次操作的远程操作者（面板账号显示名 / 头像），供界面展示“谁在控制” */
        var lastOperatorName: String = ""
        var lastOperatorAvatar: String = ""

        /** 查询类命令不弹“谁在控制”，避免设备被刷屏 */
        private val SILENT_OPERATOR_COMMANDS = setOf(
            "get_status", "get_device_info", "get_volume", "get_brightness",
            "get_location", "list_apps", "ping", "get_wifi_info", "get_storage",
            "get_keepalive_status", "heartbeat", "screenshot",
            // 触摸回控是连续高频指令，不能每一下都在手机上弹 Toast
            "touch_gesture", "clipboard_get", "screen_frame", "screen_tune"
        )
        
        private var wsClient: WebSocket? = null
        private var httpClient: OkHttpClient? = null
        private var handler: Handler? = null
        private var serverUrl: String = ""
        private var connectKey: String = ""
        /** WS 独立端口；null 表示与 HTTP 同端口（向后兼容电脑版/VPS）。 */
        private var wsPort: Int? = null
        private var currentDeviceId: String = ""
        private var connecting: Boolean = false
        private var connectionGeneration: Int = 0
        private var reconnectAttempts: Int = 0
        private var userDisconnected: Boolean = false
    }
    
    override fun onCreate() {
        super.onCreate()
        handler = Handler(Looper.getMainLooper())
        loadSavedConnectionConfig()
        runCatching {
            val p = getSharedPreferences("config", MODE_PRIVATE)
            lastOperatorName = p.getString("operator_name", "") ?: ""
            lastOperatorAvatar = p.getString("operator_avatar", "") ?: ""
        }
        Log.d(TAG, "Service created")
        Diagnostics.log(this, "Service", "连接服务创建")
        currentDeviceId = generateDeviceId()
        deviceName = "${android.os.Build.BRAND} ${android.os.Build.MODEL}"
        registerDownloadReceiver()
    }
    
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> disconnectAndStop()
            ACTION_START_SCREEN -> {
                val code = intent.getIntExtra(EXTRA_SCREEN_RESULT_CODE, android.app.Activity.RESULT_CANCELED)
                @Suppress("DEPRECATION")
                val data: Intent? = intent.getParcelableExtra(EXTRA_SCREEN_RESULT_DATA)
                if (data == null) {
                    sendScreenState("error", "没有拿到录屏授权数据")
                } else {
                    startScreenCapture(code, data)
                }
            }
            ACTION_STOP_SCREEN -> stopScreenCapture("面板已停止投屏")
            ACTION_START_AUDIO -> startAudioStream()
            ACTION_STOP_AUDIO -> stopAudioStream("已停止声音回传")
            ACTION_CONNECT -> {
                userDisconnected = false
                val newUrl = intent.getStringExtra(EXTRA_SERVER_URL) ?: serverUrl
                val newKey = intent.getStringExtra(EXTRA_CONNECT_KEY) ?: connectKey
                // 仅当 intent 显式携带 WS 独立端口时才覆盖；未携带（自动重连/磁贴等路径）保留已从配置加载的 wsPort，
                // 否则成员端口被置空，WS 会回退复用 HTTP 端口导致握手 404。
                val newWsPort = intent.getIntExtra(EXTRA_WS_PORT, -1).takeIf { it in 1..65535 }
                val force = intent.getBooleanExtra(EXTRA_FORCE_RECONNECT, false)

                serverUrl = newUrl
                connectKey = newKey
                if (newWsPort != null) wsPort = newWsPort
                if (newUrl.isBlank() || newKey.isBlank()) {
                    Log.d(TAG, "缺少服务器地址或密钥，不发起连接")
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForegroundCompat(createNotification())

                val sameEndpoint = wsClient != null
                if (!force && (isConnected || connecting) && sameEndpoint) {
                    Log.d(TAG, "连接已存在，跳过重复连接")
                    updateNotificationStatus(if (isConnected) "已连接" else "连接中")
                } else {
                    connectToWebSocket()
                }
            }
            null -> {
                // START_STICKY 重建服务时 Intent 可能为 null；使用保存的配置自动恢复长连接。
                if (!userDisconnected && !isConnected && !connecting) {
                    loadSavedConnectionConfig()
                    if (!autoReconnectEnabled()) {
                        LegacyCompat.stopForeground(this)
                        stopSelf()
                        return START_NOT_STICKY
                    }
                    if (serverUrl.isNotBlank()) {
                        startForegroundCompat(createNotification())
                        connectToWebSocket()
                    }
                }
            }
        }
        return START_STICKY
    }

    /** 命令名转中文，避免设备端提示里出现 set_brightness 这种内部名 */
    private fun commandLabel(name: String): String = when (name) {
        "set_volume", "get_volume" -> "调节音量"
        "set_brightness", "get_brightness" -> "调节亮度"
        "play_audio", "stop_audio" -> "播放音频"
        "show_toast" -> "发提示"
        "show_dialog" -> "弹窗消息"
        "show_notification" -> "通知栏消息"
        "vibrate" -> "震动"
        "wake_screen", "screen_on" -> "点亮屏幕"
        "lock_screen" -> "锁屏"
        "go_home" -> "返回桌面"
        "go_back" -> "返回上一页"
        "open_url" -> "打开网页"
        "open_wifi_settings", "toggle_wifi" -> "WiFi 设置"
        "open_bluetooth_settings", "toggle_bluetooth" -> "蓝牙设置"
        "open_location_settings", "get_location" -> "定位"
        "push_image", "push_file" -> "推送文件"
        "start_screen", "stop_screen" -> "投屏"
        "start_audio", "stop_audio_stream" -> "声音回传"
        "app_launch" -> "启动应用"
        "download_url" -> "下载文件"
        "touch_gesture" -> "远程手势"
        "input_text" -> "远程输入文字"
        "clipboard_set" -> "同步剪贴板"
        "clipboard_get" -> "读取剪贴板"
        else -> name
    }

    /** 把“谁在控制”记到本地配置，主界面和设置页可直接读取展示 */
    private fun rememberOperator(name: String, avatar: String) {
        if (name.isBlank()) return
        runCatching {
            getSharedPreferences("config", MODE_PRIVATE).edit()
                .putString("operator_name", name)
                .putString("operator_avatar", avatar)
                .putLong("operator_time", System.currentTimeMillis())
                .apply()
        }
    }

    private fun loadSavedConnectionConfig() {
        if (serverUrl.isNotBlank() && connectKey.isNotBlank()) return
        val prefs = getSharedPreferences("config", MODE_PRIVATE)
        var savedUrl = prefs.getString("server_url", serverUrl) ?: serverUrl
        if (ServerConfig.isLegacyLoopbackDefault(savedUrl)) {
            // 旧版本烧写的本机回环默认值不再保留，清空后由扫码 / 深链 / 手动填写。
            savedUrl = ""
            prefs.edit().putString("server_url", "").apply()
        }
        serverUrl = savedUrl
        connectKey = prefs.getString("connect_key", connectKey) ?: connectKey
        wsPort = prefs.getString("ws_port", "")?.toIntOrNull()?.takeIf { it in 1..65535 }
    }

    private fun autoReconnectEnabled(): Boolean =
        getSharedPreferences("config", MODE_PRIVATE)
            .getBoolean("auto_reconnect", true)

    /**
     * 网页端显式指定 direct/preview/open_after/mode 时以指令为准；
     * 未指定时才使用被控端“默认直接显示/打开”偏好。
     */
    private fun resolveDirectOpen(params: JSONObject): Boolean {
        val mode = params.optString("mode", "").trim()
        val hasExplicitChoice = params.has("direct") ||
            params.has("preview") ||
            params.has("open_after") ||
            mode.isNotBlank()

        if (!hasExplicitChoice) {
            return getSharedPreferences("config", MODE_PRIVATE)
                .getBoolean("default_direct_push", false)
        }

        return params.optBoolean("direct", false) ||
            params.optBoolean("preview", false) ||
            params.optBoolean("open_after", false) ||
            mode.equals("direct", ignoreCase = true)
    }
    
    override fun onBind(intent: Intent?): IBinder? = null
    
    private var torchOn = false
    private var downloadReceiver: BroadcastReceiver? = null
    private var imageOverlayView: View? = null
    private val appVersion: String by lazy {
        try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "unknown"
        } catch (_: Exception) {
            "unknown"
        }
    }
    private val batteryOptimizationIgnored: Boolean
        get() = LegacyCompat.isIgnoringBatteryOptimizations(this)
    private var mediaPlayer: android.media.MediaPlayer? = null
    private var pendingStartRunnable: Runnable? = null
    private var audioScheduleHandler: android.os.Handler? = null
    private val SYNC_PREROLL_MS = 900L
    // 与电脑（服务端）的时钟偏差：serverEpochMs ≈ System.currentTimeMillis() + serverClockOffsetMs
    @Volatile private var serverClockOffsetMs: Long = 0L
    @Volatile private var clockOffsetReady: Boolean = false
    private var bestClockRttMs: Long = Long.MAX_VALUE
    private var bestClockRttAt: Long = 0L
    private var timeSyncStarted = false
    private var lastAudioUrl: String = ""
    private var audioPositionMs: Int = 0
    private val recentCommandResults = object : LinkedHashMap<String, JSONObject>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, JSONObject>?): Boolean = size > 100
    }

    private fun closeWebSocketQuietly() {
        try {
            wsClient?.close(1000, "关闭旧连接")
        } catch (_: Exception) {
        }
        wsClient = null
        try {
            httpClient?.dispatcher?.cancelAll()
        } catch (_: Exception) {
        }
        httpClient = null
    }

    private fun disconnectAndStop() {
        Log.d(TAG, "用户主动断开连接")
        userDisconnected = true
        getSharedPreferences("config", MODE_PRIVATE)
            .edit().putBoolean("resume_on_start", false).apply()
        connectionGeneration++
        connecting = false
        isConnected = false
        handler?.removeCallbacksAndMessages(null)
        closeWebSocketQuietly()
        updateNotificationStatus("已断开")
        LegacyCompat.stopForeground(this)
        stopSelf()
    }

    private fun connectToWebSocket() {
        handler?.removeCallbacksAndMessages(null)
        connectionGeneration++
        val generation = connectionGeneration
        connecting = true
        isConnected = false
        closeWebSocketQuietly()

        // 先取设备 Token（首次接入时用注册密钥换发并缓存），再打开 WS
        val gen = generation
        ensureDeviceToken { deviceToken ->
            if (gen != connectionGeneration) return@ensureDeviceToken
            openWebSocket(gen, deviceToken)
        }
    }

    /** 设备独立 Token：有缓存直接用；没有就调 /api/device/register 换一个。失败返回空串走旧密钥。 */
    private fun ensureDeviceToken(onReady: (String) -> Unit) {
        val prefs = getSharedPreferences("config", MODE_PRIVATE)
        val cached = prefs.getString("device_token", "") ?: ""
        if (cached.isNotBlank()) {
            onReady(cached)
            return
        }
        Thread {
            var token = ""
            try {
                val base = ServerConfig.panelUrl(serverUrl)
                val body = JSONObject()
                    .put("device_id", currentDeviceId)
                    .put("key", connectKey)
                    .toString()
                val req = Request.Builder()
                    .url("$base/api/device/register")
                    .post(body.toRequestBody("application/json".toMediaType()))
                    .build()
                OkHttpClient.Builder()
                    .connectTimeout(6, TimeUnit.SECONDS)
                    .readTimeout(6, TimeUnit.SECONDS)
                    .build()
                    .newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val txt = resp.body?.string() ?: ""
                            token = JSONObject(txt).optString("token", "")
                        } else {
                            Log.w(TAG, "设备注册被拒绝: HTTP ${resp.code}")
                        }
                    }
            } catch (e: Exception) {
                Log.w(TAG, "设备注册失败（将退回全局密钥）: ${e.message}")
            }
            if (token.isNotBlank()) prefs.edit().putString("device_token", token).apply()
            handler?.post { onReady(token) }
        }.start()
    }

    private fun openWebSocket(generation: Int, deviceToken: String) {
        // 兼容用户填写 IP:端口、http://、https://、ws:// 等形式
        val fullUrl = try {
            ServerConfig.deviceWsUrlAuth(serverUrl, currentDeviceId, connectKey, deviceToken, wsPort)
        } catch (e: Exception) {
            connecting = false
            Log.e(TAG, "服务器地址格式错误: ${e.message}")
            updateNotificationStatus("地址错误")
            handler?.post {
                Toast.makeText(this, "服务器地址格式错误，请填写如 192.168.x.x:8000", Toast.LENGTH_LONG).show()
            }
            LegacyCompat.stopForeground(this)
            stopSelf()
            return
        }
        Log.d(TAG, "Connecting to: $fullUrl")

        val request = try {
            Request.Builder()
                .url(fullUrl)
                .header("User-Agent", "AwAgent-Android/${android.os.Build.VERSION.RELEASE}")
                .build()
        } catch (e: Exception) {
            connecting = false
            Log.e(TAG, "构造请求失败: ${e.message}")
            updateNotificationStatus("地址错误")
            return
        }
        
        val client = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(30, TimeUnit.SECONDS)
            .build()
        httpClient = client

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                handler?.post {
                    if (generation != connectionGeneration) return@post
                    connecting = false
                    Log.d(TAG, "WebSocket connected")
                    Diagnostics.log(this@ConnectionService, "WS", "WebSocket 已连接")
                    isConnected = true
                    reconnectAttempts = 0
                    getSharedPreferences("config", MODE_PRIVATE)
                        .edit().putBoolean("resume_on_start", true).apply()
                    updateNotificationStatus("已连接")

                    // 启动心跳
                    startHeartbeat()

                    // 校准与电脑的时钟偏差（多台同步播放用）
                    startTimeSync()

                    // 启动状态监控
                    startStatusMonitoring()

                    Toast.makeText(this@ConnectionService, "已连接到服务器", Toast.LENGTH_SHORT).show()
                }
            }
            
            override fun onMessage(webSocket: WebSocket, text: String) {
                handler?.post {
                    if (generation != connectionGeneration) return@post
                    Log.d(TAG, "Received: $text")
                    handleMessage(text)
                }
            }
            
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                Log.d(TAG, "Received binary: ${bytes.base64()}")
            }
            
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                handler?.post {
                    if (generation != connectionGeneration) return@post
                    connecting = false
                    Log.d(TAG, "WebSocket closed: $code - $reason")
                    Diagnostics.log(this@ConnectionService, "WS", "连接关闭 code=$code reason=$reason")
                    // 鉴权类关闭：旧令牌已失效，清除缓存以便重连时重新注册
                    if (code == 401 || code == 403 || code == 4001 || code == 4401 || code == 4403) {
                        getSharedPreferences("config", MODE_PRIVATE).edit()
                            .remove("device_token").apply()
                        Log.w(TAG, "连接被鉴权关闭，清除设备令牌待重连注册")
                    }
                    isConnected = false
                    updateNotificationStatus("已断开")
                    scheduleReconnect()
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                handler?.post {
                    if (generation != connectionGeneration) return@post
                    connecting = false
                    Log.d(TAG, "WebSocket closing: $code - $reason")
                    webSocket.close(code, reason)
                    isConnected = false
                    updateNotificationStatus("已断开")
                    scheduleReconnect()
                }
            }

            @Suppress("PARAMETER_NAME_CHANGED_ON_OVERRIDE")
            override fun onFailure(webSocket: WebSocket, error: Throwable, response: Response?) {
                handler?.post {
                    if (generation != connectionGeneration) return@post
                    connecting = false
                    Log.e(TAG, "WebSocket error: ${error.message}")
                    Diagnostics.log(this@ConnectionService, "WS", "连接失败：${error.javaClass.simpleName} ${error.message}")
                    isConnected = false
                    // Token 被服务端判定无效（设备重装/服务端重置）时清掉缓存，下次重连重新注册
                    val code = response?.code ?: 0
                    if (code == 401 || code == 403) {
                        getSharedPreferences("config", MODE_PRIVATE).edit()
                            .remove("device_token").apply()
                        Log.w(TAG, "设备 Token 已失效，下次重连将重新注册")
                    }
                    updateNotificationStatus("连接失败: ${error.message ?: "未知错误"}")
                    scheduleReconnect()
                }
            }
        }

        wsClient = client.newWebSocket(request, listener)
    }

    private fun handleMessage(text: String) {
        try {
            val json = JSONObject(text)
            val type = json.getString("type")
            
            when (type) {
                "pong" -> handleTimeSyncPong(json)
                "command" -> {
                    val commandId = json.optString("command_id", "")
                    val command = json.optJSONObject("command") ?: JSONObject()
                    val commandName = command.optString("command", "unknown")
                    // 面板登录账号的显示名 / 头像，用来在设备端标出“谁在控制”
                    val operator = json.optJSONObject("operator")
                    if (operator != null) {
                        val name = operator.optString("display_name", "").ifBlank {
                            operator.optString("username", "")
                        }
                        val avatar = operator.optString("avatar", "")
                        lastOperatorName = name
                        lastOperatorAvatar = avatar
                        rememberOperator(name, avatar)
                        if (commandName !in SILENT_OPERATOR_COMMANDS && name.isNotBlank()) {
                            handler?.post {
                                runCatching {
                                    Toast.makeText(
                                        this,
                                        "🖥 由「$name」远程操作：${commandLabel(commandName)}",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                        }
                    }
                    Log.d(TAG, "Executing command: $commandName (id: $commandId)")

                    if (commandId.isNotBlank()) {
                        synchronized(recentCommandResults) {
                            recentCommandResults[commandId]?.let { cached ->
                                Log.d(TAG, "重复命令 $commandId，直接重发上次结果")
                                val duplicateMsg = JSONObject().apply {
                                    put("type", "command_result")
                                    put("command_id", commandId)
                                    put("data", cached)
                                    put("duplicate", true)
                                }
                                sendToServer(duplicateMsg.toString())
                                return
                            }
                        }

                        val ackMsg = JSONObject().apply {
                            put("type", "command_ack")
                            put("command_id", commandId)
                            put("timestamp", System.currentTimeMillis())
                        }
                        sendToServer(ackMsg.toString())
                    }

                    val result = try {
                        executeCommand(commandName, command)
                    } catch (e: Throwable) {
                        Log.e(TAG, "Command execution failed: $commandName", e)
                        JSONObject().apply {
                            put("success", false)
                            put("message", "客户端执行异常：${e.message ?: e.javaClass.simpleName}")
                        }
                    }

                    // 只记录命令名与成败，不记录文字、剪贴板、URL 参数等可能含隐私的内容；
                    // 高频手势/心跳类命令不写文件，避免日志快速膨胀。
                    if (commandName !in SILENT_OPERATOR_COMMANDS) {
                        val ok = result.optBoolean("success", true)
                        Diagnostics.log(
                            this,
                            "Command",
                            "${commandLabel(commandName)}：${if (ok) "成功" else "失败"}"
                        )
                    }

                    if (commandId.isNotBlank()) {
                        synchronized(recentCommandResults) {
                            recentCommandResults[commandId] = result
                        }
                    }

                    // 发送结果回服务器
                    val resultMsg = JSONObject().apply {
                        put("type", "command_result")
                        put("command_id", commandId)
                        put("data", result)
                    }
                    sendToServer(resultMsg.toString())
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Error handling message: ${e.message}", e)
        }
    }
    
    private fun executeCommand(commandName: String, params: JSONObject): JSONObject {
        val result = JSONObject()

        // 「只看不控」：开启后只接受查看类与推送类命令，其他控制命令一律拒绝
        if (isReadOnlyMode() && !isReadOnlyAllowed(commandName)) {
            result.put("success", false)
            result.put("read_only", true)
            result.put("message", "这台设备已开启「只看不控」，不接受远程控制命令")
            return result
        }

        try {
            when (commandName) {
                // ===== 系统控制 =====
                "get_volume" -> {
                    val audioManager = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
                    val current = audioManager.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
                    val max = audioManager.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
                    result.put("current", current)
                    result.put("max", max)
                    result.put("percent", if (max > 0) current * 100 / max else 0)
                    result.put("stream", "音乐音量")
                    result.put("volume_fixed", audioManager.isVolumeFixed)
                    result.put("dnd_access", LegacyCompat.hasNotificationPolicyAccess(this))
                }

                "set_volume" -> {
                    val audioManager = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
                    val dndAccessGranted = LegacyCompat.hasNotificationPolicyAccess(this)
                    val max = audioManager.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
                    val target = if (params.has("percent")) {
                        val percent = params.optInt("percent", 50).coerceIn(0, 100)
                        Math.round(percent / 100f * max).toInt().coerceIn(0, max)
                    } else {
                        params.optInt("level", max / 2).coerceIn(0, max)
                    }

                    // 部分 ROM 对后台音频调用有限制，切到主线程执行并回读校验。
                    // 注意：Runnable 内异常必须就地捕获，否则会直接崩溃 App 进程。
                    val latch = java.util.concurrent.CountDownLatch(1)
                    val volumeError = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
                    val applyVolume = Runnable {
                        try {
                            // 不要加 FLAG_ALLOW_RINGER_MODES：它会触发勿扰/铃声策略权限，
                            // 在 ColorOS/Android 15 上可能直接抛 SecurityException。
                            audioManager.setStreamVolume(
                                android.media.AudioManager.STREAM_MUSIC,
                                target,
                                android.media.AudioManager.FLAG_SHOW_UI
                            )
                        } catch (t: Throwable) {
                            volumeError.set(t)
                            Log.e(TAG, "setStreamVolume failed", t)
                        } finally {
                            latch.countDown()
                        }
                    }
                    handler?.post(applyVolume) ?: applyVolume.run()
                    latch.await(2, TimeUnit.SECONDS)
                    volumeError.get()?.let { error ->
                        val dndBlocked = error is SecurityException &&
                            (error.message?.contains("Do Not Disturb", ignoreCase = true) == true ||
                                error.message?.contains("notification policy", ignoreCase = true) == true)
                        result.put("success", false)
                        result.put("current", audioManager.getStreamVolume(android.media.AudioManager.STREAM_MUSIC))
                        result.put("max", max)
                        result.put("requested", target)
                        result.put("dnd_access", dndAccessGranted)
                        if (dndBlocked) {
                            result.put("limited", true)
                            result.put("need_permission", "ACCESS_NOTIFICATION_POLICY")
                            result.put(
                                "message",
                                "系统勿扰/铃声策略阻止了音量修改。请关闭勿扰/静音联动，或在手机上授予“通知使用权限/勿扰权限”后重试。"
                            )
                        } else {
                            result.put("message", "设置音量失败：${error.message ?: error.javaClass.simpleName}")
                        }
                        return result
                    }
                    // ColorOS 可能异步更新音量，短时间回读仍是旧值；只要 Binder 调用没有抛异常，
                    // 就按目标值更新控制面板，避免滑块被旧回读值弹回。
                    Thread.sleep(450)
                    var after = target
                    try {
                        after = audioManager.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
                    } catch (_: Throwable) {
                    }
                    val requestedPercent = if (max > 0) target * 100 / max else 0
                    val confirmed = after == target
                    result.put("success", true)
                    result.put("requested", target)
                    result.put("current", after)
                    result.put("max", max)
                    result.put("percent", requestedPercent)
                    result.put("reported_percent", if (max > 0) after * 100 / max else 0)
                    result.put("confirmed", confirmed)
                    result.put("volume_fixed", try { audioManager.isVolumeFixed } catch (_: Throwable) { false })
                    result.put(
                        "message",
                        if (confirmed) "音乐音量已设置为 $target/$max"
                        else "音量指令已接受；部分 ColorOS 版本系统音量条更新较慢，当前回读为 $after/$max。"
                    )
                }
                
                "get_brightness" -> {
                    try {
                        val brightness = android.provider.Settings.System.getInt(
                            contentResolver,
                            android.provider.Settings.System.SCREEN_BRIGHTNESS
                        )
                        val mode = android.provider.Settings.System.getInt(
                            contentResolver,
                            android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE,
                            android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
                        )
                        result.put("current", brightness)
                        result.put("max", 255)
                        result.put("percent", brightness * 100 / 255)
                        result.put("auto_mode", mode == android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC)
                    } catch (e: Exception) {
                        result.put("success", false)
                        result.put("limited", true)
                        result.put("message", "读取亮度失败：${e.message}")
                    }
                }

                "set_brightness" -> {
                    if (!LegacyCompat.canWriteSettings(this)) {
                        result.put("success", false)
                        result.put("limited", true)
                        result.put("need_permission", "WRITE_SETTINGS")
                        result.put("message", "缺少修改系统设置权限，已尝试打开授权页，请在手机上允许“修改系统设置”后重试")
                        try {
                            val intent = Intent(
                                android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS,
                                android.net.Uri.parse("package:$packageName")
                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            startActivity(intent)
                        } catch (_: Exception) {
                        }
                        postPermissionNotification(
                            "需要亮度修改权限",
                            "点击打开AW 被控端，进入“特殊权限”后允许修改系统设置。",
                            "write_settings"
                        )
                    } else {
                        val percent = if (params.has("percent")) {
                            params.optInt("percent", 50).coerceIn(1, 100)
                        } else {
                            (params.optInt("level", 128) * 100 / 255).coerceIn(1, 100)
                        }
                        val level = Math.round(percent / 100f * 255).coerceIn(1, 255)
                        android.provider.Settings.System.putInt(
                            contentResolver,
                            android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE,
                            android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                        )
                        val ok = android.provider.Settings.System.putInt(
                            contentResolver,
                            android.provider.Settings.System.SCREEN_BRIGHTNESS,
                            level
                        )
                        if (ok) {
                            result.put("success", true)
                            result.put("current", level)
                            result.put("max", 255)
                            result.put("percent", percent)
                            result.put("message", "亮度已设置为 $percent%")
                        } else {
                            result.put("success", false)
                            result.put("message", "系统拒绝写入亮度设置")
                        }
                    }
                }
                
                "screenshot" -> return captureScreenshotOnce()
                
                "toggle_wifi" -> {
                    val wifi = applicationContext.getSystemService(WIFI_SERVICE) as android.net.wifi.WifiManager
                    val currentState = try { wifi.isWifiEnabled } catch (_: Exception) { false }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val how = launchActivityResilient(
                            Intent(android.provider.Settings.ACTION_WIFI_SETTINGS),
                            "点这里打开 WiFi 设置",
                            "远程请求切换 WiFi，系统拦截了后台跳转"
                        )
                        result.put("success", how != "notification")
                        result.put("method", "settings:$how")
                        result.put("current_state", if (currentState) "enabled" else "disabled")
                        result.put("message", if (how == "notification")
                            "Android 10+ 不允许普通应用直接开关 WiFi，后台跳转也被拦，已发通知，点一下即可进 WiFi 设置页"
                        else
                            "Android 10+ 不允许普通应用直接开关 WiFi，已打开系统 WiFi 设置页。即使已授予 WiFi 控制权限，系统仍会限制 setWifiEnabled。")
                    } else {
                        @Suppress("DEPRECATION")
                        val changed = wifi.isWifiEnabled.let { wifi.setWifiEnabled(!it) }
                        result.put("success", changed)
                        result.put("current_state", if (currentState) "enabled" else "disabled")
                        result.put("message", if (changed) "WiFi 切换指令已发送" else "系统拒绝切换 WiFi")
                    }
                }
                
                "toggle_bluetooth" -> {
                    val bluetoothManager = getSystemService(BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager
                    val bluetooth = bluetoothManager?.adapter
                    if (bluetooth == null) {
                        result.put("success", false)
                        result.put("message", "设备不支持蓝牙")
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        // Android 12+ 对普通应用直接开关蓝牙限制更严；直接打开系统蓝牙页最稳定，也不依赖 BLUETOOTH_CONNECT。
                        val how = launchActivityResilient(
                            Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS),
                            "点这里打开蓝牙设置",
                            "远程请求切换蓝牙，系统拦截了后台跳转"
                        )
                        result.put("success", how != "notification")
                        result.put("method", "settings:$how")
                        result.put("current_state", if (bluetooth.isEnabled) "enabled" else "disabled")
                        result.put("message", if (how == "notification")
                            "后台跳转被系统拦截，已发通知，点一下即可进蓝牙设置页"
                        else
                            "已打开系统蓝牙设置，请在手机上点按开关。")
                    } else {
                        // Android 11 及以下使用 BLUETOOTH/BLUETOOTH_ADMIN；BLUETOOTH_CONNECT 是 Android 12+ 权限。
                        try {
                            val currentState = bluetooth.isEnabled
                            @Suppress("DEPRECATION")
                            val changed = if (currentState) bluetooth.disable() else bluetooth.enable()
                            if (changed) {
                                result.put("success", true)
                                result.put("state", if (currentState) "disabled" else "enabled")
                                result.put("message", if (currentState) "正在关闭蓝牙" else "正在开启蓝牙")
                            } else {
                                result.put("success", false)
                                result.put("limited", true)
                                result.put("current_state", if (currentState) "enabled" else "disabled")
                                result.put("message", "系统拒绝直接切换蓝牙，已为你打开蓝牙设置页。")
                                launchActivityResilient(
                                    Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS),
                                    "点这里打开蓝牙设置",
                                    "系统拒绝直接切换蓝牙"
                                )
                            }
                        } catch (e: SecurityException) {
                            result.put("success", false)
                            result.put("limited", true)
                            result.put("message", "蓝牙权限不足：${e.message}")
                        } catch (e: Exception) {
                            result.put("success", false)
                            result.put("message", "蓝牙操作失败：${e.message}")
                        }
                    }
                }
                
                "toggle_flashlight" -> {
                    val cameraManager = getSystemService(CAMERA_SERVICE) as android.hardware.camera2.CameraManager
                    val cameraIds = cameraManager.cameraIdList
                    if (cameraIds.isNotEmpty()) {
                        val cameraId = cameraIds[0]
                        try {
                            LegacyCompat.setTorchMode(cameraManager, cameraId, !torchOn)
                            torchOn = !torchOn
                            result.put("success", true)
                            result.put("state", if (torchOn) "on" else "off")
                        } catch (e: Exception) {
                            result.put("success", false)
                            result.put("message", "闪光灯操作失败: ${e.message}")
                        }
                    } else {
                        result.put("success", false)
                        result.put("message", "设备没有摄像头/闪光灯")
                    }
                }

                "screen_start" -> {
                    params.optInt("fps", 0).takeIf { it > 0 }?.let { pendingScreenFps = it.coerceIn(5, 30) }
                    params.optInt("quality", 0).takeIf { it > 0 }?.let { pendingScreenQuality = it.coerceIn(30, 90) }
                    if (isScreenCasting) {
                        result.put("success", true)
                        result.put("message", "已经在投屏中")
                    } else {
                        // 录屏授权必须由用户在自己手机上确认，不能远程代点
                        requestScreenPermissionByNotification()
                        result.put("success", true)
                        result.put("message", "已提醒设备：请在手机上点「开始投屏」并允许录屏")
                    }
                }

                "screen_stop" -> {
                    // 不管内部状态是否对得上，都真正释放一次并广播 stopped，
                    // 免得面板点「停止投屏」没反应、还得跑手机上手动点
                    val wasCasting = isScreenCasting || screenCast != null
                    stopScreenCapture("面板已停止投屏")
                    result.put("success", true)
                    result.put("message", if (wasCasting) "已停止投屏" else "当前没有在投屏，已复位状态")
                }

                "screen_tune" -> {
                    val fps = params.optInt("fps", 0).takeIf { it > 0 }
                    val quality = params.optInt("quality", 0).takeIf { it > 0 }
                    val requestKeyframe = params.optBoolean("keyframe", false)
                    val manager = screenCast
                    if (manager == null || !isScreenCasting) {
                        // 还没开始投屏也记住，等真正开播时按这个参数走
                        pendingScreenFps = fps ?: pendingScreenFps
                        pendingScreenQuality = quality ?: pendingScreenQuality
                        result.put("success", true)
                        result.put("message", "已记下投屏参数，开始投屏时生效")
                    } else {
                        manager.updateOptions(fps, quality)
                        if (requestKeyframe) manager.requestKeyframe()
                        pendingScreenFps = manager.currentFps()
                        pendingScreenQuality = manager.currentQuality()
                        result.put("success", true)
                        result.put("fps", manager.currentFps())
                        result.put("quality", manager.currentQuality())
                        result.put("frame_bytes", manager.currentFrameBytes())
                        result.put("encode_ms", manager.currentEncodeMs())
                        result.put("keyframe_requested", requestKeyframe)
                        result.put("message", "投屏参数已切换到 ${manager.currentFps()} 帧 / 画质 ${manager.currentQuality()}")
                    }
                }

                "screen_status" -> {
                    result.put("success", true)
                    result.put("casting", isScreenCasting)
                    result.put("message", if (isScreenCasting) "正在投屏" else "未投屏")
                }

                "audio_start" -> {
                    audioSelfHealUsed = false
                    startAudioStream()
                    val src = audioStream?.currentSource()
                    result.put("success", true)
                    result.put("streaming", isAudioStreaming)
                    result.put("source", src ?: "mic")
                    result.put(
                        "message",
                        when {
                            !isAudioStreaming -> "正在尝试启动声音回传"
                            src == AudioStreamManager.SOURCE_SYSTEM -> "开始内录手机声音"
                            else -> "开始回传麦克风声音"
                        }
                    )
                }

                "audio_stop" -> {
                    stopAudioStream("面板已停止声音回传")
                    result.put("success", true)
                    result.put("streaming", false)
                    result.put("message", "已停止声音回传")
                }

                "audio_status" -> {
                    result.put("success", true)
                    result.put("streaming", isAudioStreaming)
                    result.put("rate", AudioStreamManager.SAMPLE_RATE)
                    result.put(
                        "source",
                        audioStream?.currentSource() ?: if (isScreenCasting) AudioStreamManager.SOURCE_SYSTEM else AudioStreamManager.SOURCE_MIC
                    )
                    result.put("read_only", isReadOnlyMode())
                    result.put("message", if (isAudioStreaming) "正在回传声音" else "未回传声音")
                }

                "vibrate" -> {
                    val durationMs = params.optLong("duration_ms", 800L).coerceIn(50L, 10_000L)
                    val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        val vm = getSystemService(VIBRATOR_MANAGER_SERVICE) as android.os.VibratorManager
                        vm.defaultVibrator
                    } else {
                        @Suppress("DEPRECATION")
                        getSystemService(VIBRATOR_SERVICE) as android.os.Vibrator
                    }

                    if (!vibrator.hasVibrator()) {
                        result.put("success", false)
                        result.put("message", "设备不支持震动")
                    } else {
                        LegacyCompat.vibrate(vibrator, durationMs)
                        result.put("success", true)
                        result.put("duration_ms", durationMs)
                        result.put("message", "已震动 ${durationMs} 毫秒")
                    }
                }

                "wake_screen" -> {
                    val timeoutMs = params.optLong("timeout_ms", 5_000L).coerceIn(500L, 30_000L)
                    try {
                        val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
                        @Suppress("DEPRECATION")
                        val flags = android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                            android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP or
                            android.os.PowerManager.ON_AFTER_RELEASE
                        val wakeLock = pm.newWakeLock(flags, "AwAgent:wakeScreen")
                        wakeLock.acquire(timeoutMs)
                        result.put("success", true)
                        result.put("timeout_ms", timeoutMs)
                        result.put("message", "已尝试点亮屏幕；有密码时不会自动解锁")
                    } catch (e: Exception) {
                        result.put("success", false)
                        result.put("message", "点亮屏幕失败：${e.message}")
                    }
                }

                "open_url" -> {
                    val url = normalizeEndpointUrl(params.optString("url", "").trim())
                    val parsed = try {
                        android.net.Uri.parse(url)
                    } catch (_: Exception) {
                        null
                    }
                    if (parsed == null || parsed.scheme?.lowercase() !in listOf("http", "https") || parsed.host.isNullOrBlank()) {
                        result.put("success", false)
                        result.put("message", "请输入合法的 http/https 网址")
                    } else {
                        try {
                            val intent = Intent(Intent.ACTION_VIEW, parsed)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            startActivity(intent)
                            result.put("success", true)
                            result.put("url", url)
                            result.put("message", "已尝试在手机浏览器打开网址")
                        } catch (e: Exception) {
                            result.put("success", false)
                            result.put("limited", true)
                            result.put("message", "后台打开网址被系统限制：${e.message}。可先打开一次AW 被控端 App 后重试。")
                        }
                    }
                }

                "get_location" -> {
                    val fineGranted = ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION) ==
                        PackageManager.PERMISSION_GRANTED
                    val coarseGranted = ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_COARSE_LOCATION) ==
                        PackageManager.PERMISSION_GRANTED
                    if (!fineGranted && !coarseGranted) {
                        result.put("success", false)
                        result.put("limited", true)
                        result.put("need_permission", "ACCESS_FINE_LOCATION")
                        result.put("message", "缺少定位权限，请在手机 App 首页允许定位。")
                    } else {
                        val diagnostics = buildLocationDiagnostics()
                        val location = requestCurrentLocation()
                        if (location == null) {
                            val backgroundGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                                ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
                            result.put("success", false)
                            result.put("limited", true)
                            diagnostics.keys().forEach { key -> result.put(key, diagnostics.get(key)) }
                            val extra = if (!backgroundGranted && MainActivity.activeInstance == null) {
                                " 当前 App 在后台且没有“始终允许”定位，ColorOS 可能禁止后台取点；请先打开一次手机端 App，或在系统定位权限中改为“始终允许”。"
                            } else ""
                            result.put(
                                "message",
                                "暂时取不到位置。请打开系统定位开关，并在“定位服务/提高精度”中开启 WLAN 和蓝牙扫描；也可以先打开地图触发一次定位。$extra"
                            )
                        } else {
                            result.put("success", true)
                            diagnostics.keys().forEach { key -> result.put(key, diagnostics.get(key)) }
                            result.put("latitude", location.latitude)
                            result.put("longitude", location.longitude)
                            // JSONObject 没有 put(String, Float) 重载，必须转成 Double，
                            // 否则运行时会抛 NoSuchMethodError。
                            result.put("accuracy_m", location.accuracy.toDouble())
                            result.put("provider", location.provider)
                            result.put("location_time", location.time)
                            result.put("location_age_ms", System.currentTimeMillis() - location.time)
                            result.put("is_fresh", System.currentTimeMillis() - location.time < 60_000)
                            reverseGeocode(location)?.let { address ->
                                result.put("address", address)
                            }
                            val amapUrl = "https://uri.amap.com/marker?" +
                                "position=${location.longitude},${location.latitude}" +
                                "&name=${URLEncoder.encode("远程设备位置", "UTF-8")}" +
                                "&coordinate=wgs84&callnative=0&src=AwAgent"
                            result.put("map_url", amapUrl)
                            result.put(
                                "osm_url",
                                "https://www.openstreetmap.org/?mlat=${location.latitude}" +
                                    "&mlon=${location.longitude}#map=17/${location.latitude}/${location.longitude}"
                            )
                        }
                    }
                }

                "open_location_settings" -> {
                    val how = launchActivityResilient(
                        Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS),
                        "点这里打开定位设置",
                        "系统拦截了后台跳转"
                    )
                    result.put("success", how != "notification")
                    result.put("method", how)
                    result.put("message", if (how == "notification")
                        "后台跳转被系统拦截，已发通知，点一下即可进定位设置"
                    else
                        "已打开系统定位设置")
                }

                "check_update", "ota_update" -> {
                    val otaResult = startOtaUpdate(params)
                    result.put("success", otaResult.optBoolean("success", true))
                    result.put("async", otaResult.optBoolean("async", false))
                    result.put("message", otaResult.optString("message", "OTA 任务已处理"))
                    otaResult.optLong("download_id", -1L).takeIf { it >= 0 }?.let {
                        result.put("download_id", it)
                    }
                }

                "download_file" -> {
                    val url = normalizeEndpointUrl(params.optString("url", "").trim())
                    var fileName = params.optString("filename", "").trim()
                    val parsed = try { android.net.Uri.parse(url) } catch (_: Exception) { null }
                    if (parsed == null || parsed.scheme?.lowercase() !in listOf("http", "https") || parsed.host.isNullOrBlank()) {
                        result.put("success", false)
                        result.put("message", "下载地址必须是合法的 http/https URL")
                    } else {
                        if (fileName.isBlank()) {
                            fileName = parsed.lastPathSegment?.substringAfterLast('/')?.substringBefore('?')
                                ?.ifBlank { null } ?: "aw_file_${System.currentTimeMillis()}"
                        }
                        fileName = fileName.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(120)
                        val openAfter = resolveDirectOpen(params)
                        try {
                            val request = android.app.DownloadManager.Request(parsed).apply {
                                setTitle(fileName)
                                setDescription("AW 被控端下发文件")
                                setNotificationVisibility(
                                    android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                                )
                                setAllowedOverMetered(true)
                                setAllowedOverRoaming(true)
                                setDestinationInExternalPublicDir(
                                    android.os.Environment.DIRECTORY_DOWNLOADS,
                                    "AwAgent/Files/$fileName"
                                )
                            }
                            val dm = getSystemService(DOWNLOAD_SERVICE) as android.app.DownloadManager
                            val downloadId = dm.enqueue(request)
                            PushHistory.add(
                                this, "file", fileName, "Download/AwAgent/Files/$fileName",
                                PushHistory.STATUS_QUEUED, url, downloadId, openAfter
                            )
                            result.put("success", true)
                            result.put("download_id", downloadId)
                            result.put("filename", fileName)
                            result.put("message", "已加入系统下载队列，完成后保存在 Download/AwAgent/Files。" +
                                if (openAfter) "下载完成后将尝试打开。" else "")
                        } catch (e: Exception) {
                            result.put("success", false)
                            result.put("message", "创建下载任务失败：${e.message}")
                        }
                    }
                }
                
                "push_image" -> {
                    val url = normalizeEndpointUrl(params.optString("url", "").trim())
                    var fileName = params.optString("filename", "").trim()
                    val parsed = try { android.net.Uri.parse(url) } catch (_: Exception) { null }
                    if (parsed == null || parsed.scheme?.lowercase() !in listOf("http", "https") || parsed.host.isNullOrBlank()) {
                        result.put("success", false)
                        result.put("message", "图片地址必须是合法的 http/https URL")
                    } else {
                        if (fileName.isBlank()) {
                            fileName = parsed.lastPathSegment?.substringAfterLast('/')?.substringBefore('?')
                                ?.ifBlank { null } ?: "aw_image_${System.currentTimeMillis()}.jpg"
                        }
                        if (!fileName.substringAfterLast('.', "").lowercase()
                                .let { it in listOf("jpg", "jpeg", "png", "gif", "webp", "bmp") }) {
                            fileName += ".jpg"
                        }
                        fileName = fileName.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(120)
                        val directShow = resolveDirectOpen(params)
                        try {
                            val request = android.app.DownloadManager.Request(parsed).apply {
                                setTitle(fileName)
                                setDescription("AW 被控端推送图片")
                                setMimeType("image/*")
                                setNotificationVisibility(
                                    android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                                )
                                setAllowedOverMetered(true)
                                setAllowedOverRoaming(true)
                                setDestinationInExternalPublicDir(
                                    android.os.Environment.DIRECTORY_PICTURES,
                                    "AwAgent/Images/$fileName"
                                )
                            }
                            val dm = getSystemService(DOWNLOAD_SERVICE) as android.app.DownloadManager
                            val downloadId = dm.enqueue(request)
                            PushHistory.add(
                                this, "image", fileName, "Pictures/AwAgent/Images/$fileName",
                                if (directShow) PushHistory.STATUS_PREVIEW else PushHistory.STATUS_QUEUED,
                                url, downloadId, directShow
                            )
                            if (directShow) {
                                handler?.post {
                                    val activity = MainActivity.activeInstance
                                    if (activity != null && !activity.isFinishing) {
                                        activity.showImage(url, fileName)
                                    } else if (LegacyCompat.canDrawOverlays(this@ConnectionService)) {
                                        showImageOverlay(fileName, url)
                                    } else {
                                        postImagePreviewNotification(fileName, url)
                                    }
                                }
                            }
                            result.put("success", true)
                            result.put("download_id", downloadId)
                            result.put("filename", fileName)
                            result.put("message", if (directShow) {
                                "图片已保存，并正在尝试直接显示；若 App 在后台，请点击通知查看。"
                            } else {
                                "图片已加入下载队列，完成后保存到 Pictures/AwAgent/Images 目录，并可在系统通知中打开。"
                            })
                        } catch (e: Exception) {
                            result.put("success", false)
                            result.put("message", "图片下载失败：${e.message}")
                        }
                    }
                }

                "push_file" -> {
                    val url = normalizeEndpointUrl(params.optString("url", "").trim())
                    var fileName = params.optString("filename", "").trim()
                    val mediaType = params.optString("media_type", "file").lowercase()
                    val mimeType = params.optString("mime_type", "").ifBlank {
                        when (mediaType) {
                            "video" -> "video/*"
                            "text" -> "text/plain"
                            else -> "*/*"
                        }
                    }
                    val parsed = try { android.net.Uri.parse(url) } catch (_: Exception) { null }
                    if (parsed == null || parsed.scheme?.lowercase() !in listOf("http", "https") || parsed.host.isNullOrBlank()) {
                        result.put("success", false)
                        result.put("message", "文件地址必须是合法的 http/https URL")
                    } else {
                        if (fileName.isBlank()) {
                            fileName = parsed.lastPathSegment?.substringAfterLast('/')?.substringBefore('?')
                                ?.ifBlank { null } ?: "aw_file_${System.currentTimeMillis()}"
                        }
                        fileName = fileName.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(160)
                        val (destinationDir, subRel) = resolveMediaDestination(mediaType)
                        val openAfter = resolveDirectOpen(params)
                        try {
                            val request = android.app.DownloadManager.Request(parsed).apply {
                                setTitle(fileName)
                                setDescription("AW 被控端推送文件")
                                setMimeType(mimeType)
                                setNotificationVisibility(
                                    android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                                )
                                setAllowedOverMetered(true)
                                setAllowedOverRoaming(true)
                                setDestinationInExternalPublicDir(destinationDir, "$subRel/$fileName")
                            }
                            val dm = getSystemService(DOWNLOAD_SERVICE) as android.app.DownloadManager
                            val downloadId = dm.enqueue(request)
                            val destinationLabel = publicDirLabel(destinationDir)
                            PushHistory.add(
                                this, mediaType, fileName, "$destinationLabel/$subRel/$fileName",
                                if (openAfter) PushHistory.STATUS_QUEUED else PushHistory.STATUS_QUEUED,
                                url, downloadId, openAfter
                            )
                            result.put("success", true)
                            result.put("download_id", downloadId)
                            result.put("filename", "$subRel/$fileName")
                            result.put(
                                "message",
                                when (mediaType) {
                                    "video" -> "视频已加入下载队列，完成后保存到 Movies/AwAgent/Videos。" +
                                        if (openAfter) "完成后将尝试打开。" else "可在系统通知中打开。"
                                    "audio", "music" -> "音乐已加入下载队列，完成后保存到 Music/AwAgent/Music。" +
                                        if (openAfter) "完成后将尝试打开。" else "可在系统通知中打开。"
                                    else -> "文件已加入下载队列，完成后保存到 Download/AwAgent/Files。" +
                                        if (openAfter) "完成后将尝试打开。" else "可在系统通知中打开。"
                                }
                            )
                        } catch (e: Exception) {
                            result.put("success", false)
                            result.put("message", "文件下载失败：${e.message}")
                        }
                    }
                }

                "lock_screen" -> {
                    val dpm = getSystemService(DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
                    val admin = android.content.ComponentName(this, AwDeviceAdminReceiver::class.java)
                    val lockedByAdmin = try {
                        if (dpm.isAdminActive(admin)) {
                            dpm.lockNow()
                            true
                        } else {
                            false
                        }
                    } catch (_: Exception) {
                        false
                    }

                    val lockedByAccessibility = if (!lockedByAdmin && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        AwAccessibilityService.globalAction(
                            android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
                        )
                    } else {
                        false
                    }

                    if (lockedByAdmin || lockedByAccessibility) {
                        result.put("success", true)
                        result.put("method", if (lockedByAdmin) "device_admin" else "accessibility")
                        result.put("message", "已息屏/锁屏")
                    } else {
                        result.put("success", false)
                        result.put("limited", true)
                        result.put("need_permission", "DEVICE_ADMIN or ACCESSIBILITY_SERVICE")
                        result.put("message", "需要激活设备管理员，或开启无障碍服务后才能远程息屏。请在 App“特殊权限”中授权。")
                        postPermissionNotification("需要锁屏权限", "点击打开AW 被控端，授权设备管理员或无障碍服务。", "device_admin")
                    }
                }
                
                "unlock_screen" -> {
                    // 解锁有密码的设备在非 root 下不可能
                    result.put("success", false)
                    result.put("limited", true)
                    result.put("message", "解锁有密码/图案锁定的设备在非 root 情况下无法实现")
                }
                
                "bring_to_front" -> {
                    // 把被控端 App 顶到前台：桌面状态下用，起不来就发可点通知
                    val how = launchActivityResilient(
                        Intent(this, MainActivity::class.java).addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        ),
                        "点这里切回AW 被控端",
                        "后台启动被系统拦截"
                    )
                    result.put("success", how != "notification")
                    result.put("method", how)
                    result.put("message", if (how == "notification")
                        "系统拦截了后台启动，已发通知，点一下即可切回 App"
                    else
                        "已尝试把 App 拉到前台")
                }

                "go_home" -> {                    val performed = AwAccessibilityService.globalAction(
                        android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME
                    )
                    if (!performed) {
                        val intent = Intent(Intent.ACTION_MAIN).apply {
                            addCategory(Intent.CATEGORY_HOME)
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK
                        }
                        startActivity(intent)
                    }
                    result.put("success", true)
                    result.put("method", if (performed) "accessibility" else "home_intent")
                }
                
                "go_back" -> {
                    executeAccessibilityAction(
                        result,
                        android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK,
                        "返回"
                    )
                }

                "open_recents" -> {
                    executeAccessibilityAction(
                        result,
                        android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS,
                        "最近任务"
                    )
                }

                "open_notifications" -> {
                    executeAccessibilityAction(
                        result,
                        android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS,
                        "通知栏"
                    )
                }

                "open_quick_settings" -> {
                    executeAccessibilityAction(
                        result,
                        android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS,
                        "快捷设置"
                    )
                }

                "show_power_dialog" -> {
                    executeAccessibilityAction(
                        result,
                        android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_POWER_DIALOG,
                        "电源菜单"
                    )
                }
                
                "app_stop" -> {
                    val packageName = params.optString("package", "")
                    if (packageName.isNotEmpty()) {
                        try {
                            packageManager.getPackageInfo(packageName, 0)
                            val activityManager = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
                            // killBackgroundProcesses 无返回值，且只能杀后台缓存进程，不能强停前台应用
                            activityManager.killBackgroundProcesses(packageName)
                            result.put("success", true)
                            result.put("package", packageName)
                            result.put("limited", true)
                            result.put("message", "killBackgroundProcesses 只能终止后台缓存进程，无法强停前台应用。如需强停请使用 ADB: adb shell am force-stop $packageName")
                        } catch (e: PackageManager.NameNotFoundException) {
                            result.put("success", false)
                            result.put("message", "未找到应用: $packageName")
                        }
                    } else {
                        result.put("success", false)
                        result.put("message", "未指定应用包名")
                    }
                }
                
                "app_launch" -> {
                    val packageName = params.optString("package", "")
                    if (packageName.isEmpty()) {
                        result.put("success", false)
                        result.put("message", "未指定应用包名")
                    } else {
                        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
                        if (launchIntent == null) {
                            result.put("success", false)
                            result.put("message", "无法找到可启动的应用: $packageName")
                        } else {
                            launchIntent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                            // 先直接尝试。App 在前台、厂商允许后台弹出、或系统接受 Intent 时都可能成功；
                            // 不要在调用前仅凭悬浮窗开关拦截，否则会出现“之前能打开、现在被权限判断挡住”。
                            try {
                                startActivity(launchIntent)
                                result.put("success", true)
                                result.put("package", packageName)
                                result.put("message", "已发送启动指令；若手机停留在桌面，请检查 ColorOS 的“后台弹出界面”权限。")
                            } catch (e: Exception) {
                                val canOverlay = LegacyCompat.canDrawOverlays(this)
                                result.put("success", false)
                                result.put("limited", true)
                                result.put("package", packageName)
                                result.put("need_permission", if (canOverlay) "COLOROS_BACKGROUND_POPUP" else "SYSTEM_ALERT_WINDOW")
                                result.put("message", "系统拦截了启动：${e.message}。请打开手机端 App 后重试，或在 ColorOS 权限中允许“后台弹出界面”。")
                                postPermissionNotification(
                                    "需要后台启动权限",
                                    "点击打开AW 被控端；可在应用详情/权限中允许后台弹出界面。",
                                    "app_details"
                                )
                            }
                        }
                    }
                }
                
                // ===== 通知 =====
                "show_toast" -> {
                    val message = params.optString("message", "")
                    val duration = params.optString("duration", "short")
                    val toastDuration = if (duration == "long") Toast.LENGTH_LONG else Toast.LENGTH_SHORT
                    handler?.post {
                        Toast.makeText(this@ConnectionService, message, toastDuration).show()
                    }
                    result.put("success", true)
                }
                
                "show_dialog" -> {
                    val title = params.optString("title", "提示")
                    val message = params.optString("message", "")
                    val activity = MainActivity.activeInstance
                    if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
                        activity.showMessageDialog(title, message)
                        result.put("success", true)
                        result.put("method", "foreground_dialog")
                    } else {
                        val notified = postNotification(title, message, highPriority = true)
                        result.put("success", notified)
                        result.put("method", "heads_up_notification")
                        if (notified) {
                            result.put("message", "App 不在前台，已改为高优先级通知，避免后台弹窗被系统拦截或导致进程异常。")
                        } else {
                            result.put("limited", true)
                            result.put("need_permission", "POST_NOTIFICATIONS")
                            result.put("message", "通知权限未开启，且 App 不在前台，无法显示弹窗。请在手机上允许通知后重试。")
                        }
                    }
                }

                "show_notification" -> {
                    val title = params.optString("title", "通知")
                    val message = params.optString("message", "")
                    val highPriority = params.optString("priority", "high") != "low"
                    val notified = postNotification(title, message, highPriority)
                    if (notified) {
                        result.put("success", true)
                        result.put("message", "通知已发送")
                    } else {
                        result.put("success", false)
                        result.put("limited", true)
                        result.put("need_permission", "POST_NOTIFICATIONS")
                        result.put("message", "通知权限被拒绝或通知开关关闭，请在 App 权限设置中允许通知。")
                        postPermissionNotification("需要通知权限", "点击打开AW 被控端设置，允许通知后才能接收远程消息。", "app_details")
                    }
                }
                
                // ===== 音频 =====
                "play_audio", "play_audio_url" -> {
                    val rawUrl = params.optString("url", "")
                    val url = normalizeEndpointUrl(rawUrl)
                    if (url.isNotEmpty()) {
                        audioPositionMs = 0
                        startAudioPlayback(
                            url, 0,
                            params.optLong("sync_deadline_ms", 0L),
                            params.optLong("sync_sent_at_ms", 0L)
                        )
                        val audioName = url.substringBefore('?').substringAfterLast('/').ifBlank { "远程音频" }
                        PushHistory.add(
                            this, "audio", audioName, "在线播放（未保存为下载文件）",
                            PushHistory.STATUS_PLAYING, url
                        )
                        result.put("success", true)
                        result.put("message", "开始缓冲并播放: $url")
                    } else {
                        result.put("success", false)
                        result.put("message", "未指定音频URL")
                    }
                }

                "pause_audio" -> {
                    val player = mediaPlayer
                    if (player != null) {
                        try {
                            if (player.isPlaying) {
                                audioPositionMs = player.currentPosition
                                player.pause()
                            }
                            result.put("success", true)
                            result.put("position_ms", audioPositionMs)
                            result.put("message", "已暂停，可继续播放")
                        } catch (e: Exception) {
                            result.put("success", false)
                            result.put("message", "暂停失败：${e.message}")
                        }
                    } else {
                        result.put("success", false)
                        result.put("message", "当前没有可暂停的音频")
                    }
                }

                "resume_audio" -> {
                    if (mediaPlayer != null) {
                        try {
                            mediaPlayer?.start()
                            result.put("success", true)
                            result.put("position_ms", audioPositionMs)
                            result.put("message", "继续播放")
                        } catch (e: Exception) {
                            result.put("success", false)
                            result.put("message", "继续播放失败：${e.message}")
                        }
                    } else if (lastAudioUrl.isNotEmpty()) {
                        startAudioPlayback(lastAudioUrl, audioPositionMs)
                        result.put("success", true)
                        result.put("position_ms", audioPositionMs)
                        result.put("message", "已从 ${audioPositionMs / 1000} 秒处恢复播放")
                    } else {
                        result.put("success", false)
                        result.put("message", "没有可继续的音频，请先播放")
                    }
                }

                "stop_audio" -> {
                    audioScheduleHandler?.removeCallbacksAndMessages(null)
                    pendingStartRunnable = null
                    try {
                        mediaPlayer?.let {
                            try { audioPositionMs = it.currentPosition } catch (_: Exception) {}
                            try { it.stop() } catch (_: Exception) {}
                            it.release()
                        }
                    } catch (_: Exception) {
                    }
                    mediaPlayer = null
                    result.put("success", true)
                    result.put("position_ms", audioPositionMs)
                    result.put("message", "已停止；点击“继续播放”可从 ${audioPositionMs / 1000} 秒处恢复")
                }

                "set_ringer_mode" -> {
                    val mode = params.optString("mode", "normal")
                    val audioManager = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
                    val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                        !notificationManager.isNotificationPolicyAccessGranted) {
                        result.put("success", false)
                        result.put("limited", true)
                        result.put("need_permission", "ACCESS_NOTIFICATION_POLICY")
                        result.put("message", "设置静音/振动需要“勿扰/通知策略”权限，请在 App 特殊权限中授权。")
                        postPermissionNotification("需要勿扰权限", "点击打开AW 被控端，授权通知策略后可远程静音。", "dnd")
                    } else {
                        audioManager.ringerMode = when (mode) {
                            "silent" -> android.media.AudioManager.RINGER_MODE_SILENT
                            "vibrate" -> android.media.AudioManager.RINGER_MODE_VIBRATE
                            else -> android.media.AudioManager.RINGER_MODE_NORMAL
                        }
                        result.put("success", true)
                        result.put("mode", mode)
                        result.put("message", when (mode) {
                            "silent" -> "已设为静音"
                            "vibrate" -> "已设为振动"
                            else -> "已恢复响铃"
                        })
                    }
                }
                
                "set_ringer_volume" -> {
                    val level = params.optInt("level", 5)
                    val audioManager = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
                    audioManager.setStreamVolume(
                        android.media.AudioManager.STREAM_RING,
                        level,
                        android.media.AudioManager.FLAG_SHOW_UI
                    )
                    result.put("success", true)
                    result.put("level", level)
                }
                
                // ===== 信息查询 =====
                "get_battery" -> {
                    val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                    val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) ?: 0
                    val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
                    val percentage = (level * 100 / scale.toFloat()).toInt()
                    val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                    val statusStr = when (status) {
                        BatteryManager.BATTERY_STATUS_CHARGING -> "充电中"
                        BatteryManager.BATTERY_STATUS_FULL -> "已满"
                        BatteryManager.BATTERY_STATUS_DISCHARGING -> "放电中"
                        BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "未充电"
                        else -> "未知"
                    }
                    
                    currentBattery = percentage
                    result.put("battery", percentage)
                    result.put("status", statusStr)
                    val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
                    result.put("plugged", plugged != 0)
                }
                
                "get_storage" -> {
                    val path = android.os.Environment.getDataDirectory()
                    val stat = android.os.StatFs(path.path)
                    val totalBytes = stat.totalBytes
                    val availableBytes = stat.availableBytes
                    val usedBytes = totalBytes - availableBytes
                    
                    currentStorage = formatStorage(usedBytes) + " / " + formatStorage(totalBytes)
                    
                    result.put("total", totalBytes)
                    result.put("used", usedBytes)
                    result.put("available", availableBytes)
                    result.put("total_formatted", formatStorage(totalBytes))
                    result.put("used_formatted", formatStorage(usedBytes))
                    result.put("available_formatted", formatStorage(availableBytes))
                    result.put("percent_used", if (totalBytes > 0) usedBytes * 100 / totalBytes else 0)
                }
                
                "get_network" -> {
                    val networkInfo = buildNetworkInfo()
                    val keys = networkInfo.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        result.put(key, networkInfo.get(key))
                    }
                }
                
                "get_keepalive_status" -> {
                    val ka = KeepAliveHelper.status(this)
                    result.put("success", true)
                    result.put("connected", ka.connected)
                    result.put("auto_connect", ka.autoConnect)
                    result.put("auto_reconnect", ka.autoReconnect)
                    result.put("resume_wanted", ka.resumeWanted)
                    result.put("notifications_enabled", ka.notifications)
                    result.put("battery_optimization_ignored", ka.batteryWhitelisted)
                    result.put("manufacturer_key", KeepAliveHelper.manufacturerKey())
                    result.put("manufacturer_name", KeepAliveHelper.manufacturerName())
                    result.put("guide", KeepAliveHelper.guideText())
                }

                "get_device_info" -> {
                    result.put("device_name", deviceName)
                    result.put("app_version", appVersion)
                    result.put("battery_optimization_ignored", batteryOptimizationIgnored)
                    result.put("notifications_enabled", LegacyCompat.areNotificationsEnabled(this))
                    result.put("auto_connect_on_start", getSharedPreferences("config", MODE_PRIVATE).getBoolean("auto_connect_on_start", true))
                    result.put("auto_reconnect", getSharedPreferences("config", MODE_PRIVATE).getBoolean("auto_reconnect", true))
                    result.put("resume_on_start", getSharedPreferences("config", MODE_PRIVATE).getBoolean("resume_on_start", true))
                    result.put("rom_type", KeepAliveHelper.manufacturerKey())
                    result.put("rom_name", KeepAliveHelper.manufacturerName())
                    result.put("model", android.os.Build.MODEL)
                    result.put("brand", android.os.Build.BRAND)
                    result.put("manufacturer", android.os.Build.MANUFACTURER)
                    result.put("product", android.os.Build.PRODUCT)
                    result.put("android_version", android.os.Build.VERSION.RELEASE)
                    result.put("api_level", android.os.Build.VERSION.SDK_INT)
                    result.put("hardware", android.os.Build.HARDWARE)
                    @Suppress("DEPRECATION")
                    result.put("serial", android.os.Build.SERIAL)
                    result.put("screen_resolution", getScreenResolution())
                    val realMetrics = realScreenMetrics()
                    result.put("screen_width", realMetrics.widthPixels)
                    result.put("screen_height", realMetrics.heightPixels)
                    result.put("density_dpi", realMetrics.densityDpi)
                    result.put("rotation", currentRotation())
                    result.put("cpu_abi", android.os.Build.SUPPORTED_ABIS.firstOrNull().orEmpty())
                    result.put("total_memory", formatStorage(getTotalMemory()))
                }
                
                "get_installed_apps" -> {
                    val apps = packageManager.getInstalledPackages(0)
                    val appList = org.json.JSONArray()
                    apps.forEach { pkg ->
                        val appObj = JSONObject().apply {
                            put("package", pkg.packageName)
                            put("name", pkg.applicationInfo.loadLabel(packageManager).toString())
                            put("version", pkg.versionName ?: "")
                            put("system", if ((pkg.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0) "是" else "否")
                            put("launchable", packageManager.getLaunchIntentForPackage(pkg.packageName) != null)
                        }
                        appList.put(appObj)
                    }
                    result.put("success", true)
                    result.put("count", apps.size)
                    result.put("apps", appList)
                }
                
                // ===== 远程手势 / 文字输入 / 剪贴板（远控输入插件） =====
                "touch_gesture" -> {
                    if (!AwAccessibilityService.isGestureSupported()) {
                        result.put("success", false)
                        result.put("limited", true)
                        result.put("need_permission", "ACCESSIBILITY_SERVICE")
                        result.put("message", "手势注入需要 Android 7.0 及以上，且开启无障碍服务。")
                    } else if (!AwAccessibilityService.isReady()) {
                        result.put("success", false)
                        result.put("limited", true)
                        result.put("need_permission", "ACCESSIBILITY_SERVICE")
                        result.put("message", "需要先开启无障碍服务才能远程点按滑动。")
                        postPermissionNotification(
                            "需要无障碍权限",
                            "点击打开AW 被控端，开启无障碍服务后可远程控制屏幕。",
                            "accessibility"
                        )
                    } else if (!isScreenCasting) {
                        // 手势是看着画面点坐标的：投屏已停止时不再注入，避免盲点
                        result.put("success", false)
                        result.put("limited", true)
                        result.put("message", "投屏已停止，无法进行手势控制；请先在面板请求投屏。")
                    } else {
                        val action = params.optString("action", "tap")
                        val start = normalizedToPixels(
                            params.optDouble("nx", -1.0),
                            params.optDouble("ny", -1.0)
                        )
                        var error: String? = null
                        var ok = false

                        if (start == null) {
                            error = "缺少合法的归一化坐标 nx/ny（0~1）"
                        } else if (action == "swipe") {
                            val end = normalizedToPixels(
                                params.optDouble("nx2", -1.0),
                                params.optDouble("ny2", -1.0)
                            )
                            if (end == null) {
                                error = "滑动缺少终点 nx2/ny2"
                            } else {
                                val duration = params.optLong("duration_ms", 280L)
                                ok = AwAccessibilityService.swipe(
                                    start.first.toFloat(), start.second.toFloat(),
                                    end.first.toFloat(), end.second.toFloat(),
                                    duration.coerceAtLeast(1L)
                                )
                            }
                        } else {
                            ok = AwAccessibilityService.tap(
                                start.first.toFloat(), start.second.toFloat(),
                                longPress = action == "long_press"
                            )
                        }

                        result.put("success", ok)
                        when {
                            error != null -> result.put("message", error)
                            ok -> result.put("message", "手势已下发")
                            else -> result.put("message", "手势未被系统受理，请确认无障碍服务仍在运行。")
                        }
                    }
                }

                "input_text" -> {
                    val text = params.optString("text", "")
                    if (text.isEmpty()) {
                        result.put("success", false)
                        result.put("message", "未指定要输入的文本")
                    } else if (!AwAccessibilityService.isReady()) {
                        result.put("success", false)
                        result.put("limited", true)
                        result.put("need_permission", "ACCESSIBILITY_SERVICE")
                        result.put("message", "需要开启无障碍服务才能远程输入文字。")
                        postPermissionNotification(
                            "需要无障碍权限",
                            "点击打开AW 被控端，开启无障碍服务后可远程输入。",
                            "accessibility"
                        )
                    } else {
                        when (val mode = AwAccessibilityService.inputText(text)) {
                            "set_text" -> {
                                result.put("success", true)
                                result.put("method", "set_text")
                                result.put("message", "已写入当前输入框")
                            }
                            "pasted" -> {
                                result.put("success", true)
                                result.put("method", "paste")
                                result.put("message", "直接写入失败，已通过剪贴板粘贴")
                            }
                            "no_focus" -> {
                                result.put("success", false)
                                result.put("limited", true)
                                result.put("message", "手机上没有聚焦的输入框，请先在被控机点一下输入框再发送。")
                            }
                            else -> {
                                result.put("success", false)
                                result.put("message", "文本输入失败（$mode），可改用剪贴板同步后手动粘贴。")
                            }
                        }
                    }
                }

                "clipboard_set" -> {
                    val text = params.optString("text", "")
                    val ok = AwAccessibilityService.setClipboard(text)
                    if (ok) {
                        // 仅保存在本机，供设置页查看同步历史；不写操作审计日志。
                        ClipboardHistoryStore.add(this, text)
                    }
                    result.put("success", ok)
                    result.put("message", if (ok) "已写入手机剪贴板" else "写入剪贴板失败")
                }

                "clipboard_get" -> {
                    if (!AwAccessibilityService.isReady()) {
                        result.put("success", false)
                        result.put("limited", true)
                        result.put("need_permission", "ACCESSIBILITY_SERVICE")
                        result.put("message", "读取剪贴板建议开启无障碍服务；Android 10 以上后台读取可能被系统拦截。")
                    } else {
                        val text = AwAccessibilityService.getClipboard()
                        result.put("success", true)
                        result.put("text", text ?: "")
                        if (text.isNullOrEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            result.put("limited", true)
                            result.put(
                                "message",
                                "读到空内容：Android 10 以上禁止后台读取剪贴板，可在手机前台时重试，或改用“写入剪贴板”。"
                            )
                        }
                    }
                }

                else -> {
                    result.put("success", false)
                    result.put("message", "未知命令: $commandName")
                }
            }
        } catch (e: Throwable) {
            result.put("success", false)
            result.put("error", e.message ?: e.javaClass.simpleName)
            result.put("message", "命令执行异常：${e.message ?: e.javaClass.simpleName}")
            Log.e(TAG, "Command error", e)
        }
        
        return result
    }

    private fun executeAccessibilityAction(
        result: JSONObject,
        action: Int,
        actionName: String
    ) {
        val performed = AwAccessibilityService.globalAction(action)
        if (performed) {
            result.put("success", true)
            result.put("method", "accessibility")
            result.put("message", "${actionName}操作已执行")
        } else {
            result.put("success", false)
            result.put("limited", true)
            result.put("need_permission", "ACCESSIBILITY_SERVICE")
            result.put("message", "需要开启无障碍服务才能执行“${actionName}”。请在 App“特殊权限”中开启无障碍服务。")
            postPermissionNotification(
                "需要无障碍权限",
                "点击打开AW 被控端，开启无障碍服务后可使用远程系统操作。",
                "accessibility"
            )
        }
    }

    @Suppress("UNUSED_PARAMETER")
    private fun startAudioPlayback(
        url: String,
        positionMs: Int,
        syncDeadlineMs: Long = 0L,
        syncSentAtMs: Long = 0L
    ) {
        // 面板给的是“发送时刻 + 统一开始时刻”，两者相减与手机时钟无关
        val deadlineElapsed = resolveDeadlineElapsed(syncDeadlineMs)
        if (deadlineElapsed > 0L) {
            // 多台同步播放：先下载到本地缓存再统一到点起播，避免各机缓冲耗时不同
            preloadAudioThenPlay(url, positionMs, deadlineElapsed)
        } else {
            playAudioSource(url, null, positionMs, 0L, syncRequested = false)
        }
    }

    /**
     * 把面板给的“统一开始时刻”（电脑时钟的 epoch 毫秒）换算成这台手机的 elapsedRealtime 时间点。
     * 依赖 ping/pong 估出的时钟偏差，这样命令早到/晚到都不会影响起播时刻。
     */
    private fun resolveDeadlineElapsed(deadlineMs: Long): Long {
        if (deadlineMs <= 0L || !clockOffsetReady) return 0L
        val remain = deadlineMs - (System.currentTimeMillis() + serverClockOffsetMs)
        if (remain <= 0L) return 0L
        return android.os.SystemClock.elapsedRealtime() + remain
    }

    private fun preloadAudioThenPlay(url: String, positionMs: Int, deadlineElapsed: Long) {
        Thread {
            val fileName = "sync_${url.hashCode()}.mp3"
            val target = java.io.File(cacheDir, fileName)
            var ok: Boolean
            try {
                val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 15000
                conn.readTimeout = 30000
                conn.inputStream.use { input ->
                    java.io.FileOutputStream(target).use { out -> input.copyTo(out) }
                }
                ok = target.length() > 0
            } catch (e: Exception) {
                Log.e(TAG, "audio preload failed: $url", e)
                ok = false
            }
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            handler.post {
                if (ok) {
                    playAudioSource(url, target, positionMs, deadlineElapsed, syncRequested = true)
                } else {
                    try { target.delete() } catch (_: Exception) {}
                    playAudioSource(url, null, positionMs, 0L, syncRequested = false)
                }
            }
        }.start()
    }

    private fun playAudioSource(
        url: String,
        localFile: java.io.File?,
        positionMs: Int,
        deadlineElapsed: Long,
        syncRequested: Boolean
    ) {
        try { mediaPlayer?.release() } catch (_: Exception) {}
        mediaPlayer = null
        lastAudioUrl = url
        audioPositionMs = positionMs.coerceAtLeast(0)
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        audioScheduleHandler?.removeCallbacksAndMessages(null)
        audioScheduleHandler = handler
        pendingStartRunnable = null

        val player = android.media.MediaPlayer()
        try {
            if (localFile != null) player.setDataSource(localFile.absolutePath) else player.setDataSource(url)
        } catch (e: Exception) {
            Log.e(TAG, "audio setDataSource failed: $url", e)
            try { player.release() } catch (_: Exception) {}
            PushHistory.add(
                this, "audio",
                url.substringBefore('?').substringAfterLast('/').ifBlank { "远程音频" },
                "播放失败（地址无法打开）", PushHistory.STATUS_PLAY_FAILED, url
            )
            sendOtaNotice("音频地址无法打开：${e.message}")
            return
        }

        player.setAudioAttributes(
            android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
        )
        player.setOnPreparedListener { mp ->
            if (audioPositionMs > 0) {
                mp.seekTo(audioPositionMs)
            }
            val remain = if (deadlineElapsed > 0L) deadlineElapsed - android.os.SystemClock.elapsedRealtime() else 0L
            if (remain > 0L) {
                // 同步播放：提前 PREROLL 毫秒静音起播（吃掉各机启动延迟差异），到点再统一出声
                val preroll = if (remain > SYNC_PREROLL_MS + 250L) SYNC_PREROLL_MS else 0L
                val expectedAt = deadlineElapsed
                Log.i(TAG, "SYNC prepared: remain=$remain preroll=$preroll url=$url")
                try { mp.setVolume(0f, 0f) } catch (_: Exception) {}
                if (preroll > 0L) {
                    handler.postDelayed({
                        if (mediaPlayer !== mp) return@postDelayed
                        try {
                            mp.start()
                            Log.i(TAG, "SYNC preroll start at ${android.os.SystemClock.elapsedRealtime() - expectedAt}ms from deadline")
                        } catch (e: Exception) { Log.e(TAG, "audio preroll start failed", e) }
                    }, remain - preroll)
                } else {
                    try { mp.start() } catch (e: Exception) { Log.e(TAG, "audio muted start failed", e) }
                }
                handler.postDelayed({
                    if (mediaPlayer !== mp) return@postDelayed
                    try {
                        mp.setVolume(1f, 1f)
                        Log.i(TAG, "SYNC unmute at ${android.os.SystemClock.elapsedRealtime() - expectedAt}ms from deadline")
                        sendOtaNotice("开始播放远程音频")
                    } catch (e: Exception) {
                        Log.e(TAG, "audio synced unlock failed", e)
                    }
                }, remain)
            } else {
                if (syncRequested) {
                    Log.w(TAG, "audio sync missed deadline, start immediately")
                }
                mp.start()
                sendOtaNotice("开始播放远程音频")
            }
        }
        player.setOnCompletionListener {
            PushHistory.add(
                this, "audio", lastAudioUrl.substringAfterLast('/').ifBlank { "远程音频" },
                "播放完成", PushHistory.STATUS_PLAYED, lastAudioUrl
            )
        }
        player.setOnErrorListener { mp, what, extra ->
            Log.e(TAG, "audio play error what=$what extra=$extra url=$url")
            try { mp.release() } catch (_: Exception) {}
            mediaPlayer = null
            val reason = when (what) {
                android.media.MediaPlayer.MEDIA_ERROR_UNKNOWN -> "格式不支持或地址无法访问"
                android.media.MediaPlayer.MEDIA_ERROR_SERVER_DIED -> "播放器异常"
                else -> "错误码 $what/$extra"
            }
            PushHistory.add(
                this, "audio",
                url.substringBefore('?').substringAfterLast('/').ifBlank { "远程音频" },
                "播放失败（$reason）", PushHistory.STATUS_PLAY_FAILED, url
            )
            sendOtaNotice("音频播放失败：$reason")
            true
        }

        mediaPlayer = player
        try {
            player.prepareAsync()
        } catch (e: Exception) {
            Log.e(TAG, "audio prepareAsync failed", e)
            try { player.release() } catch (_: Exception) {}
            mediaPlayer = null
            sendOtaNotice("音频准备失败：${e.message}")
        }
    }

    /**
     * 面板有时会把 127.0.0.1 的地址带下来，手机上那是手机自己。
     * 这里统一替换成 App 当前配置的服务器地址。
     */
    private fun normalizeEndpointUrl(raw: String): String {
        val url = raw.trim()
        if (url.isEmpty() || serverUrl.isBlank()) return url
        if (!LOOPBACK_URL_PREFIX.containsMatchIn(url)) return url
        return try {
            val endpoint = ServerConfig.parse(serverUrl)
            if (endpoint.host.startsWith("127.") || endpoint.host.equals("localhost", true) ||
                endpoint.host == "0.0.0.0"
            ) {
                url
            } else {
                val scheme = if (url.startsWith("https", ignoreCase = true)) "https" else "http"
                LOOPBACK_URL_PREFIX.replace(url, "$scheme://${endpoint.host}:${endpoint.port}")
            }
        } catch (_: Exception) {
            url
        }
    }

    @Suppress("DEPRECATION")
    private fun postPermissionNotification(title: String, message: String, permissionType: String) {
        try {
            val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val channelId = "permission_requests"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    channelId,
                    "权限申请提醒",
                    NotificationManager.IMPORTANCE_HIGH
                )
                notificationManager.createNotificationChannel(channel)
            }

            val openIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_PERMISSION_TYPE, permissionType)
            }
            val pendingIntent = PendingIntent.getActivity(
                this,
                permissionType.hashCode(),
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = LegacyCompat.notificationBuilder(this, channelId)
                .setContentTitle(title)
                .setContentText(message)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setPriority(Notification.PRIORITY_HIGH)
                .build()

            notificationManager.notify(20000 + permissionType.hashCode() % 1000, notification)
        } catch (_: Exception) {
        }
    }

    @Suppress("DEPRECATION")
    private fun postNotification(title: String, message: String, highPriority: Boolean): Boolean {
        return try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (!LegacyCompat.areNotificationsEnabled(this)) return false

            val channelId = if (highPriority) "aw_messages_high" else "aw_messages"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val importance = if (highPriority) {
                    NotificationManager.IMPORTANCE_HIGH
                } else {
                    NotificationManager.IMPORTANCE_DEFAULT
                }
                val channel = NotificationChannel(channelId, "远程消息", importance).apply {
                    enableVibration(true)
                    enableLights(true)
                }
                nm.createNotificationChannel(channel)
            }

            val openIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                this,
                title.hashCode(),
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = LegacyCompat.notificationBuilder(this, channelId)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(Notification.BigTextStyle().bigText(message))
                .setSmallIcon(R.drawable.ic_notification)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setPriority(if (highPriority) Notification.PRIORITY_HIGH else Notification.PRIORITY_DEFAULT)
                .build()

            nm.notify(30000 + (System.currentTimeMillis() % 1000).toInt(), notification)
            true
        } catch (_: SecurityException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun currentVersionCode(): Long {
        return try {
            val info = packageManager.getPackageInfo(packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
            else @Suppress("DEPRECATION") info.versionCode.toLong()
        } catch (_: Exception) {
            0L
        }
    }

    private fun startOtaUpdate(params: JSONObject): JSONObject {
        val directUrl = params.optString("url", "").trim()
        if (directUrl.isNotBlank()) {
            val downloadId = enqueueApkDownload(directUrl, params.optString("filename", "aw-agent-update.apk"))
            return JSONObject().apply {
                put("success", downloadId >= 0)
                put("download_id", downloadId)
                put("message", if (downloadId >= 0) "APK 已开始下载，完成后将弹出安装界面" else "下载任务创建失败")
            }
        }

        val base = try {
            ServerConfig.panelUrl(serverUrl)
        } catch (e: Exception) {
            return JSONObject().apply {
                put("success", false)
                put("message", "服务器地址无效：${e.message}")
            }
        }
        val deviceId = URLEncoder.encode(currentDeviceId, "UTF-8")
        val url = "$base/api/ota/latest?version_code=${currentVersionCode()}&device_id=$deviceId"

        Thread {
            try {
                val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 12000
                    requestMethod = "GET"
                }
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val manifest = JSONObject(text)
                if (!manifest.optBoolean("available", false)) {
                    sendOtaNotice("当前已是最新版本")
                    return@Thread
                }
                val path = manifest.optString("download_url", "")
                if (path.isBlank()) {
                    sendOtaNotice("服务器未提供 APK 下载地址")
                    return@Thread
                }
                val apkUrl = if (path.startsWith("http", true)) path else base + path
                val versionName = manifest.optString("version_name", "update")
                val downloadId = enqueueApkDownload(apkUrl, "aw-agent-$versionName.apk")
                sendOtaNotice(
                    if (downloadId >= 0) "发现新版本 $versionName，已开始下载"
                    else "发现新版本，但下载任务创建失败"
                )
            } catch (e: Exception) {
                Log.e(TAG, "OTA check failed", e)
                sendOtaNotice("检查更新失败：${e.message}")
            }
        }.start()

        return JSONObject().apply {
            put("success", true)
            put("async", true)
            put("message", "正在检查更新，结果会显示在手机通知/日志中")
        }
    }

    private fun sendOtaNotice(message: String) {
        handler?.post {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
        Log.i(TAG, "OTA: $message")
    }

    /**
     * 按媒体类型解析公共存储落点：(系统公共目录常量, AwAgent/分类子目录)。
     * 图片进 Pictures、视频进 Movies、音乐进 Music，其余通用文件进 Download。
     */
    private fun resolveMediaDestination(mediaType: String): Pair<String, String> {
        return when (mediaType.lowercase(Locale.getDefault())) {
            "image" -> android.os.Environment.DIRECTORY_PICTURES to "AwAgent/Images"
            "video" -> android.os.Environment.DIRECTORY_MOVIES to "AwAgent/Videos"
            "audio", "music" -> android.os.Environment.DIRECTORY_MUSIC to "AwAgent/Music"
            else -> android.os.Environment.DIRECTORY_DOWNLOADS to "AwAgent/Files"
        }
    }

    /** 系统公共目录 → 历史记录里的展示标签。 */
    private fun publicDirLabel(dir: String): String = when (dir) {
        android.os.Environment.DIRECTORY_MOVIES -> "Movies"
        android.os.Environment.DIRECTORY_PICTURES -> "Pictures"
        android.os.Environment.DIRECTORY_MUSIC -> "Music"
        else -> "Download"
    }

    private fun enqueueApkDownload(url: String, filename: String): Long {
        return try {
            val parsed = android.net.Uri.parse(url)
            val safeName = filename.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "aw-agent-update.apk" }
            val updateDir = java.io.File(getExternalFilesDir(null), "updates").apply { mkdirs() }
            val target = java.io.File(updateDir, safeName)
            if (target.exists()) target.delete()

            val request = android.app.DownloadManager.Request(parsed).apply {
                setTitle(safeName)
                setDescription("AW 被控端 OTA 更新包")
                setMimeType("application/vnd.android.package-archive")
                setNotificationVisibility(android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setAllowedOverMetered(true)
                setAllowedOverRoaming(true)
                setDestinationUri(android.net.Uri.fromFile(target))
            }
            val dm = getSystemService(DOWNLOAD_SERVICE) as android.app.DownloadManager
            val id = dm.enqueue(request)
            getSharedPreferences("config", MODE_PRIVATE).edit()
                .putLong("ota_download_id", id)
                .putString("ota_path", target.absolutePath)
                .apply()
            id
        } catch (e: Exception) {
            Log.e(TAG, "enqueue APK download failed", e)
            -1L
        }
    }

    private fun installPendingOta() {
        try {
            val path = getSharedPreferences("config", MODE_PRIVATE)
                .getString("ota_path", "") ?: ""
            val file = java.io.File(path)
            if (!file.exists() || file.length() < 1024) {
                sendOtaNotice("APK 下载完成但文件不存在或不完整")
                return
            }

            val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                androidx.core.content.FileProvider.getUriForFile(
                    this,
                    "$packageName.fileprovider",
                    file
                )
            } else {
                android.net.Uri.fromFile(file)
            }
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "install OTA failed", e)
            sendOtaNotice("无法打开安装界面：${e.message}")
        }
    }

    private fun registerDownloadReceiver() {
        if (downloadReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != android.app.DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
                val downloadId = intent.getLongExtra(
                    android.app.DownloadManager.EXTRA_DOWNLOAD_ID, -1L
                )
                if (downloadId >= 0) handleDownloadComplete(downloadId)
            }
        }
        ContextCompat.registerReceiver(
            this,
            receiver,
            IntentFilter(android.app.DownloadManager.ACTION_DOWNLOAD_COMPLETE),
            ContextCompat.RECEIVER_EXPORTED
        )
        downloadReceiver = receiver
    }

    private fun handleDownloadComplete(downloadId: Long) {
        val otaId = getSharedPreferences("config", MODE_PRIVATE)
            .getLong("ota_download_id", -1L)
        if (downloadId == otaId) {
            installPendingOta()
            return
        }

        try {
            val dm = getSystemService(DOWNLOAD_SERVICE) as android.app.DownloadManager
            var success = false
            var localUri: android.net.Uri? = null

            dm.query(android.app.DownloadManager.Query().setFilterById(downloadId))?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val statusIndex = cursor.getColumnIndex(android.app.DownloadManager.COLUMN_STATUS)
                    val uriIndex = cursor.getColumnIndex(android.app.DownloadManager.COLUMN_LOCAL_URI)
                    val status = if (statusIndex >= 0) cursor.getInt(statusIndex) else -1
                    success = status == android.app.DownloadManager.STATUS_SUCCESSFUL
                    if (uriIndex >= 0) cursor.getString(uriIndex)?.let { localUri = android.net.Uri.parse(it) }
                }
            }

            if (success) {
                PushHistory.updateStatusByDownloadId(
                    this, downloadId, PushHistory.STATUS_SUCCESS,
                    localUri?.toString()
                )
                if (PushHistory.shouldOpenAfterComplete(this, downloadId)) {
                    openDownloadedUri(
                        localUri ?: dm.getUriForDownloadedFile(downloadId),
                        dm.getMimeTypeForDownloadedFile(downloadId)
                    )
                }
            } else {
                PushHistory.updateStatusByDownloadId(this, downloadId, PushHistory.STATUS_FAILED)
            }
        } catch (e: Exception) {
            Log.w(TAG, "处理下载完成事件失败: ${e.message}")
        }
    }

    private fun openDownloadedUri(uri: android.net.Uri?, mimeType: String?) {
        if (uri == null) return
        val fileName = android.net.Uri.decode(uri.lastPathSegment ?: "")
        if (OpenFileCompat.tryOpen(this, uri, fileName, mimeType)) return

        // Android 10+ 限制后台启动界面，退化成一条"点一下播放"的通知
        postPlayableNotification(fileName, uri, mimeType)
    }

    /** 下载完成后无法直接打开时，发一条带播放动作的通知，点通知就直接播放。 */
    private fun postPlayableNotification(fileName: String, uri: android.net.Uri, mimeType: String?) {
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (!LegacyCompat.areNotificationsEnabled(this)) return

            val channelId = "aw_messages"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(channelId, "远程消息", NotificationManager.IMPORTANCE_HIGH).apply {
                        enableVibration(true)
                        enableLights(true)
                    }
                )
            }

            val target = OpenFileCompat.resolve(this, uri)
            val playMime = mimeType?.takeIf { it.isNotBlank() && it != "*/*" }
                ?: OpenFileCompat.guessMime(fileName)
            val playIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(target, playMime ?: "*/*")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val contentIntent = PendingIntent.getActivity(
                this,
                fileName.hashCode(),
                playIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = LegacyCompat.notificationBuilder(this, channelId)
                .setContentTitle("文件下载完成")
                .setContentText("$fileName\n点一下直接打开播放")
                .setStyle(android.app.Notification.BigTextStyle().bigText("$fileName\n点一下直接打开播放"))
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentIntent(contentIntent)
                .setAutoCancel(true)
                .build()
            nm.notify(fileName.hashCode(), notification)
        } catch (e: Exception) {
            Log.w(TAG, "播放通知发送失败: ${e.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun postImagePreviewNotification(fileName: String, url: String) {
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (!LegacyCompat.areNotificationsEnabled(this)) return
            val channelId = "aw_image_preview"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    channelId,
                    "远程图片显示",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    enableVibration(true)
                    enableLights(true)
                }
                nm.createNotificationChannel(channel)
            }

            val openIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_PREVIEW_IMAGE_URL, url)
                putExtra(MainActivity.EXTRA_PREVIEW_IMAGE_NAME, fileName)
            }
            val pendingIntent = PendingIntent.getActivity(
                this,
                url.hashCode(),
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = LegacyCompat.notificationBuilder(this, channelId)
                .setContentTitle("远程图片：$fileName")
                .setContentText("点击直接查看")
                .setSmallIcon(R.drawable.ic_notification)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setPriority(Notification.PRIORITY_HIGH)
                .build()
            nm.notify(40000 + (System.currentTimeMillis() % 1000).toInt(), notification)
        } catch (_: Exception) {
        }
    }

    private fun showImageOverlay(fileName: String, url: String) {
        Thread {
            val bitmap = try {
                loadSampledBitmap(url, 1280)
            } catch (_: Exception) {
                null
            }
            handler?.post {
                if (bitmap == null) {
                    postImagePreviewNotification(fileName, url)
                    return@post
                }
                try {
                    removeImageOverlay()
                    val density = resources.displayMetrics.density
                    val pad = (12 * density).toInt()
                    val width = (resources.displayMetrics.widthPixels * 0.92f).toInt()
                    val maxImageHeight = (resources.displayMetrics.heightPixels * 0.72f).toInt()

                    val title = android.widget.TextView(this).apply {
                        text = "远程图片：$fileName"
                        setTextColor(0xFFF1F5F9.toInt())
                        textSize = 14f
                        setPadding(pad, pad, pad, pad / 2)
                    }
                    val image = android.widget.ImageView(this).apply {
                        setImageBitmap(bitmap)
                        scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                        adjustViewBounds = true
                        maxHeight = maxImageHeight
                        setPadding(pad, 0, pad, pad / 2)
                    }
                    val close = android.widget.Button(this).apply {
                        text = "关闭"
                        setOnClickListener { removeImageOverlay() }
                    }
                    val box = android.widget.LinearLayout(this).apply {
                        orientation = android.widget.LinearLayout.VERTICAL
                        setBackgroundColor(0xF20F172A.toInt())
                        setPadding(0, 0, 0, pad)
                        addView(title)
                        addView(image)
                        addView(close)
                    }

                    val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    } else {
                        @Suppress("DEPRECATION")
                        WindowManager.LayoutParams.TYPE_PHONE
                    }
                    val params = WindowManager.LayoutParams(
                        width,
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        type,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        android.graphics.PixelFormat.TRANSLUCENT
                    ).apply {
                        gravity = Gravity.CENTER
                    }
                    val wm = getSystemService(WINDOW_SERVICE) as WindowManager
                    wm.addView(box, params)
                    imageOverlayView = box
                    handler?.postDelayed({ removeImageOverlay() }, 120_000L)
                } catch (_: Exception) {
                    removeImageOverlay()
                    postImagePreviewNotification(fileName, url)
                }
            }
        }.start()
    }

    private fun removeImageOverlay() {
        val view = imageOverlayView ?: return
        imageOverlayView = null
        try {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            wm.removeView(view)
        } catch (_: Exception) {
        }
    }

    private fun loadSampledBitmap(url: String, maxEdge: Int): android.graphics.Bitmap? {
        fun openStream(): java.io.InputStream {
            val connection = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 20000
            }
            return connection.inputStream
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        openStream().use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        var largest = maxOf(bounds.outWidth, bounds.outHeight)
        while (largest / sample > maxEdge * 2) sample *= 2

        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        return openStream().use { BitmapFactory.decodeStream(it, null, options) }
    }

    private fun buildLocationDiagnostics(): JSONObject {
        val diag = JSONObject()
        val lm = getSystemService(LOCATION_SERVICE) as? android.location.LocationManager
        val gpsEnabled = try {
            lm?.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER) == true
        } catch (_: Exception) { false }
        val networkEnabled = try {
            lm?.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER) == true
        } catch (_: Exception) { false }

        diag.put("gps_enabled", gpsEnabled)
        diag.put("network_location_enabled", networkEnabled)
        diag.put("location_enabled", gpsEnabled || networkEnabled)
        diag.put("wifi_scan_enabled", readGlobalSetting("wifi_scan_always_enabled"))
        diag.put("bluetooth_scan_enabled", readGlobalSetting("ble_scan_always_enabled"))
        diag.put(
            "background_location_granted",
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
        )
        diag.put(
            "accuracy_hint",
            "WLAN/蓝牙扫描由 Android 系统定位服务使用；开启后可辅助网络定位和室内定位。若手机 App 在后台，还需在系统定位权限中选择“始终允许”。"
        )
        return diag
    }

    private fun readGlobalSetting(name: String): Boolean {
        return try {
            android.provider.Settings.Global.getInt(contentResolver, name, 0) == 1
        } catch (_: Exception) {
            false
        }
    }

    private fun reverseGeocode(location: android.location.Location): String? {
        if (!android.location.Geocoder.isPresent()) return null
        // 部分国产系统的 Geocoder 后端会长时间无响应；最多等待 3 秒，不能堵住 WebSocket 命令线程。
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        return try {
            val future = executor.submit<String?> {
                val geocoder = android.location.Geocoder(this, java.util.Locale.CHINA)
                @Suppress("DEPRECATION")
                val addresses = geocoder.getFromLocation(location.latitude, location.longitude, 1)
                val address = addresses?.firstOrNull() ?: return@submit null
                address.getAddressLine(0)?.takeIf { it.isNotBlank() }
                    ?: listOfNotNull(
                        address.countryName,
                        address.adminArea,
                        address.locality,
                        address.subLocality,
                        address.thoroughfare
                    ).joinToString("").ifBlank { null }
            }
            future.get(2, TimeUnit.SECONDS)
        } catch (_: Throwable) {
            null
        } finally {
            executor.shutdownNow()
        }
    }

    private fun requestCurrentLocation(): android.location.Location? {
        return try {
            val lm = getSystemService(LOCATION_SERVICE) as? android.location.LocationManager
                ?: return null

            // 取点期间短暂持有 WakeLock，避免 ColorOS 在网络/GPS 回调等待时冻结 CPU。
            try {
                val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
                pm.newWakeLock(
                    android.os.PowerManager.PARTIAL_WAKE_LOCK,
                    "AwAgent:locationRequest"
                ).acquire(10_000L)
            } catch (_: Throwable) {
            }

            val providers = listOf(
                android.location.LocationManager.GPS_PROVIDER,
                android.location.LocationManager.NETWORK_PROVIDER
            ).filter { provider ->
                try { lm.isProviderEnabled(provider) } catch (_: Exception) { false }
            }
            if (providers.isEmpty()) return null

            val cached = providers.mapNotNull { provider ->
                try { lm.getLastKnownLocation(provider) } catch (_: SecurityException) { null }
            }.minByOrNull { it.accuracy }
            if (cached != null &&
                System.currentTimeMillis() - cached.time < 10_000 &&
                cached.accuracy in 1f..80f
            ) {
                return cached
            }

            val latch = java.util.concurrent.CountDownLatch(1)
            val best = java.util.concurrent.atomic.AtomicReference<android.location.Location?>(null)
            val mainHandler = Handler(Looper.getMainLooper())

            fun accept(location: android.location.Location) {
                try {
                    val current = best.get()
                    if (current == null ||
                        location.time > current.time ||
                        (location.time >= current.time - 5_000 && location.accuracy < current.accuracy)
                    ) {
                        best.set(location)
                    }
                    // 网络定位通常较快；拿到任意新点后最多再等 2 秒争取更高精度。
                    if (location.accuracy in 1f..30f) latch.countDown()
                } catch (t: Throwable) {
                    Log.e(TAG, "accept location failed", t)
                    latch.countDown()
                }
            }

            val listener = object : android.location.LocationListener {
                override fun onLocationChanged(location: android.location.Location) {
                    try {
                        accept(location)
                        if (latch.count > 0 && location.accuracy <= 50f) latch.countDown()
                    } catch (t: Throwable) {
                        Log.e(TAG, "location callback failed", t)
                        latch.countDown()
                    }
                }
                @Deprecated("Deprecated in Java")
                override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
                override fun onProviderEnabled(provider: String) {}
                override fun onProviderDisabled(provider: String) {}
            }

            mainHandler.post {
                providers.forEach { provider ->
                    try {
                        lm.requestLocationUpdates(provider, 0L, 0f, listener, Looper.getMainLooper())
                    } catch (_: SecurityException) {
                        // 权限在调用前已检查；单个 provider 失败时继续使用缓存位置。
                    } catch (_: Exception) {
                    }
                }
            }

            latch.await(7, TimeUnit.SECONDS)

            mainHandler.post {
                try { lm.removeUpdates(listener) } catch (_: Exception) {}
            }

            best.get() ?: providers.mapNotNull { provider ->
                try { lm.getLastKnownLocation(provider) } catch (_: SecurityException) { null }
            }.minByOrNull { it.accuracy }
        } catch (_: SecurityException) {
            null
        } catch (_: Throwable) {
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun buildNetworkInfo(): JSONObject {
        val info = JSONObject()
        val connectivity = getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        var capabilities: android.net.NetworkCapabilities? = null
        val legacyInfo: android.net.NetworkInfo? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val network = connectivity.activeNetwork
            capabilities = connectivity.getNetworkCapabilities(network)
            connectivity.getNetworkInfo(network)
        } else {
            @Suppress("DEPRECATION")
            connectivity.activeNetworkInfo
        }

        var type = "无网络"
        if (capabilities?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true) {
            type = "WiFi"
        } else if (capabilities?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) == true) {
            type = "移动网络"
        } else if (legacyInfo?.isConnected == true) {
            @Suppress("DEPRECATION")
            type = when (legacyInfo.type) {
                android.net.ConnectivityManager.TYPE_WIFI -> "WiFi"
                android.net.ConnectivityManager.TYPE_MOBILE -> "移动网络"
                else -> legacyInfo.typeName ?: "其他网络"
            }
        }

        var ssid = ""
        var bssid = ""
        var rssi: Int? = null
        var linkSpeed: Int? = null
        var ipAddress = ""
        var locationPermission = true
        var locationEnabled = true

        if (type == "WiFi") {
            locationPermission = ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
            val locationManager = getSystemService(LOCATION_SERVICE) as? android.location.LocationManager
            locationEnabled = locationManager?.let {
                it.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER) ||
                    it.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER)
            } ?: false

            try {
                val wifiManager = applicationContext.getSystemService(WIFI_SERVICE) as android.net.wifi.WifiManager
                val wifiInfo = wifiManager.connectionInfo
                val rawSsid = wifiInfo?.ssid
                ssid = when {
                    rawSsid.isNullOrBlank() || rawSsid == "<unknown ssid>" -> {
                        when {
                            !locationPermission -> "未知（缺少定位权限）"
                            !locationEnabled -> "未知（请打开手机定位开关）"
                            else -> "未知（系统未提供 SSID）"
                        }
                    }
                    else -> rawSsid.removePrefix("\"").removeSuffix("\"")
                }
                bssid = wifiInfo?.bssid ?: ""
                rssi = wifiInfo?.rssi
                linkSpeed = wifiInfo?.linkSpeed
                @Suppress("DEPRECATION")
                ipAddress = wifiInfo?.ipAddress?.let {
                    android.text.format.Formatter.formatIpAddress(it)
                } ?: ""
            } catch (e: SecurityException) {
                locationPermission = false
                ssid = "未知（缺少定位权限）"
            } catch (e: Exception) {
                ssid = "读取失败：${e.message}"
            }
        }

        val summary = if (type == "WiFi" && ssid.isNotBlank()) "$type · $ssid" else type
        currentNetwork = summary

        info.put("success", true)
        info.put("type", type)
        info.put("ssid", ssid)
        info.put("bssid", bssid)
        info.put("rssi", rssi ?: JSONObject.NULL)
        info.put("link_speed_mbps", linkSpeed ?: JSONObject.NULL)
        info.put("ip", ipAddress)
        info.put("connected", legacyInfo?.isConnected == true)
        info.put("network_type", legacyInfo?.subtypeName ?: "")
        info.put("location_permission", locationPermission)
        info.put("location_enabled", locationEnabled)
        info.put("summary", summary)
        return info
    }

    // ==================== 后台拉起界面 ====================

    /**
     * 后台拉起一个界面。Android 10+ 默认禁止后台 startActivity，
     * 这里按「先直接起 → 再把自己顶到前台后重试 → 都不行就发可点通知」三级兜底。
     *
     * @return "ok" / "retry_ok" / "notification"
     */
    private fun launchActivityResilient(target: Intent, notifyTitle: String, notifyText: String): String {
        try {
            startActivity(Intent(target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return "ok"
        } catch (_: Exception) {
        }

        // 先把 App 自己顶到前台，随后立刻再拉起目标界面（前台状态下不受限制）
        try {
            startActivity(
                Intent(this, MainActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
            )
            Thread.sleep(350)
            startActivity(Intent(target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return "retry_ok"
        } catch (_: Exception) {
        }

        postLaunchNotification(notifyTitle, notifyText, target)
        return "notification"
    }

    /** 拉不起来就用通知兜底：点通知等于手动点一次，系统允许 */
    private fun postLaunchNotification(title: String, text: String, target: Intent) {
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val channelId = "aw_messages_high"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(channelId, "远程消息", NotificationManager.IMPORTANCE_HIGH)
                )
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getActivity(this, 49390, Intent(target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags)
            val builder = LegacyCompat.notificationBuilder(this, channelId)
            builder.setSmallIcon(android.R.drawable.ic_menu_manage)
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .setOnlyAlertOnce(false)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                @Suppress("DEPRECATION")
                builder.setPriority(Notification.PRIORITY_HIGH)
            }
            nm.notify(4939, builder.build())
        } catch (e: Exception) {
            Log.w(TAG, "拉起通知发送失败: ${e.message}")
        }
    }

    // ==================== 心跳和状态监控 ====================

    /**
     * 设备能力清单，面板据此决定哪些「插件」可用。
     * screen_frames: 图片帧投屏（系统录屏授权）
     * audio_stream: 麦克风声音回传
     * screen_touch: 真远控需要的触摸注入（Android 7.0+）
     */
    private fun deviceCapabilities(): org.json.JSONArray {
        val caps = org.json.JSONArray()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) caps.put("screen_frames")
        caps.put("audio_stream")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) caps.put("screen_touch")
        // 文本写入（ACTION_SET_TEXT）与剪贴板在 API22+ 均可尝试，剪贴板后台读取受系统版本限制
        caps.put("aw_input")
        caps.put("clipboard_sync")
        return caps
    }

    
    private fun startHeartbeat() {
        val runnable = object : Runnable {
            override fun run() {
                if (isConnected) {
                    val heartbeat = JSONObject().apply {
                        put("type", "heartbeat")
                        put("data", JSONObject().apply {
                            put("battery", currentBattery)
                            put("storage", currentStorage)
                            put("network", currentNetwork)
                            put("app_version", appVersion)
                            put("battery_optimization_ignored", batteryOptimizationIgnored)
                            put("device_name", deviceName)
                            put("model", android.os.Build.MODEL)
                            put("sdk", Build.VERSION.SDK_INT)
                            put("read_only", isReadOnlyMode())
                            put("capabilities", deviceCapabilities())
                        })
                    }
                    sendToServer(heartbeat.toString())
                }
                handler?.postDelayed(this, 10000) // 每10秒心跳
            }
        }
        handler?.post(runnable)
    }
    
    private fun startTimeSync() {
        if (timeSyncStarted) return
        timeSyncStarted = true
        val runnable = object : Runnable {
            override fun run() {
                if (!isConnected) return
                sendTimeSyncPing()
                handler?.postDelayed(this, 20000)
            }
        }
        handler?.post(runnable)
    }

    private fun sendTimeSyncPing() {
        try {
            val ping = JSONObject().apply {
                put("type", "ping")
                put("client_ms", System.currentTimeMillis())
            }
            sendToServer(ping.toString())
        } catch (_: Exception) {
        }
    }

    /** 收到 pong：用最小往返样本估算与电脑时钟的偏差，供多台同步播放使用 */
    private fun handleTimeSyncPong(json: JSONObject) {
        try {
            if (!json.has("client_ms") || !json.has("server_ms")) return
            val clientMs = json.getLong("client_ms")
            val serverMs = json.getLong("server_ms")
            val now = System.currentTimeMillis()
            val rtt = (now - clientMs).coerceAtLeast(0L)
            val candidate = serverMs - (clientMs + rtt / 2)
            if (rtt <= bestClockRttMs || now - bestClockRttAt > 300000L) {
                bestClockRttMs = rtt
                bestClockRttAt = now
                serverClockOffsetMs = candidate
                clockOffsetReady = true
                Log.i(TAG, "clock sync: offset=${serverClockOffsetMs}ms rtt=${rtt}ms")
            }
        } catch (e: Exception) {
            Log.w(TAG, "clock sync failed", e)
        }
    }

    private fun startStatusMonitoring() {
        val runnable = object : Runnable {
            override fun run() {
                if (!isConnected) return
                try {
                    // 获取电池信息
                    val batteryIntent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                    val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) ?: 0
                    val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
                    currentBattery = level * 100 / scale
                    
                    // 获取存储信息
                    val path = android.os.Environment.getDataDirectory()
                    val stat = android.os.StatFs(path.path)
                    val totalBytes = stat.totalBytes
                    val availableBytes = stat.availableBytes
                    currentStorage = formatStorage(totalBytes - availableBytes) + " / " + formatStorage(totalBytes)
                    
                    // 获取网络信息（与手动查询使用同一套逻辑，避免心跳覆盖 SSID）
                    currentNetwork = buildNetworkInfo().optString("summary", "未知")
                    
                    // 发送状态更新
                    val statusUpdate = JSONObject().apply {
                        put("type", "status_update")
                        put("data", JSONObject().apply {
                            put("battery", currentBattery)
                            put("storage", currentStorage)
                            put("network", currentNetwork)
                            put("app_version", appVersion)
                            put("battery_optimization_ignored", batteryOptimizationIgnored)
                        })
                    }
                    sendToServer(statusUpdate.toString())
                    
                } catch (e: Exception) {
                    Log.e(TAG, "Status monitoring error: ${e.message}")
                }
                handler?.postDelayed(this, 30000) // 每30秒更新状态
            }
        }
        handler?.post(runnable)
    }
    
    private fun scheduleReconnect() {
        if (userDisconnected) return
        if (!autoReconnectEnabled()) {
            updateNotificationStatus("已断开，自动重连已关闭")
            handler?.removeCallbacksAndMessages(null)
            LegacyCompat.stopForeground(this)
            stopSelf()
            return
        }
        reconnectAttempts = (reconnectAttempts + 1).coerceAtMost(6)
        val delayMs = (1000L * (1L shl reconnectAttempts.coerceAtMost(5))).coerceAtMost(30_000L)
        updateNotificationStatus("未连接，${delayMs / 1000} 秒后重试")
        handler?.removeCallbacksAndMessages(null)
        val runnable = object : Runnable {
            override fun run() {
                if (userDisconnected) return
                if (!isConnected && !connecting) {
                    Log.d(TAG, "Reconnecting (attempt=$reconnectAttempts)...")
                    loadSavedConnectionConfig()
                    connectToWebSocket()
                }
            }
        }
        handler?.postDelayed(runnable, delayMs)
    }
    
    // ==================== 投屏（图片模式） ====================

    // ==================== 声音回传 ====================

    private var audioStream: AudioStreamManager? = null

    private fun isReadOnlyMode(): Boolean =
        getSharedPreferences("config", MODE_PRIVATE).getBoolean("read_only_mode", false)

    /** 只看不控模式下仍允许的命令：查询、投屏/声音这类「看」的能力、以及推送类 */
    private fun isReadOnlyAllowed(commandName: String): Boolean = commandName in setOf(
        "get_volume", "get_brightness", "get_location", "get_battery", "get_storage",
        "get_network", "get_device_info", "get_installed_apps", "get_keepalive_status",
        "screen_status", "screen_start", "screen_stop", "screen_tune",
        "audio_status", "audio_start", "audio_stop",
        "push_image", "push_file", "download_file",
        "show_notification", "show_toast", "show_dialog"
    )

    /** 麦克风通道没数据时，是否已经尝试过切内录自愈（每条 audio_start 只自愈一次） */
    private var audioSelfHealUsed = false

    private fun startAudioStream() {
        if (audioStream?.isRunning() == true) {
            sendAudioState("running", "已经在回传声音了")
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            sendAudioState("error", "没有麦克风权限，请在手机上打开 App 授权后再试")
            requestAudioPermissionByNotification()
            return
        }

        // 投屏正在跑就意味着手上有有效的录屏授权，这时可以走系统内录（Android 10+）
        val projection = if (isScreenCasting) captureProjection else null
        val willUseSystem = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && projection != null

        try {
            // 内录跟着投屏的前台服务走；外录要给服务补上 microphone 类型，否则后台会被静音
            if (!willUseSystem) startForegroundForAudio()

            val manager = AudioStreamManager(
                context = this,
                onChunk = { base64, level -> sendAudioChunk(base64, level) },
                onState = { state, message ->
                    if (state != "running") {
                        isAudioStreaming = false
                        audioStream = null
                    }
                    sendAudioState(state, message)
                },
                onDeadChannel = {
                    // 麦克风这条路拿不到数据（个别机型被系统静音）：有录屏授权就改用内录再来一次
                    handler?.post {
                        stopAudioStream("麦克风通道无数据")
                        if (!audioSelfHealUsed && isScreenCasting && captureProjection != null) {
                            audioSelfHealUsed = true
                            sendAudioState("starting", "麦克风没有数据，改用内录重试")
                            handler?.postDelayed({ startAudioStream() }, 400)
                        } else {
                            sendAudioState("error", "这台手机的麦克风没有采到声音，先开投屏再听，或检查麦克风是否被别的应用占用")
                        }
                    }
                }
            )
            audioStream = manager
            manager.start(projection)
            isAudioStreaming = manager.isRunning()
        } catch (e: Exception) {
            Log.e(TAG, "启动声音回传失败", e)
            isAudioStreaming = false
            audioStream = null
            sendAudioState("error", "启动声音回传失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun stopAudioStream(reason: String) {
        audioStream?.stop(reason)
        audioStream = null
        isAudioStreaming = false
    }

    private fun sendAudioState(state: String, message: String) {
        val msg = JSONObject().apply {
            put("type", "audio_state")
            put("state", state)
            put("message", message)
            put("rate", AudioStreamManager.SAMPLE_RATE)
            put(
                "source",
                audioStream?.currentSource()
                    ?: if (isScreenCasting) AudioStreamManager.SOURCE_SYSTEM else AudioStreamManager.SOURCE_MIC
            )
        }
        sendToServer(msg.toString())
    }

    private fun sendAudioChunk(base64: String, level: Int) {
        val msg = JSONObject().apply {
            put("type", "audio_chunk")
            put("rate", AudioStreamManager.SAMPLE_RATE)
            put("level", level)
            put("ts", System.currentTimeMillis())
            put("data", base64)
        }
        sendToServer(msg.toString())
    }

    private fun requestAudioPermissionByNotification() {
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val channelId = "aw_messages_high"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(channelId, "远程消息", NotificationManager.IMPORTANCE_HIGH)
                )
            }
            val intent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_REQUEST_AUDIO, true)
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getActivity(this, 49380, intent, flags)
            val builder = LegacyCompat.notificationBuilder(this, channelId)
            builder.setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("面板想听这台设备的声音")
                .setContentText("点这里打开 App 授权麦克风")
                .setAutoCancel(true)
                .setContentIntent(pi)
            nm.notify(4938, builder.build())
        } catch (e: Exception) {
            Log.w(TAG, "麦克风授权通知发送失败: ${e.message}")
        }
    }

    // ==================== 声音回传（结束） ====================

    private var screenCast: ScreenCastManager? = null

    /** 面板下发的投屏参数，开播时用；投屏中改则热更新 */
    private var pendingScreenFps = 15
    private var pendingScreenQuality = 55

    /** 投屏授权拿到的 MediaProjection，声音内录也要用它 */
    private var captureProjection: android.media.projection.MediaProjection? = null

    private fun startScreenCapture(resultCode: Int, data: Intent) {
        if (screenCast?.isRunning() == true) {
            sendScreenState("running", "已经在投屏了")
            return
        }

        try {
            // Android 10+ 必须先带 mediaProjection 类型进前台，否则 createVirtualDisplay 会被拒。
            // 先占上标记再切前台类型，否则类型里不会带 mediaProjection。
            val wasCastingBefore = isScreenCasting
            isScreenCasting = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForegroundForScreen()
            }

            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as android.media.projection.MediaProjectionManager
            val projection = mpm.getMediaProjection(resultCode, data)
            if (projection == null) {
                isScreenCasting = wasCastingBefore
                startForegroundCompat(createNotification())
                sendScreenState("error", "录屏授权无效，请重新在手机上点开始投屏")
                return
            }
            captureProjection = projection

            // 面板「带声音」是在 screen_start 之后立刻发 audio_start 的，
            // 那时手机还没点授权，声音只能用麦克风起来。授权一到就把它切成内录。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                audioStream?.isRunning() == true &&
                audioStream?.currentSource() == AudioStreamManager.SOURCE_MIC
            ) {
                Log.i(TAG, "投屏授权已就绪，声音从麦克风切换为内录")
                stopAudioStream("改用内录")
                audioSelfHealUsed = true
                startAudioStream()
            }

            val metrics = resources.displayMetrics
            val manager = ScreenCastManager(
                context = this,
                mediaProjection = projection,
                onFrame = { base64, width, height -> sendScreenFrame(base64, width, height) },
                onState = { state, message ->
                    if (state != "running") {
                        isScreenCasting = false
                        screenCast = null
                    }
                    sendScreenState(state, message)
                }
            )
            screenCast = manager
            isScreenCasting = true
            manager.start(
                metrics.widthPixels,
                metrics.heightPixels,
                metrics.densityDpi,
                pendingScreenFps,
                pendingScreenQuality
            )
        } catch (e: Exception) {
            Log.e(TAG, "启动投屏失败", e)
            isScreenCasting = false
            screenCast = null
            sendScreenState("error", "启动投屏失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun stopScreenCapture(reason: String) {
        // 内录用的就是这个投影，投影一停内录必死，所以先收声音再收画面
        if (audioStream?.isRunning() == true && audioStream?.currentSource() == AudioStreamManager.SOURCE_SYSTEM) {
            stopAudioStream("投屏已停止，内录声音一并停止")
        }
        screenCast?.stop(reason)
        screenCast = null
        isScreenCasting = false
        captureProjection = null
        // 兜底再广播一次 stopped：面板上那个「停止投屏」按钮必须一次点就有反应
        sendScreenState("stopped", reason)
        updateNotificationStatus(if (isConnected) "已连接" else "未连接")
    }

    /** 外录（麦克风）跑在后台时需要 microphone 前台类型，Android 11+ 不给就会静音 */
    private fun startForegroundForAudio() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val type = currentForegroundTypes() or android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            startForeground(NOTIFICATION_ID, createNotification(), type)
        } catch (e: Exception) {
            Log.w(TAG, "切到麦克风前台类型失败: ${e.message}")
        }
    }

    private fun startForegroundForScreen() {
        try {
            val type = currentForegroundTypes() or android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            startForeground(NOTIFICATION_ID, createNotification(), type)
        } catch (e: Exception) {
            Log.w(TAG, "切到投屏前台类型失败: ${e.message}")
        }
    }

    private fun sendScreenState(state: String, message: String) {
        val msg = JSONObject().apply {
            put("type", "screen_state")
            put("state", state)
            put("message", message)
            // 面板触摸回控需要真实分辨率做归一化反算；抓帧尺寸是缩放后的，不能用于坐标
            if (state == "running") {
                val metrics = realScreenMetrics()
                put("real_width", metrics.widthPixels)
                put("real_height", metrics.heightPixels)
                put("density_dpi", metrics.densityDpi)
                put("rotation", currentRotation())
            }
        }
        sendToServer(msg.toString())
        if (state == "running") updateNotificationStatus("投屏中")
    }

    private fun sendScreenFrame(base64: String, width: Int, height: Int) {
        val msg = JSONObject().apply {
            put("type", "screen_frame")
            put("width", width)
            put("height", height)
            put("ts", System.currentTimeMillis())
            put("data", base64)
        }
        sendToServer(msg.toString())
    }

    /**
     * 复用投屏授权拿到的 MediaProjection 抓一帧 JPEG。
     * 投影只在投屏会话授权期间有效；未授权时返回引导，提示先开投屏允许录屏。
     * 抓完只释放临时 VirtualDisplay / ImageReader，不停止投影本身。
     */
    private fun captureScreenshotOnce(): JSONObject {
        val out = JSONObject()
        val projection = captureProjection
        if (projection == null) {
            out.put("success", false)
            out.put("limited", true)
            out.put("message", "还没有录屏授权：请先点「请求投屏」并在手机上允许屏幕录制，授权后即可截屏")
            return out
        }

        val metrics = realScreenMetrics()
        val srcW = metrics.widthPixels.coerceAtLeast(1)
        val srcH = metrics.heightPixels.coerceAtLeast(1)
        val maxW = 720
        val scale = if (srcW > maxW) maxW.toFloat() / srcW else 1f
        val targetW = (srcW * scale).toInt().coerceAtLeast(1)
        val targetH = (srcH * scale).toInt().coerceAtLeast(1)

        var reader: android.media.ImageReader? = null
        var display: android.hardware.display.VirtualDisplay? = null
        val worker = android.os.HandlerThread("aw-screenshot").also { it.start() }
        val handler = android.os.Handler(worker.looper)
        val latch = java.util.concurrent.CountDownLatch(1)
        var frameJpeg: ByteArray? = null

        try {
            reader = android.media.ImageReader.newInstance(
                targetW, targetH, android.graphics.PixelFormat.RGBA_8888, 2
            )
            reader.setOnImageAvailableListener({ r ->
                try {
                    val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                    val jpeg = imageToJpegByteArray(image, targetW, targetH)
                    image.close()
                    if (jpeg != null) {
                        frameJpeg = jpeg
                        latch.countDown()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "截屏取帧失败: ${e.message}")
                    latch.countDown()
                }
            }, handler)

            display = projection.createVirtualDisplay(
                "aw-agent-shot",
                targetW, targetH, metrics.densityDpi,
                android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface, null, handler
            )

            val ok = latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
            val jpeg = frameJpeg
            if (!ok || jpeg == null) {
                out.put("success", false)
                out.put("message", "截屏超时，未取到画面，请重试或先确认投屏画面正常")
                return out
            }
            out.put("success", true)
            out.put("data", android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP))
            out.put("width", targetW)
            out.put("height", targetH)
            out.put("message", "已截屏")
        } catch (e: Exception) {
            Log.e(TAG, "截屏失败", e)
            out.put("success", false)
            out.put("message", "截屏失败：${e.message ?: e.javaClass.simpleName}")
        } finally {
            runCatching { display?.release() }
            runCatching { reader?.close() }
            runCatching { worker.quitSafely() }
        }
        return out
    }

    private fun imageToJpegByteArray(image: android.media.Image, width: Int, height: Int): ByteArray? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadded = rowStride / pixelStride
        val bmpWidth = minOf(width, rowPadded)
        val bitmap = android.graphics.Bitmap.createBitmap(
            rowPadded, height, android.graphics.Bitmap.Config.ARGB_8888
        )
        buffer.rewind()
        bitmap.copyPixelsFromBuffer(buffer)
        val cropped = if (rowPadded != width) {
            android.graphics.Bitmap.createBitmap(bitmap, 0, 0, bmpWidth, height).also { bitmap.recycle() }
        } else {
            bitmap
        }
        val bos = java.io.ByteArrayOutputStream()
        cropped.compress(android.graphics.Bitmap.CompressFormat.JPEG, 70, bos)
        cropped.recycle()
        return bos.toByteArray()
    }

    private fun requestScreenPermissionByNotification() {
        val target = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_REQUEST_SCREEN, true)
        }
        // 优先后台直接拉起授权页（无障碍会自动点掉确认框）；后台拉起被系统拦截时再退到通知兜底。
        launchActivityResilient(
            target,
            "面板请求查看画面",
            "点这里允许录屏，画面才会推到控制面板"
        )
    }

    // ==================== 工具方法 ====================
    
    private fun sendToServer(message: String) {
        handler?.post {
            wsClient?.send(message)
        }
    }
    
    @Suppress("DEPRECATION")
    private fun generateDeviceId(): String {
        val prefs = getSharedPreferences("device", MODE_PRIVATE)
        return prefs.getString("device_id", null) ?: run {
            val id = "android_${android.os.Build.SERIAL.takeLast(8)}_${System.currentTimeMillis()}"
            prefs.edit().putString("device_id", id).apply()
            id
        }
    }
    
    private fun formatStorage(bytes: Long): String {
        return when {
            bytes >= 1073741824 -> String.format("%.2f GB", bytes.toDouble() / 1073741824)
            bytes >= 1048576 -> String.format("%.2f MB", bytes.toDouble() / 1048576)
            bytes >= 1024 -> String.format("%.2f KB", bytes.toDouble() / 1024)
            else -> "$bytes B"
        }
    }
    
    private fun getTotalMemory(): Long {
        val info = android.app.ActivityManager.MemoryInfo()
        (getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(info)
        return info.totalMem
    }
    
    private fun getScreenResolution(): String {
        val size = realScreenMetrics()
        return "${size.widthPixels}x${size.heightPixels}"
    }

    /** 当前方向下包含系统栏的真实物理像素，面板归一化坐标按它反算 */
    @Suppress("DEPRECATION")
    private fun realScreenMetrics(): android.util.DisplayMetrics {
        val display = (getSystemService(WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay
        val metrics = android.util.DisplayMetrics()
        runCatching { display.getRealMetrics(metrics) }
        if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) {
            display.getMetrics(metrics)
        }
        return metrics
    }

    @Suppress("DEPRECATION")
    private fun currentRotation(): Int {
        val display = (getSystemService(WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay
        return runCatching { display.rotation }.getOrDefault(0)
    }

    /** 面板使用 0~1 相对坐标广播，这里按本机当前分辨率转绝对像素；非法值返回 null */
    private fun normalizedToPixels(nx: Double, ny: Double): Pair<Int, Int>? {
        if (nx.isNaN() || ny.isNaN() || nx !in 0.0..1.0 || ny !in 0.0..1.0) return null
        val metrics = realScreenMetrics()
        if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) return null
        val x = (nx * metrics.widthPixels).toInt().coerceIn(0, metrics.widthPixels - 1)
        val y = (ny * metrics.heightPixels).toInt().coerceIn(0, metrics.heightPixels - 1)
        return x to y
    }
    
    // ==================== 通知 ====================
    
    private fun createNotification(): Notification {
        val channelId = "connection_status"
        
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "连接状态",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
            }
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
        
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        
        return LegacyCompat.notificationBuilder(this, channelId)
            .setContentTitle("AW 被控端")
            .setContentText("正在连接服务器...")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }
    
    /** 通知同进程的快捷磁贴等组件刷新连接状态。 */
    private fun notifyStateChanged() {
        runCatching { sendBroadcast(Intent(ACTION_STATE_CHANGED)) }
    }

    private fun updateNotificationStatus(text: String) {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        
        val notification = LegacyCompat.notificationBuilder(this, "connection_status")
            .setContentTitle("AW 被控端")
            .setContentText("状态: $text")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
        
        startForegroundCompat(notification)
        notifyStateChanged()
    }

    /** 按当前真实状态拼前台服务类型：投屏要 mediaProjection，外录要 microphone，否则后台会被系统掐 */
    private fun currentForegroundTypes(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0
        var type = 0
        val locationGranted =
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (locationGranted) {
            type = type or android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        }
        if (isScreenCasting) {
            type = type or android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            isAudioStreaming && audioStream?.currentSource() != AudioStreamManager.SOURCE_SYSTEM
        ) {
            type = type or android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        if (Build.VERSION.SDK_INT >= 34) {
            type = type or android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        }
        return type
    }

    private fun startForegroundCompat(notification: Notification) {
        try {
            val type = currentForegroundTypes()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && type != 0) {
                startForeground(NOTIFICATION_ID, notification, type)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: Exception) {
            // 个别厂商对 specialUse 类型校验更严格；退回系统根据 Manifest 启动。
            try { startForeground(NOTIFICATION_ID, notification) } catch (_: Exception) {}
        }
    }
    
    override fun onDestroy() {
        super.onDestroy()
        connectionGeneration++
        connecting = false
        isConnected = false
        handler?.removeCallbacksAndMessages(null)
        closeWebSocketQuietly()
        downloadReceiver?.let {
            try { unregisterReceiver(it) } catch (_: Exception) {}
        }
        downloadReceiver = null
        removeImageOverlay()
        Log.d(TAG, "Service destroyed")
        Diagnostics.log(this, "Service", "连接服务销毁")
        notifyStateChanged()
    }
}
