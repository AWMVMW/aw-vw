// ==================== 主界面 Activity ====================
package org.aw.agent

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged

class MainActivity : AppCompatActivity() {
    
    private lateinit var serverUrlInput: EditText
    private lateinit var connectBtn: Button
    private lateinit var statusText: TextView
    private lateinit var statusDot: View
    private lateinit var operatorAvatarBox: android.widget.FrameLayout
    private lateinit var operatorAvatarText: TextView
    private lateinit var operatorAvatarImage: ImageView
    private lateinit var startServiceBtn: Button
    private lateinit var keyInput: EditText
    private lateinit var clearServerBtn: ImageView
    private lateinit var clearKeyBtn: ImageView
    private lateinit var controlPanelHint: TextView
    private lateinit var scanQrBtn: ImageButton
    private lateinit var discoverBtn: ImageButton
    private lateinit var screenBtn: Button
    private lateinit var audioBtn: Button

    private lateinit var navHome: View
    private lateinit var navSettings: View
    private lateinit var navHomeIcon: ImageView
    private lateinit var navSettingsIcon: ImageView
    private lateinit var navHomeText: TextView
    private lateinit var navSettingsText: TextView
    private lateinit var homePage: View
    private lateinit var settingsPage: View
    private var settingsPanel: SettingsPanel? = null
    private var currentPage = 0
    private var permissionDialog: android.app.AlertDialog? = null

    private val uiHandler = Handler(Looper.getMainLooper())
    private val statusRefresher = object : Runnable {
        override fun run() {
            updateConnectionStatus()
            updateControlPanelHint()
            syncCastButtons()
            uiHandler.postDelayed(this, 1000)
        }
    }

    /** 投屏 / 声音的实际状态可能被面板或系统改变，按钮文案每秒跟一次 */
    private fun syncCastButtons() {
        if (!this::screenBtn.isInitialized) return
        val castText = getString(if (ConnectionService.isScreenCasting) R.string.stop_screen else R.string.start_screen)
        if (screenBtn.text.toString() != castText) screenBtn.text = castText
        if (this::audioBtn.isInitialized) {
            val audioText = getString(if (ConnectionService.isAudioStreaming) R.string.stop_audio else R.string.audio_stream)
            if (audioBtn.text.toString() != audioText) audioBtn.text = audioText
        }
    }
    
    companion object {
        const val NOTIFICATION_REQUEST_CODE = 1001
        const val STORAGE_REQUEST_CODE = 1002
        const val CAMERA_REQUEST_CODE = 1003
        const val QR_SCAN_REQUEST_CODE = 49374
        const val SCREEN_CAPTURE_REQUEST_CODE = 49376
        const val AUDIO_PERMISSION_REQUEST_CODE = 49377
        const val EXTRA_PERMISSION_TYPE = "permission_type"
        const val EXTRA_REQUEST_SCREEN = "request_screen"
        const val EXTRA_REQUEST_AUDIO = "request_audio"
        const val EXTRA_PREVIEW_IMAGE_URL = "preview_image_url"
        const val EXTRA_PREVIEW_IMAGE_NAME = "preview_image_name"
        const val EXTRA_AUTO_CONNECT = "auto_connect"

        const val PAGE_HOME = 0
        const val PAGE_SETTINGS = 1

        @Volatile
        var activeInstance: MainActivity? = null
            private set
    }
    
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppSettings.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        AppSettings.applyRootBackground(this)
        
        // 初始化视图
        serverUrlInput = findViewById(R.id.serverUrlInput)
        keyInput = findViewById(R.id.keyInput)
        clearServerBtn = findViewById(R.id.clearServerBtn)
        clearKeyBtn = findViewById(R.id.clearKeyBtn)
        setupClearButtons()
        connectBtn = findViewById(R.id.connectBtn)
        statusText = findViewById(R.id.statusText)
        statusDot = findViewById(R.id.statusDot)
        operatorAvatarBox = findViewById(R.id.operatorAvatarBox)
        operatorAvatarText = findViewById(R.id.operatorAvatarText)
        operatorAvatarImage = findViewById(R.id.operatorAvatarImage)
        startServiceBtn = findViewById(R.id.startServiceBtn)
        controlPanelHint = findViewById(R.id.controlPanelHint)
        scanQrBtn = findViewById(R.id.scanQrBtn)
        discoverBtn = findViewById(R.id.discoverBtn)
        screenBtn = findViewById(R.id.screenBtn)
        audioBtn = findViewById(R.id.audioBtn)
        audioBtn.setOnClickListener { toggleAudio() }
        audioBtn.setOnLongClickListener {
            Toast.makeText(
                this,
                getString(R.string.audio_long_hint),
                Toast.LENGTH_LONG
            ).show()
            true
        }
        screenBtn.setOnClickListener { toggleScreenCast() }
        screenBtn.setOnLongClickListener {
            Toast.makeText(
                this,
                "投屏是「只读画面」：每帧截图推给面板，约 15 帧/秒。停止点同一按钮。",
                Toast.LENGTH_LONG
            ).show()
            true
        }

        // 主操作按钮跟随所选主色（圆角纯色背景，避免 tint 混色）
        applyAccentToConnectButton()

        // 请求权限
        requestPermissions()

        // 面板请求投屏时，通知点开会带这个标记，直接拉起录屏授权
        if (intent?.getBooleanExtra(EXTRA_REQUEST_SCREEN, false) == true) {
            screenBtn.postDelayed({ toggleScreenCast() }, 600)
        }
        if (intent?.getBooleanExtra(EXTRA_REQUEST_AUDIO, false) == true) {
            audioBtn.postDelayed({ toggleAudio() }, 600)
        }
        
        // 连接按钮点击
        connectBtn.setOnClickListener {
            if (ConnectionService.isConnected) {
                stopConnectionService()
                return@setOnClickListener
            }

            val url = serverUrlInput.text.toString().trim()
            val key = keyInput.text.toString().trim()
            if (url.isEmpty()) {
                Toast.makeText(this, getString(R.string.server_url_required), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (key.isEmpty()) {
                Toast.makeText(this, getString(R.string.connect_key_required), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            // 保存设置（统一提取 IP:端口，避免畸形 URL 导致 DNS 解析失败）
            val normalizedUrl = try {
                ServerConfig.normalizeBaseUrl(url)
            } catch (e: Exception) {
                Toast.makeText(
                    this,
                    "服务器地址不正确：${e.message}。示例：192.168.x.x:8000",
                    Toast.LENGTH_LONG
                ).show()
                return@setOnClickListener
            }
            val prefs = getSharedPreferences("config", MODE_PRIVATE)
            prefs.edit()
                .putString("server_url", normalizedUrl)
                .putString("connect_key", key)
                .apply()

            // 启动连接服务（保留上次深链下发的 WS 独立端口）
            val savedWsPort = prefs.getString("ws_port", "")?.toIntOrNull()?.takeIf { it in 1..65535 }
            startConnectionService(normalizedUrl, key, forceReconnect = true, wsPort = savedWsPort)
        }

        // 启动服务按钮
        startServiceBtn.setOnClickListener {
            val prefs = getSharedPreferences("config", MODE_PRIVATE)
            val url = prefs.getString("server_url", "")
            val key = prefs.getString("connect_key", "")
            if (url.isNullOrEmpty() || key.isNullOrEmpty()) {
                Toast.makeText(this, getString(R.string.server_and_key_required), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val savedWsPort = prefs.getString("ws_port", "")?.toIntOrNull()?.takeIf { it in 1..65535 }
            startConnectionService(url, key, forceReconnect = true, wsPort = savedWsPort)
        }

        setupBottomNav()
        scanQrBtn.setOnClickListener {
            startQrScanWithPermission()
        }
        discoverBtn.setOnClickListener {
            showDiscoverDialog()
        }

        when (intent?.getStringExtra(EXTRA_PERMISSION_TYPE)) {
            "overlay" -> openOverlaySettings()
            "write_settings" -> openWriteSettings()
            "dnd" -> openDndSettings()
            "device_admin" -> activateDeviceAdmin()
            "accessibility" -> showAccessibilityGuide()
            "battery" -> requestIgnoreBatteryOptimizations()
            "app_details", "location_permission" -> openAppDetailsSettings()
        }
        
        // 加载保存的设置
        val prefs = getSharedPreferences("config", MODE_PRIVATE)
        var savedUrl = prefs.getString("server_url", "")
        val savedKey = prefs.getString("connect_key", "")
        if (ServerConfig.isLegacyLoopbackDefault(savedUrl) &&
            !prefs.getBoolean("loopback_default_migrated_v58", false)
        ) {
            // 旧版本烧写的本机回环默认值不再保留，清空后由扫码 / 深链 / 手动填写。
            savedUrl = ""
            prefs.edit()
                .putString("server_url", "")
                .putBoolean("loopback_default_migrated_v58", true)
                .apply()
        } else if (!prefs.getBoolean("loopback_default_migrated_v58", false)) {
            prefs.edit().putBoolean("loopback_default_migrated_v58", true).apply()
        }
        if (!savedUrl.isNullOrEmpty()) serverUrlInput.setText(savedUrl)
        if (!savedKey.isNullOrEmpty()) keyInput.setText(savedKey)

        handlePreviewIntent(intent)
        handleConnectDeepLink(intent)

        // 「打开 App 后自动连接」默认开启：重装、升级、被系统杀进程后重新打开都会自己接回去。
        // 用户在设置页手动关掉后就不再自动连（主动断开也一致）。
        if (prefs.getBoolean("auto_connect_on_start", true) &&
            prefs.getBoolean("resume_on_start", true) &&
            !ConnectionService.isConnected &&
            !intent.getBooleanExtra(EXTRA_AUTO_CONNECT, false)
        ) {
            val autoUrl = savedUrl?.takeIf { it.isNotBlank() }
            val autoKey = savedKey?.takeIf { it.isNotBlank() }
            val autoWsPort = prefs.getString("ws_port", "")?.toIntOrNull()?.takeIf { it in 1..65535 }
            if (autoUrl != null && autoKey != null) {
                startConnectionService(autoUrl, autoKey, forceReconnect = false, wsPort = autoWsPort)
            }
        }

        // 仅用于 debug 包 ADB 自动化验收：am start 时显式传入 --ez auto_connect true。
        val debuggable = applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (debuggable && intent?.getBooleanExtra(EXTRA_AUTO_CONNECT, false) == true) {
            intent.removeExtra(EXTRA_AUTO_CONNECT)
            val url = serverUrlInput.text.toString().trim()
            val key = keyInput.text.toString().trim()
            if (url.isBlank() || key.isBlank()) return
            val normalizedUrl = try {
                ServerConfig.normalizeBaseUrl(url)
            } catch (_: Exception) {
                url
            }
            prefs.edit()
                .putString("server_url", normalizedUrl)
                .putString("connect_key", key)
                .apply()
            val savedWsPort = prefs.getString("ws_port", "")?.toIntOrNull()?.takeIf { it in 1..65535 }
            startConnectionService(normalizedUrl, key, forceReconnect = true, wsPort = savedWsPort)
        }
    }

    private fun setupClearButtons() {
        val prefs = getSharedPreferences("config", MODE_PRIVATE)
        serverUrlInput.doAfterTextChanged {
            clearServerBtn.visibility = if (it.isNullOrBlank()) View.GONE else View.VISIBLE
        }
        keyInput.doAfterTextChanged {
            clearKeyBtn.visibility = if (it.isNullOrBlank()) View.GONE else View.VISIBLE
        }
        clearServerBtn.setOnClickListener {
            serverUrlInput.setText("")
            prefs.edit().putString("server_url", "").putString("ws_port", "").apply()
        }
        clearKeyBtn.setOnClickListener {
            keyInput.setText("")
            prefs.edit().putString("connect_key", "").apply()
        }
        clearServerBtn.visibility = if (serverUrlInput.text.isNullOrBlank()) View.GONE else View.VISIBLE
        clearKeyBtn.visibility = if (keyInput.text.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handlePreviewIntent(intent)
        handleConnectDeepLink(intent)
        if (intent?.getBooleanExtra(EXTRA_REQUEST_SCREEN, false) == true) {
            screenBtn.postDelayed({ toggleScreenCast() }, 500)
            intent.removeExtra(EXTRA_REQUEST_SCREEN)
        }
        if (intent?.getBooleanExtra(EXTRA_REQUEST_AUDIO, false) == true) {
            audioBtn.postDelayed({ toggleAudio() }, 500)
            intent.removeExtra(EXTRA_REQUEST_AUDIO)
        }
    }

    private fun handlePreviewIntent(intent: Intent?) {
        val url = intent?.getStringExtra(EXTRA_PREVIEW_IMAGE_URL)?.takeIf { it.isNotBlank() } ?: return
        val name = intent.getStringExtra(EXTRA_PREVIEW_IMAGE_NAME) ?: "远程图片"
        showImage(url, name)
        intent.removeExtra(EXTRA_PREVIEW_IMAGE_URL)
        intent.removeExtra(EXTRA_PREVIEW_IMAGE_NAME)
    }

    private fun handleConnectDeepLink(intent: Intent?) {
        val data = intent?.data ?: return
        applyConnectUri(data)
        intent.data = null
    }

    private fun applyConnectUri(data: Uri?) {
        if (data == null || !"awconnect".equals(data.scheme, ignoreCase = true)) {
            Toast.makeText(this, R.string.invalid_qr, Toast.LENGTH_LONG).show()
            return
        }

        val rawServer = data.getQueryParameter("server")?.trim().orEmpty()
        val key = data.getQueryParameter("key")?.trim().orEmpty()
        val wsport = data.getQueryParameter("wsport")?.trim()?.toIntOrNull()?.takeIf { it in 1..65535 }
        val autoConnect = data.getQueryParameter("autoconnect") != "0"
        if (rawServer.isBlank() || key.isBlank()) {
            Toast.makeText(this, R.string.qr_missing_fields, Toast.LENGTH_LONG).show()
            return
        }

        val normalizedUrl = try {
            ServerConfig.normalizeBaseUrl(rawServer)
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.qr_url_invalid, e.message ?: e.javaClass.simpleName), Toast.LENGTH_LONG).show()
            return
        }

        serverUrlInput.setText(normalizedUrl)
        keyInput.setText(key)
        getSharedPreferences("config", MODE_PRIVATE).edit()
            .putString("server_url", normalizedUrl)
            .putString("connect_key", key)
            .putString("ws_port", wsport?.toString() ?: "")
            // 接入新服务端后旧设备令牌已失效，清除缓存以便重新注册
            .remove("device_token")
            .apply()

        Toast.makeText(this, R.string.qr_recognized, Toast.LENGTH_SHORT).show()
        if (autoConnect) {
            startConnectionService(normalizedUrl, key, forceReconnect = true, wsPort = wsport)
        }
    }

    private fun showDiscoverDialog() {
        val services = DiscoveryListener.snapshot()
        if (services.isEmpty()) {
            Toast.makeText(this, getString(R.string.discover_empty), Toast.LENGTH_LONG).show()
            return
        }
        val labels = services.map { "${it.name}  ${it.host}:${it.httpPort}" }.toTypedArray()
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.discover_title)
            .setItems(labels) { _, which ->
                val s = services[which]
                val normalized = try {
                    ServerConfig.normalizeBaseUrl("${s.host}:${s.httpPort}")
                } catch (e: Exception) {
                    Toast.makeText(this, getString(R.string.discover_pick_failed), Toast.LENGTH_LONG).show()
                    return@setItems
                }
                serverUrlInput.setText(normalized)
                getSharedPreferences("config", MODE_PRIVATE).edit()
                    .putString("server_url", normalized)
                    .putString("ws_port", s.wsPort.toString())
                    .remove("device_token")
                    .apply()
                Toast.makeText(
                    this,
                    getString(R.string.discover_picked, s.host, s.httpPort),
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun handleScannedQrText(text: String?) {
        val content = text?.trim().orEmpty()
        if (content.isBlank()) {
            Toast.makeText(this, getString(R.string.qr_unrecognized), Toast.LENGTH_SHORT).show()
            return
        }
        if (!content.startsWith("awconnect://", ignoreCase = true)) {
            Toast.makeText(this, getString(R.string.invalid_qr), Toast.LENGTH_LONG).show()
            return
        }
        applyConnectUri(Uri.parse(content))
    }

    private fun startQrScanWithPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.CAMERA),
                CAMERA_REQUEST_CODE
            )
            return
        }
        launchQrScanner()
    }

    @Suppress("DEPRECATION")
    private fun launchQrScanner() {
        try {
            val integrator = com.google.zxing.integration.android.IntentIntegrator(this)
            // 使用自定义取景页：右上角带关闭按钮
            integrator.setCaptureActivity(ScanCaptureActivity::class.java)
            integrator.setDesiredBarcodeFormats(com.google.zxing.integration.android.IntentIntegrator.QR_CODE)
            integrator.setPrompt("将控制面板上的接入二维码放入框内")
            integrator.setBeepEnabled(true)
            integrator.setOrientationLocked(true)
            integrator.initiateScan()
        } catch (e: Throwable) {
            Toast.makeText(this, getString(R.string.scan_failed, e.message), Toast.LENGTH_LONG).show()
        }
    }

    /** 底部导航切换：0 = 首页，1 = 设置 */
    private fun setupBottomNav() {
        navHome = findViewById(R.id.navHome)
        navSettings = findViewById(R.id.navSettings)
        homePage = findViewById(R.id.homePage)
        settingsPage = findViewById(R.id.settingsPage)
        navHomeIcon = findViewById(R.id.navHomeIcon)
        navSettingsIcon = findViewById(R.id.navSettingsIcon)
        navHomeText = findViewById(R.id.navHomeText)
        navSettingsText = findViewById(R.id.navSettingsText)

        navHome.setOnClickListener { switchPage(PAGE_HOME) }
        navSettings.setOnClickListener { switchPage(PAGE_SETTINGS) }

        settingsPanel = SettingsPanel(
            this,
            settingsPage,
            onOpenHistory = { showPushHistoryDialog() }
        )

        switchPage(PAGE_HOME)
    }

    private fun switchPage(page: Int) {
        if (!this::homePage.isInitialized) return
        currentPage = page
        homePage.visibility = if (page == PAGE_HOME) View.VISIBLE else View.GONE
        settingsPage.visibility = if (page == PAGE_SETTINGS) View.VISIBLE else View.GONE

        val active = AppSettings.accentActive(this)
        val inactive = ContextCompat.getColor(this, R.color.nav_inactive)
        navHomeIcon.setColorFilter(if (page == PAGE_HOME) active else inactive)
        navHomeText.setTextColor(if (page == PAGE_HOME) active else inactive)
        navSettingsIcon.setColorFilter(if (page == PAGE_SETTINGS) active else inactive)
        navSettingsText.setTextColor(if (page == PAGE_SETTINGS) active else inactive)

        if (page == PAGE_SETTINGS) {
            settingsPanel?.refresh()
        } else {
            applyAccentToConnectButton()
            updateConnectionStatus()
            updateControlPanelHint()
            syncCastButtons()
        }
    }

    private fun applyAccentToConnectButton() {
        val accentBg = android.graphics.drawable.GradientDrawable().apply {
            setColor(AppSettings.accentPrimary(this@MainActivity))
            cornerRadius = (14 * resources.displayMetrics.density).toFloat()
        }
        connectBtn.background = accentBg
    }

    @Deprecated("ZXing IntentIntegrator 仍使用 Activity 结果回调")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == SCREEN_CAPTURE_REQUEST_CODE) {
            if (resultCode == RESULT_OK && data != null) {
                val svc = Intent(this, ConnectionService::class.java).apply {
                    action = ConnectionService.ACTION_START_SCREEN
                    putExtra(ConnectionService.EXTRA_SCREEN_RESULT_CODE, resultCode)
                    putExtra(ConnectionService.EXTRA_SCREEN_RESULT_DATA, data)
                }
                startServiceCompat(svc)
                screenBtn.text = getString(R.string.stop_screen)
                Toast.makeText(this, getString(R.string.cast_started), Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, getString(R.string.screen_recording_not_authorized), Toast.LENGTH_SHORT).show()
            }
            return
        }

        val scanResult = com.google.zxing.integration.android.IntentIntegrator
            .parseActivityResult(requestCode, resultCode, data)
        if (scanResult != null) {
            if (resultCode == RESULT_OK) {
                handleScannedQrText(scanResult.contents)
            }
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
    }
    
    private fun showSpecialPermissionDialog() {
        val runtimeGranted = hasRuntimePermissions()
        val overlayGranted = LegacyCompat.canDrawOverlays(this)
        val writeSettingsGranted = LegacyCompat.canWriteSettings(this)
        val dndGranted = LegacyCompat.hasNotificationPolicyAccess(this)
        val adminGranted = isDeviceAdminActive()
        val accessibilityGranted = AwAccessibilityService.isReady()
        val backgroundLocationGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

        // 不用 setItems + setMessage：Android 7 上两者同时设置时列表不会显示。
        val labels = listOf(
            getString(R.string.permission_basic) to runtimeGranted,
            getString(R.string.background_location) to backgroundLocationGranted,
            getString(R.string.permission_overlay) to overlayGranted,
            getString(R.string.permission_write_settings) to writeSettingsGranted,
            getString(R.string.permission_dnd) to dndGranted,
            getString(R.string.permission_device_admin) to adminGranted,
            getString(R.string.permission_accessibility) to accessibilityGranted,
            getString(R.string.permission_app_details) to null
        )
        val actions = listOf<() -> Unit>(
            { requestPermissions() },
            { openAppDetailsSettings() },
            { openOverlaySettings() },
            { openWriteSettings() },
            { openDndSettings() },
            { activateDeviceAdmin() },
            { showAccessibilityGuide() },
            { openAppDetailsSettings() }
        )

        val d = resources.displayMetrics.density
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * d).toInt(), (4 * d).toInt(), (20 * d).toInt(), 0)
        }
        container.addView(TextView(this).apply {
            text = getString(R.string.permission_dialog_intro)
            textSize = 12f
            setTextColor(0xFF64748B.toInt())
            setLineSpacing(4f, 1f)
            setPadding(0, 0, 0, (8 * d).toInt())
        })
        labels.forEachIndexed { index, (label, granted) ->
            container.addView(TextView(this).apply {
                text = if (granted == null) label else "$label：${if (granted) getString(R.string.permission_granted) else getString(R.string.permission_not_granted)}"
                textSize = 15f
                setTextColor(
                    when (granted) {
                        null -> 0xFF1E293B.toInt()
                        true -> 0xFF16A34A.toInt()
                        false -> 0xFFDC2626.toInt()
                    }
                )
                setPadding(0, (13 * d).toInt(), 0, (13 * d).toInt())
                setOnClickListener {
                    permissionDialog?.dismiss()
                    actions[index]()
                }
            })
        }

        permissionDialog = android.app.AlertDialog.Builder(this)
            .setTitle(R.string.permissions)
            .setView(android.widget.ScrollView(this).apply { addView(container) })
            .setPositiveButton(R.string.close, null)
            .create()
            .also { it.show() }
    }

    private fun hasRuntimePermissions(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) return false

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        return true
    }

    private fun isBatteryOptimizationIgnored(): Boolean =
        LegacyCompat.isIgnoringBatteryOptimizations(this)

    @android.annotation.SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        if (isBatteryOptimizationIgnored()) {
            Toast.makeText(this, getString(R.string.battery_allowed), Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val intent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e: Exception) {
                openAppDetailsSettings()
                Toast.makeText(this, getString(R.string.battery_background_hint, e.message), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun openAppDetailsSettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
            Toast.makeText(
                this,
                "请检查电池/耗电管理、自启动和完全后台行为；若要开启无障碍，请点右上角 ⋮ 允许受限设置。",
                Toast.LENGTH_LONG
            ).show()
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.cannot_open_app_details, e.message), Toast.LENGTH_LONG).show()
        }
    }

    private fun openOverlaySettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.cannot_open_overlay, e.message), Toast.LENGTH_LONG).show()
        }
    }

    private fun openWriteSettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_WRITE_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.cannot_open_system_settings, e.message), Toast.LENGTH_LONG).show()
        }
    }

    private fun openDndSettings() {
        try {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.cannot_open_dnd, e.message), Toast.LENGTH_LONG).show()
        }
    }

    private fun isDeviceAdminActive(): Boolean {
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as? android.app.admin.DevicePolicyManager
        val component = android.content.ComponentName(this, AwDeviceAdminReceiver::class.java)
        return dpm?.isAdminActive(component) == true
    }

    private fun activateDeviceAdmin() {
        if (isDeviceAdminActive()) {
            Toast.makeText(this, getString(R.string.device_admin_active), Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val component = android.content.ComponentName(this, AwDeviceAdminReceiver::class.java)
            val intent = Intent(android.app.admin.DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                putExtra(android.app.admin.DevicePolicyManager.EXTRA_DEVICE_ADMIN, component)
                putExtra(
                    android.app.admin.DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                    "用于通过网页远程息屏/锁屏，不会擦除数据或修改密码。"
                )
            }
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.cannot_open_device_admin, e.message), Toast.LENGTH_LONG).show()
        }
    }

    private fun showAccessibilityGuide() {
        if (AwAccessibilityService.isReady()) {
            Toast.makeText(this, getString(R.string.accessibility_enabled), Toast.LENGTH_SHORT).show()
            openAccessibilitySettings()
            return
        }

        val message = buildString {
            append("如果开关无法打开、提示“受限设置”或“拒绝授权”，这是 Android 13+ 对非应用商店安装包的限制。\n\n")
            append("请按顺序操作：\n")
            append("1. 点“应用信息”；\n")
            append("2. 右上角 ⋮ 菜单；\n")
            append("3. 选择“允许受限设置”；\n")
            append("4. 返回本页后再点“打开无障碍设置”，找到“AW 被控端”开启。\n\n")
            append("电源菜单、最近任务、通知栏和返回键都依赖该无障碍授权；设备管理员只能用于锁屏。")
        }

        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.accessibility_guide_title)
            .setMessage(message)
            .setPositiveButton(R.string.open_accessibility_settings) { _, _ -> openAccessibilitySettings() }
            .setNeutralButton(R.string.app_info) { _, _ -> openAppDetailsSettings() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun openAccessibilitySettings() {
        val directOpened = try {
            val intent = Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS").apply {
                putExtra(
                    "android.intent.extra.COMPONENT_NAME",
                    android.content.ComponentName(this@MainActivity, AwAccessibilityService::class.java)
                )
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }

        if (!directOpened) {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (e: Exception) {
                Toast.makeText(this, getString(R.string.cannot_open_accessibility, e.message), Toast.LENGTH_LONG).show()
                return
            }
        }
        Toast.makeText(this, getString(R.string.find_app_accessibility), Toast.LENGTH_LONG).show()
    }

    private fun requestPermissions() {
        // Android 5.1 使用安装时权限，不存在运行时权限弹窗；ContextCompat 会直接返回已授予。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return

        val permissions = mutableListOf<String>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
        }

        permissions.add(Manifest.permission.ACCESS_FINE_LOCATION)
        permissions.add(Manifest.permission.RECORD_AUDIO)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            permissions.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            permissions.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        
        if (permissions.isNotEmpty()) {
            ActivityCompat.requestPermissions(
                this,
                permissions.toTypedArray(),
                NOTIFICATION_REQUEST_CODE
            )
        }
    }
    
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == CAMERA_REQUEST_CODE) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                launchQrScanner()
            } else {
                Toast.makeText(this, getString(R.string.camera_permission_required), Toast.LENGTH_LONG).show()
            }
            return
        }

        if (requestCode == AUDIO_PERMISSION_REQUEST_CODE) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                toggleAudio()
            } else {
                Toast.makeText(this, getString(R.string.mic_permission_required), Toast.LENGTH_LONG).show()
            }
            return
        }

        if (requestCode == NOTIFICATION_REQUEST_CODE) {
            val allGranted = grantResults.all { it == PackageManager.PERMISSION_GRANTED }
            if (allGranted) {
                Toast.makeText(this, getString(R.string.permissions_granted), Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, getString(R.string.some_permissions_denied), Toast.LENGTH_LONG).show()
            }
        }
    }
    
    private fun startConnectionService(serverUrl: String, connectKey: String, forceReconnect: Boolean, wsPort: Int? = null) {
        val intent = Intent(this, ConnectionService::class.java).apply {
            action = ConnectionService.ACTION_CONNECT
            putExtra(ConnectionService.EXTRA_SERVER_URL, serverUrl)
            putExtra(ConnectionService.EXTRA_CONNECT_KEY, connectKey)
            if (wsPort != null) putExtra(ConnectionService.EXTRA_WS_PORT, wsPort)
            putExtra(ConnectionService.EXTRA_FORCE_RECONNECT, forceReconnect)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }

        Toast.makeText(this, R.string.toast_connecting, Toast.LENGTH_SHORT).show()
        uiHandler.postDelayed({ updateConnectionStatus() }, 500)
    }

    private fun stopConnectionService() {
        val intent = Intent(this, ConnectionService::class.java).apply {
            action = ConnectionService.ACTION_DISCONNECT
        }
        startService(intent)
        Toast.makeText(this, R.string.toast_disconnecting, Toast.LENGTH_SHORT).show()
        uiHandler.postDelayed({ updateConnectionStatus() }, 500)
    }

    private fun updateControlPanelHint() {
        val rawUrl = serverUrlInput.text?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: getSharedPreferences("config", MODE_PRIVATE).getString("server_url", "")

        val panel = try {
            ServerConfig.panelUrl(rawUrl)
        } catch (e: Exception) {
            "http://电脑IP:8000"
        }

        controlPanelHint.text = if (ConnectionService.isConnected) {
            getString(R.string.hint_connected, panel)
        } else {
            getString(R.string.hint_controlled, panel)
        }
    }

    override fun onResume() {
        super.onResume()
        // 从界面设置返回时，背景、导航选中色、连接按钮都要跟随最新主色
        AppSettings.applyRootBackground(this)
        switchPage(currentPage)
        activeInstance = this
        updateConnectionStatus()
        updateControlPanelHint()
        settingsPanel?.refresh()
        uiHandler.post(statusRefresher)
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (currentPage == PAGE_SETTINGS) {
            switchPage(PAGE_HOME)
            return
        }
        super.onBackPressed()
    }

    override fun onPause() {
        super.onPause()
        if (activeInstance === this) activeInstance = null
        uiHandler.removeCallbacks(statusRefresher)
    }

    fun showMessageDialog(title: String, message: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            android.app.AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("知道了", null)
                .show()
        }
    }

    fun showImage(url: String, title: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread

            val imageView = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (resources.displayMetrics.heightPixels * 0.58f).toInt()
                )
                scaleType = ImageView.ScaleType.FIT_CENTER
                setBackgroundColor(0xFF0F172A.toInt())
                setPadding(12, 12, 12, 12)
                contentDescription = title
            }
            val loading = TextView(this).apply {
                text = "图片加载中..."
                setTextColor(0xFF94A3B8.toInt())
                gravity = android.view.Gravity.CENTER
                setPadding(24, 28, 24, 28)
            }
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(imageView)
                addView(loading)
            }

            val dialog = android.app.AlertDialog.Builder(this)
                .setTitle(title)
                .setView(container)
                .setPositiveButton("关闭", null)
                .setNeutralButton("保存目录") { _, _ ->
                    Toast.makeText(this, "图片保存在 Pictures/AwAgent/Images", Toast.LENGTH_LONG).show()
                }
                .create()
            dialog.show()

            Thread {
                try {
                    val connection = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                        connectTimeout = 10000
                        readTimeout = 20000
                        inputStream
                    }
                    connection.inputStream.use { input ->
                        val bitmap = BitmapFactory.decodeStream(input)
                        uiHandler.post {
                            if (!isFinishing && !isDestroyed && bitmap != null) {
                                loading.visibility = View.GONE
                                imageView.setImageBitmap(bitmap)
                            } else {
                                loading.text = "图片解码失败，文件仍会保存到手机。"
                            }
                        }
                    }
                } catch (e: Exception) {
                    uiHandler.post {
                        if (!isFinishing && !isDestroyed) {
                            loading.text = "直接显示失败：${e.message ?: "网络错误"}\n文件仍会尝试下载保存。"
                        }
                    }
                }
            }.start()
        }
    }

    private fun showPushHistoryDialog() {
        PushHistory.refreshDownloadStatuses(this)
        val records = PushHistory.getAll(this)

        val dialog = android.app.Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setContentView(R.layout.dialog_push_history)
        val metrics = resources.displayMetrics
        val dialogWidth = (metrics.widthPixels * 0.92f).toInt()
        dialog.window?.setBackgroundDrawable(
            android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
        )
        // 高度跟着条数走，最多占屏幕 80%，避免少几条时下面一大片空白
        val density = metrics.density
        val wantedHeight = (180 * density).toInt() + records.size * (90 * density).toInt()
        val maxHeight = (metrics.heightPixels * 0.80f).toInt()
        dialog.window?.setLayout(dialogWidth, wantedHeight.coerceAtMost(maxHeight))

        val listContainer = dialog.findViewById<LinearLayout>(R.id.historyList)
        val scrollView = dialog.findViewById<ScrollView>(R.id.historyScroll)
        val emptyView = dialog.findViewById<TextView>(R.id.historyEmpty)
        val countView = dialog.findViewById<TextView>(R.id.historyCount)
        val clearBtn = dialog.findViewById<androidx.appcompat.widget.AppCompatButton>(R.id.historyClear)

        if (records.isEmpty()) {
            scrollView.visibility = View.GONE
            emptyView.visibility = View.VISIBLE
            countView.text = "本机暂无记录"
            clearBtn.visibility = View.GONE
            // 空列表时不需要那么高，避免大片空白
            dialog.window?.setLayout(
                dialogWidth,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            )
        } else {
            countView.text = "共 ${records.size} 条记录"
            records.forEach { item ->
                listContainer.addView(buildHistoryRow(item, dialog))
            }
        }

        dialog.findViewById<View>(R.id.historyClose).setOnClickListener { dialog.dismiss() }

        clearBtn.setOnClickListener {
            android.app.AlertDialog.Builder(this)
                .setTitle("清空历史？")
                .setMessage("只清空本机记录列表，不会删除已经下载到手机里的文件。")
                .setPositiveButton("清空") { _, _ ->
                    PushHistory.clear(this)
                    Toast.makeText(this, "历史记录已清空", Toast.LENGTH_SHORT).show()
                    dialog.dismiss()
                }
                .setNegativeButton("取消", null)
                .show()
        }

        dialog.show()
    }

    private fun buildHistoryRow(item: org.json.JSONObject, dialog: android.app.Dialog): View {
        val row = layoutInflater.inflate(R.layout.item_history_record, null, false)
        val type = item.optString("type", "file")
        val name = item.optString("name", "未命名文件")
        val status = item.optString("status", "")
        val time = PushHistory.formatTime(item.optLong("time", 0L))
        val contentUri = item.optString("content_uri")

        row.findViewById<TextView>(R.id.typeBadge).text = PushHistory.typeLabel(type)
        row.findViewById<TextView>(R.id.nameText).text = name

        val meta = ArrayList<String>(3)
        historyFileSize(contentUri)?.let(meta::add)
        if (status.isNotBlank()) meta.add(status)
        meta.add(time)
        row.findViewById<TextView>(R.id.metaText).text = meta.joinToString(" · ")

        row.setOnClickListener {
            dialog.dismiss()
            openHistoryRecord(item)
        }
        return row
    }

    private fun historyFileSize(contentUri: String): String? {
        if (contentUri.isBlank()) return null
        val uri = runCatching { Uri.parse(contentUri) }.getOrNull() ?: return null
        try {
            contentResolver.query(
                uri,
                arrayOf(android.provider.OpenableColumns.SIZE),
                null, null, null
            )?.use { cursor ->
                val index = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                if (cursor.moveToFirst() && index >= 0 && !cursor.isNull(index)) {
                    return formatFileSize(cursor.getLong(index))
                }
            }
        } catch (_: Exception) {
            // Android 5.x 的下载器给的是 file:// 地址，没有 ContentProvider 可查，走下面的文件大小兜底
        }
        val path = uri.path ?: return null
        val file = java.io.File(path)
        return if (file.exists() && file.length() > 0) formatFileSize(file.length()) else null
    }

    private fun formatFileSize(bytes: Long): String = when {
        bytes >= 1073741824 -> String.format("%.2f GB", bytes / 1073741824.0)
        bytes >= 1048576 -> String.format("%.2f MB", bytes / 1048576.0)
        bytes >= 1024 -> String.format("%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    // 手机没有可靠 MIME 时按扩展名补全，避免笼统类型导致找不到能打开的应用
    private fun guessMimeType(fileName: String): String? = OpenFileCompat.guessMime(fileName)

    private fun openDownloadsList() {
        try {
            startActivity(
                Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
        }
    }

    private fun openHistoryRecord(item: org.json.JSONObject) {
        val downloadId = item.optLong("download_id", -1L)
        val name = item.optString("name", "")

        // 在线播放/预览记录没有本地文件，能拿到源地址就用浏览器打开
        val localUri = item.optString("content_uri")
            .takeIf { it.isNotBlank() }
            ?.let { runCatching { Uri.parse(it) }.getOrNull() }

        // 记录里已经有本地文件地址时直接打开，不再纠结下载器 ID
        if (localUri != null && tryOpenWithMime(localUri, name, null)) return

        if (downloadId < 0) {
            val url = item.optString("url", "")
            if (url.startsWith("http", ignoreCase = true)) {
                val webIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (runCatching { startActivity(webIntent) }.isSuccess) return
            }
            Toast.makeText(
                this,
                "这条只是在线播放/预览记录，手机里没有保存对应文件。",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val dm = getSystemService(DOWNLOAD_SERVICE) as android.app.DownloadManager
        var successful = false
        var savedUri: Uri? = localUri

        try {
            dm.query(android.app.DownloadManager.Query().setFilterById(downloadId))?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val statusIndex = cursor.getColumnIndex(android.app.DownloadManager.COLUMN_STATUS)
                    val uriIndex = cursor.getColumnIndex(android.app.DownloadManager.COLUMN_LOCAL_URI)
                    val status = if (statusIndex >= 0) cursor.getInt(statusIndex) else -1
                    successful = status == android.app.DownloadManager.STATUS_SUCCESSFUL
                    if (uriIndex >= 0) {
                        cursor.getString(uriIndex)?.takeIf { it.isNotBlank() }?.let {
                            savedUri = Uri.parse(it)
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }

        if (!successful && savedUri == null) {
            Toast.makeText(this, "文件还在下载、已暂停或下载失败，正在打开系统下载列表。", Toast.LENGTH_LONG).show()
            openDownloadsList()
            return
        }

        val uri = savedUri
            ?: runCatching { dm.getUriForDownloadedFile(downloadId) }.getOrNull()
        if (uri == null) {
            Toast.makeText(this, "系统下载器没有返回文件地址，正在打开下载列表。", Toast.LENGTH_LONG).show()
            openDownloadsList()
            return
        }

        val dmMime = runCatching { dm.getMimeTypeForDownloadedFile(downloadId) }.getOrNull()
        if (tryOpenWithMime(uri, name, dmMime)) return

        val typeText = guessMimeType(name) ?: dmMime?.takeIf { it.isNotBlank() } ?: "未知类型"
        Toast.makeText(
            this,
            "手机上没有能打开 $typeText 的应用。可以装一个对应的播放器或阅读器，也可以到系统下载列表里查看。",
            Toast.LENGTH_LONG
        ).show()
        openDownloadsList()
    }

    /** 依次尝试 下载器给的 MIME → 按扩展名猜的 MIME → 任意类型，成功打开返回 true。 */
    private fun tryOpenWithMime(uri: Uri, fileName: String, dmMime: String?): Boolean =
        OpenFileCompat.tryOpen(this, uri, fileName, dmMime)

    private fun toggleScreenCast() {
        if (ConnectionService.isScreenCasting) {
            val svc = Intent(this, ConnectionService::class.java).apply {
                action = ConnectionService.ACTION_STOP_SCREEN
            }
            startServiceCompat(svc)
            screenBtn.text = getString(R.string.start_screen)
            Toast.makeText(this, "已停止投屏", Toast.LENGTH_SHORT).show()
            return
        }

        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.LOLLIPOP) {
            Toast.makeText(this, "系统版本过低，不支持投屏", Toast.LENGTH_LONG).show()
            return
        }
        if (!ConnectionService.isConnected) {
            Toast.makeText(this, "请先连接服务器，再开始投屏", Toast.LENGTH_SHORT).show()
            return
        }

        try {
            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE)
                as android.media.projection.MediaProjectionManager
            @Suppress("DEPRECATION")
            startActivityForResult(
                mpm.createScreenCaptureIntent(),
                SCREEN_CAPTURE_REQUEST_CODE
            )
        } catch (e: Exception) {
            Toast.makeText(this, "无法申请录屏权限：${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun toggleAudio() {
        if (ConnectionService.isAudioStreaming) {
            val svc = Intent(this, ConnectionService::class.java).apply {
                action = ConnectionService.ACTION_STOP_AUDIO
            }
            startServiceCompat(svc)
            audioBtn.text = getString(R.string.audio_stream)
            Toast.makeText(this, "已停止声音回传", Toast.LENGTH_SHORT).show()
            return
        }

        if (!ConnectionService.isConnected) {
            Toast.makeText(this, "请先连接服务器，再开始声音回传", Toast.LENGTH_SHORT).show()
            return
        }

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M &&
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(android.Manifest.permission.RECORD_AUDIO),
                AUDIO_PERMISSION_REQUEST_CODE
            )
            return
        }

        startServiceCompat(Intent(this, ConnectionService::class.java).apply {
            action = ConnectionService.ACTION_START_AUDIO
        })
        audioBtn.text = getString(R.string.stop_audio)
        val hint = if (ConnectionService.isScreenCasting && android.os.Build.VERSION.SDK_INT >= 29) {
            "开始内录手机声音，面板「声音回传」里听"
        } else {
            "开始回传麦克风声音，面板「声音回传」里听"
        }
        Toast.makeText(this, hint, Toast.LENGTH_SHORT).show()
    }

    private fun startServiceCompat(intent: Intent) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (e: Exception) {
            Toast.makeText(this, "启动服务失败：${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun updateConnectionStatus() {
        if (ConnectionService.isConnected) {
            val operator = ConnectionService.lastOperatorName
            val avatar = ConnectionService.lastOperatorAvatar
            statusText.text = if (operator.isNotBlank()) getString(R.string.status_connected_operator, operator) else getString(R.string.status_connected)
            statusText.setTextColor(ContextCompat.getColor(this, android.R.color.holo_green_light))
            statusDot.setBackgroundResource(R.drawable.status_dot_green)
            applyOperatorAvatar(avatar, operator.isNotBlank())
            connectBtn.text = getString(R.string.disconnect)
            startServiceBtn.text = getString(R.string.reconnect)
        } else {
            statusText.text = getString(R.string.status_disconnected)
            statusText.setTextColor(ContextCompat.getColor(this, android.R.color.holo_red_light))
            statusDot.setBackgroundResource(R.drawable.status_dot_red)
            applyOperatorAvatar("", false)
            connectBtn.text = getString(R.string.connect)
            startServiceBtn.text = getString(R.string.reconnect)
        }
    }

    /** 控制者头像：上传的图片转成圆形显示，emoji 直接当文字显示 */
    private fun applyOperatorAvatar(avatar: String, show: Boolean) {
        if (!show || avatar.isBlank()) {
            operatorAvatarBox.visibility = View.GONE
            return
        }
        operatorAvatarBox.visibility = View.VISIBLE
        if (avatar.startsWith("data:image")) {
            try {
                val base64 = avatar.substringAfter("base64,", "")
                val bytes = android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (bmp != null) {
                    val round = androidx.core.graphics.drawable.RoundedBitmapDrawableFactory
                        .create(resources, bmp)
                    round.isCircular = true
                    operatorAvatarImage.setImageDrawable(round)
                    operatorAvatarImage.visibility = View.VISIBLE
                    operatorAvatarText.visibility = View.GONE
                    return
                }
            } catch (_: Exception) { /* 解码失败就退回 emoji */ }
            operatorAvatarText.text = "🦊"
            operatorAvatarText.visibility = View.VISIBLE
            operatorAvatarImage.visibility = View.GONE
        } else {
            operatorAvatarText.text = avatar
            operatorAvatarText.visibility = View.VISIBLE
            operatorAvatarImage.visibility = View.GONE
        }
    }
}
