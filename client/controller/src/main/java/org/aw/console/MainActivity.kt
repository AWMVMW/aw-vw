@file:Suppress("DEPRECATION")

package org.aw.console

import android.annotation.SuppressLint
import android.Manifest
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.text.InputType
import android.util.Base64
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.Toast
import org.json.JSONArray
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import com.google.zxing.integration.android.IntentIntegrator
import com.google.zxing.integration.android.IntentResult
import java.io.File
import java.io.FileOutputStream

/**
 * 独立控制端：用 WebView 承载服务端单文件面板。
 * 登录态由面板写入 localStorage / Cookie，开启 DOM 存储后可长期保留。
 */
class MainActivity : AppCompatActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppSettings.wrap(newBase))
    }

    private lateinit var webView: WebView
    private lateinit var progressBar: ProgressBar
    private lateinit var errorView: View
    private lateinit var setupView: View
    private lateinit var toolbar: MaterialToolbar
    private lateinit var collapseArrow: ImageView
    private lateinit var topBarFrame: FrameLayout
    private var currentServerUrl: String = ""

    private val prefs by lazy { getSharedPreferences(PREFS_NAME, MODE_PRIVATE) }

    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var lastBackPressed = 0L
    private var localRetryAttempts = 0

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback
        filePathCallback = null
        if (callback == null) return@registerForActivityResult
        val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        callback.onReceiveValue(uris)
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Diagnostics.init(this)
        setContentView(R.layout.activity_main)

        toolbar = findViewById(R.id.toolbar)
        collapseArrow = findViewById(R.id.collapseArrow)
        topBarFrame = findViewById(R.id.topBarFrame)
        progressBar = findViewById(R.id.progressBar)
        errorView = findViewById(R.id.errorView)
        setupView = findViewById(R.id.setupView)
        webView = findViewById(R.id.webView)
        setupToolbarCollapse()

        toolbar.inflateMenu(R.menu.menu_controller)
        toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_refresh -> {
                    webView.reload()
                    true
                }
                R.id.action_server -> {
                    showServerPicker()
                    true
                }
                R.id.action_clear -> {
                    clearWebData()
                    true
                }
                R.id.action_history -> {
                    showDownloadHistory()
                    true
                }
                R.id.action_about -> {
                    startActivity(Intent(this, AboutActivity::class.java))
                    true
                }
                else -> false
            }
        }

        findViewById<View>(R.id.btnRetry).setOnClickListener { webView.reload() }
        findViewById<View>(R.id.btnEditServer).setOnClickListener { showServerPicker() }
        findViewById<View>(R.id.btnSetupServer).setOnClickListener { showServerPicker() }

        configureWebView()

        startLocalServer()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                    return
                }
                val now = System.currentTimeMillis()
                if (now - lastBackPressed < BACK_EXIT_INTERVAL_MS) {
                    finish()
                } else {
                    lastBackPressed = now
                    Toast.makeText(
                        this@MainActivity,
                        R.string.back_exit_again,
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        })

        handleDeepLink(intent)
        launchDefaultServer()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLink(intent)
    }

    /** 深链 awconsole://connect?server=192.168.1.1:8000：取出服务端地址直接接入。 */
    private fun handleDeepLink(intent: Intent?) {
        val data = intent?.data ?: return
        if (!"awconsole".equals(data.scheme, ignoreCase = true)) return
        val server = data.getQueryParameter("server")?.trim().orEmpty()
        if (server.isBlank()) return
        val normalized = normalizeUrl(server)
        if (normalized.isBlank()) return
        saveServerUrl(normalized)
    }

    private fun startScan() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
            return
        }
        launchScanner()
    }

    @Suppress("DEPRECATION")
    private fun launchScanner() {
        val integrator = IntentIntegrator(this)
        integrator.setCaptureActivity(ScanCaptureActivity::class.java)
        integrator.setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
        integrator.setPrompt(getString(R.string.scan_prompt))
        integrator.setBeepEnabled(true)
        integrator.setOrientationLocked(true)
        integrator.initiateScan()
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val result: IntentResult? = IntentIntegrator.parseActivityResult(requestCode, resultCode, data)
        if (result != null) {
            handleScannedText(result.contents)
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                launchScanner()
            } else {
                Toast.makeText(this, R.string.camera_permission_required, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun handleScannedText(text: String?) {
        val content = text?.trim().orEmpty()
        if (content.isBlank()) return
        val normalized = extractServerUrl(content)
        if (normalized.isBlank()) {
            Toast.makeText(this, R.string.scan_unrecognized, Toast.LENGTH_LONG).show()
            return
        }
        saveServerUrl(normalized)
        loadCurrentServer()
    }

    /** 扫码内容兼容 awconsole 深链与纯 URL / IP:端口。 */
    private fun extractServerUrl(content: String): String {
        val uri = runCatching { Uri.parse(content) }.getOrNull()
        if (uri != null && "awconsole".equals(uri.scheme, ignoreCase = true)) {
            uri.getQueryParameter("server")?.let { return normalizeUrl(it) }
        }
        return normalizeUrl(content)
    }

    private fun currentUrl(): String =
        historyList().firstOrNull() ?: (prefs.getString(KEY_SERVER_URL, "") ?: "")

    /** 解析历史地址列表；首次安装或历史损坏时回退到旧单条配置。 */
    private fun historyList(): List<String> {
        val raw = prefs.getString(KEY_SERVER_HISTORY, "") ?: ""
        if (raw.isBlank()) {
            val legacy = prefs.getString(KEY_SERVER_URL, "") ?: ""
            return if (legacy.isBlank()) emptyList() else listOf(legacy)
        }
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { arr.getString(it) }.filter { it.isNotBlank() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** 新地址去重后置顶，最多保留 MAX_HISTORY 条，并同步到当前地址。 */
    private fun saveServerUrl(normalized: String) {
        val rest = historyList().filter { !it.equals(normalized, ignoreCase = true) }
        val updated = (listOf(normalized) + rest).take(MAX_HISTORY)
        prefs.edit()
            .putString(KEY_SERVER_HISTORY, JSONArray(updated).toString())
            .putString(KEY_SERVER_URL, normalized)
            .apply()
    }

    private fun switchToServer(normalized: String) {
        prefs.edit().putString(KEY_SERVER_URL, normalized).apply()
        loadCurrentServer()
    }

    private fun loadCurrentServer() {
        val raw = currentUrl()
        val url = if (raw.isBlank()) localServerUrl() else normalizeUrl(raw)
        currentServerUrl = url
        applyToolbarState()
        errorView.visibility = View.GONE
        setupView.visibility = View.GONE
        webView.loadUrl(url)
    }

    /** 顶栏可整条收起：折叠成窄呼出条给 WebView 让出空间，展开时显示标题与服务端地址端口。 */
    private fun setupToolbarCollapse() {
        applyToolbarState()
    }

    private fun toggleToolbar() {
        val collapsed = !prefs.getBoolean(KEY_TITLE_COLLAPSED, false)
        prefs.edit().putBoolean(KEY_TITLE_COLLAPSED, collapsed).apply()
        applyToolbarState()
    }

    private fun applyToolbarState() {
        val collapsed = prefs.getBoolean(KEY_TITLE_COLLAPSED, false)
        val lp = toolbar.layoutParams
        if (collapsed) {
            lp.height = dpToPx(COLLAPSED_HEIGHT_DP)
            toolbar.title = ""
            toolbar.subtitle = ""
            collapseArrow.setImageResource(R.drawable.ic_arrow_down)
        } else {
            lp.height = dpToPx(EXPANDED_HEIGHT_DP)
            if (isLocalTarget()) {
                val port = org.aw.console.server.LocalServerManager.get().port
                toolbar.title = getString(R.string.local_server_title)
                toolbar.subtitle = "127.0.0.1:$port"
            } else {
                toolbar.title = displayHost(currentServerUrl)
                toolbar.subtitle = getString(R.string.info_remote_detail)
            }
            collapseArrow.setImageResource(R.drawable.ic_arrow_up)
        }
        toolbar.minimumHeight = 0
        toolbar.layoutParams = lp
        toolbar.requestLayout()
        toolbar.contentInsetStartWithNavigation = 0

        val frameLp = topBarFrame.layoutParams
        frameLp.height = lp.height
        topBarFrame.layoutParams = frameLp
        topBarFrame.requestLayout()

        val arrowLp = collapseArrow.layoutParams as FrameLayout.LayoutParams
        arrowLp.gravity = if (collapsed) {
            Gravity.CENTER
        } else {
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        }
        collapseArrow.layoutParams = arrowLp

        bindTapToToggle()
    }

    /** 折叠开关只挂在居中箭头上；整栏不监听，避免拦掉右侧三点菜单的点击。 */
    private fun bindTapToToggle() {
        collapseArrow.setOnClickListener { toggleToolbar() }
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()

    /** 远程地址展示用 host:port（缺省端口不补）。 */
    private fun displayHost(url: String): String {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return url
        val host = uri.host ?: return url
        return if (uri.port > 0) "$host:${uri.port}" else host
    }

    private fun startLocalServer() {
        ContextCompat.startForegroundService(
            this, Intent(this, org.aw.console.server.LocalServerService::class.java)
        )
    }

    private fun localServerUrl(): String =
        "http://127.0.0.1:${org.aw.console.server.LocalServerManager.get().port}"

    /** 有已保存的远程地址就直连；否则等待内嵌本地服务就绪后加载。 */
    private fun launchDefaultServer() {
        if (currentUrl().isBlank()) loadLocalWhenReady() else loadCurrentServer()
    }

    private fun isLocalTarget(): Boolean {
        val raw = currentUrl()
        if (raw.isBlank()) return true
        val host = Uri.parse(raw).host ?: return false
        return host == "127.0.0.1" || host == "localhost"
    }

    private fun loadLocalWhenReady() {
        val manager = org.aw.console.server.LocalServerManager.get()
        if (manager.isRunning) {
            loadCurrentServer()
            return
        }
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        var attempts = 0
        val runnable = object : Runnable {
            override fun run() {
                if (manager.isRunning || attempts++ >= 10) {
                    loadCurrentServer()
                } else {
                    handler.postDelayed(this, 200)
                }
            }
        }
        handler.postDelayed(runnable, 150)
    }

    /** 尚未配置服务器地址：不加载 WebView，显示填写引导页。 */
    private fun showSetupGuide() {
        progressBar.visibility = View.GONE
        errorView.visibility = View.GONE
        setupView.visibility = View.VISIBLE
    }

    /** 非面板同源、或地图 App 深链等 scheme，判定为外部链接，交给系统打开。 */
    private fun isExternalLink(url: Uri): Boolean {
        val scheme = url.scheme ?: return false
        if (scheme.equals("javascript", true) || scheme.equals("about", true) ||
            scheme.equals("data", true)
        ) return false
        if (!scheme.equals("http", true) && !scheme.equals("https", true)) return true
        val panelHost = Uri.parse(currentUrl()).host ?: return false
        val urlHost = url.host ?: return false
        return !urlHost.equals(panelHost, ignoreCase = true)
    }

    private fun openExternal(url: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Toast.makeText(this, R.string.cannot_open_external, Toast.LENGTH_SHORT).show()
        }
    }

    /** 从 Content-Disposition 解析文件名，兜底取路径末段，再兜底时间戳。 */
    private fun pickDownloadFileName(cd: String?, uri: Uri): String {
        if (!cd.isNullOrBlank()) {
            Regex("filename\\*\\s*=\\s*UTF-8''([^;]+)", RegexOption.IGNORE_CASE).find(cd)
                ?.groupValues?.getOrNull(1)?.let { return Uri.decode(it) }
            Regex("filename\\s*=\\s*\"?([^;\" ]+)", RegexOption.IGNORE_CASE).find(cd)
                ?.groupValues?.getOrNull(1)?.let { return it }
        }
        uri.lastPathSegment?.takeIf { it.isNotBlank() }?.let { return it }
        return "download-${System.currentTimeMillis()}"
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        val settings = webView.settings
        WebView.setWebContentsDebuggingEnabled(true)
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true
        // 投屏声音 / 提示音不应要求用户先点一下页面
        settings.mediaPlaybackRequiresUserGesture = false
        settings.javaScriptCanOpenWindowsAutomatically = true
        // 投屏/手势页禁用捏合缩放，避免误触缩放干扰操作；文字保持默认倍率
        settings.setSupportZoom(false)
        settings.builtInZoomControls = false
        settings.displayZoomControls = false
        settings.textZoom = 100
        settings.setSupportMultipleWindows(true)
        // UA 带上控制端标识，便于服务端/面板识别来源
        settings.userAgentString = (settings.userAgentString ?: "") + " AWConsole"

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        webView.addJavascriptInterface(ShellBridge(), "AWConsoleBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url ?: return false
                if (isExternalLink(url)) {
                    openExternal(url)
                    return true
                }
                return false
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                Log.d("AWConsole", "onPageStarted: $url")
                errorView.visibility = View.GONE
                progressBar.visibility = View.VISIBLE
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                progressBar.visibility = View.GONE
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: android.webkit.WebResourceError?
            ) {
                Log.d("AWConsole", "onReceivedError: ${request?.url} code=${error?.errorCode} ${error?.description}")
                if (request?.isForMainFrame == true) {
                    if (isLocalTarget() && localRetryAttempts < 2) {
                        localRetryAttempts++
                        android.os.Handler(android.os.Looper.getMainLooper())
                            .postDelayed({ webView.reload() }, 300)
                    } else {
                        showConnectError()
                    }
                }
            }

            @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
            override fun onReceivedError(
                view: WebView?,
                errorCode: Int,
                description: String?,
                failingUrl: String?
            ) {
                showConnectError()
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: android.os.Message?
            ): Boolean {
                val urlText = view?.hitTestResult?.extra
                if (!urlText.isNullOrBlank()) {
                    val uri = Uri.parse(urlText)
                    if (isExternalLink(uri)) {
                        openExternal(uri)
                        return true
                    }
                }
                return false
            }

            override fun onConsoleMessage(consoleMessage: android.webkit.ConsoleMessage?): Boolean {
                Log.d("AWConsole", "console[${consoleMessage?.messageLevel()}]: ${consoleMessage?.message()} @${consoleMessage?.lineNumber()} ${consoleMessage?.sourceId()}")
                return true
            }

            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progressBar.progress = newProgress
                progressBar.visibility =
                    if (newProgress in 1..99) View.VISIBLE else View.GONE
            }

            override fun onShowFileChooser(
                webView: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                // 上一次选择器未回调时先释放，避免新请求被阻塞
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback

                val intent = params?.createIntent() ?: return run {
                    filePathCallback = null
                    callback?.onReceiveValue(null)
                    false
                }
                return try {
                    fileChooserLauncher.launch(Intent.createChooser(intent, getString(R.string.file_chooser_title)))
                    true
                } catch (e: Exception) {
                    filePathCallback = null
                    callback?.onReceiveValue(null)
                    false
                }
            }
        }

        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            try {
                val uri = Uri.parse(url)
                val fileName = pickDownloadFileName(contentDisposition, uri)
                val request = DownloadManager.Request(uri).apply {
                    setMimeType(mimeType)
                    addRequestHeader("User-Agent", userAgent)
                    setTitle(fileName)
                    setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                }
                val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
                val downloadId = dm.enqueue(request)
                DownloadHistory.add(
                    this, fileName,
                    status = DownloadHistory.STATUS_QUEUED,
                    url = url,
                    downloadId = downloadId
                )
                Toast.makeText(this, R.string.download_started, Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, R.string.download_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showConnectError() {
        progressBar.visibility = View.GONE
        errorView.visibility = View.VISIBLE
    }

    /** 列出历史地址可直接切换，另提供扫码添加与手动输入。 */
    private fun showServerPicker() {
        val history = historyList()
        val labels = mutableListOf<String>(getString(R.string.server_local))
        labels += history.map { hostOf(it) }
        labels.add(getString(R.string.server_scan))
        labels.add(getString(R.string.server_add_other))
        AlertDialog.Builder(this)
            .setTitle(R.string.server_title)
            .setItems(labels.toTypedArray()) { _, which ->
                when (which) {
                    0 -> switchToLocal()
                    history.size + 1 -> startScan()
                    history.size + 2 -> showServerInputDialog()
                    else -> switchToServer(history[which - 1])
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** 清空已保存的远程地址，切回手机本机内嵌服务端。 */
    private fun switchToLocal() {
        prefs.edit()
            .remove(KEY_SERVER_URL)
            .remove(KEY_SERVER_HISTORY)
            .apply()
        loadCurrentServer()
    }

    private fun showServerInputDialog() {
        val editText = EditText(this).apply {
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            hint = getString(R.string.server_hint)
            setText(currentUrl())
            setSelection(text.length)
        }
        val horizontalPadding = (20 * resources.displayMetrics.density).toInt()
        val container = FrameLayout(this).apply {
            addView(
                editText,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    leftMargin = horizontalPadding
                    rightMargin = horizontalPadding
                }
            )
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.server_title)
            .setView(container)
            .setPositiveButton(R.string.ok) { _, _ ->
                val normalized = normalizeUrl(editText.text.toString())
                if (normalized.isBlank()) {
                    Toast.makeText(this, R.string.server_url_required, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                saveServerUrl(normalized)
                loadCurrentServer()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun clearWebData() {
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        WebStorage.getInstance().deleteAllData()
        webView.clearCache(true)
        webView.clearFormData()
        Toast.makeText(this, R.string.cleared, Toast.LENGTH_SHORT).show()
        loadCurrentServer()
    }

    /** 列出壳内下载过的文件，点击用对应应用打开；可清空本机记录。 */
    private fun showDownloadHistory() {
        DownloadHistory.refreshDownloadStatuses(this)
        val records = DownloadHistory.getAll(this)
        if (records.isEmpty()) {
            Toast.makeText(this, R.string.history_empty, Toast.LENGTH_SHORT).show()
            return
        }

        val labels = records.map { item ->
            val type = DownloadHistory.typeLabel(this, item.optString("type", "file"))
            val name = item.optString("name", getString(R.string.unnamed_file))
            val meta = listOf(DownloadHistory.statusLabel(this, item.optString("status", "")), DownloadHistory.formatTime(item.optLong("time", 0L)))
                .filter { it.isNotBlank() }
                .joinToString(" · ")
            "[$type] $name\n$meta"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle(getString(R.string.history_count, records.size))
            .setItems(labels) { _, which -> openHistoryRecord(records[which]) }
            .setNeutralButton(R.string.history_clear) { _, _ -> confirmClearHistory() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmClearHistory() {
        AlertDialog.Builder(this)
            .setTitle(R.string.history_clear_confirm)
            .setMessage(R.string.history_clear_hint)
            .setPositiveButton(R.string.history_clear) { _, _ ->
                DownloadHistory.clear(this)
                Toast.makeText(this, R.string.history_cleared, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun openHistoryRecord(item: org.json.JSONObject) {
        val name = item.optString("name", "")
        val location = item.optString("content_uri").ifBlank { item.optString("location") }
        val downloadId = item.optLong("download_id", -1L)

        if (location.isNotBlank()) {
            val uri = runCatching { Uri.parse(location) }.getOrNull()
            if (uri != null && OpenFileCompat.tryOpen(this, uri, name)) return
        }

        if (downloadId >= 0) {
            val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
            var savedUri: Uri? = null
            var successful = false
            try {
                dm.query(DownloadManager.Query().setFilterById(downloadId))?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val statusIndex = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
                        val uriIndex = cursor.getColumnIndex(DownloadManager.COLUMN_LOCAL_URI)
                        if (statusIndex >= 0) successful = cursor.getInt(statusIndex) == DownloadManager.STATUS_SUCCESSFUL
                        if (uriIndex >= 0) {
                            cursor.getString(uriIndex)?.takeIf { it.isNotBlank() }?.let { savedUri = Uri.parse(it) }
                        }
                    }
                }
            } catch (_: Exception) {
            }
            if (successful || savedUri != null) {
                val uri = savedUri ?: runCatching { dm.getUriForDownloadedFile(downloadId) }.getOrNull()
                if (uri != null && OpenFileCompat.tryOpen(this, uri, name)) return
            }
            Toast.makeText(this, R.string.no_app_for_file, Toast.LENGTH_LONG).show()
            openSystemDownloads()
            return
        }

        val url = item.optString("url", "")
        if (url.startsWith("http", ignoreCase = true)) {
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.onFailure { Toast.makeText(this, R.string.no_app_for_file, Toast.LENGTH_LONG).show() }
            return
        }

        Toast.makeText(this, R.string.no_app_for_file, Toast.LENGTH_LONG).show()
    }

    private fun openSystemDownloads() {
        try {
            startActivity(
                Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
        }
    }

    /** 补全协议、去掉路径，只保留 scheme://host[:port]，避免把面板子路径当成站点根。 */
    private fun normalizeUrl(input: String?): String {
        var raw = (input ?: "").trim()
        if (raw.isEmpty()) return ""
        if (!raw.contains("://")) raw = "http://$raw"
        return try {
            val uri = Uri.parse(raw)
            val host = uri.host
            if (host.isNullOrBlank()) {
                raw.trimEnd('/')
            } else {
                val scheme = uri.scheme ?: "http"
                val port = if (uri.port > 0) ":${uri.port}" else ""
                "$scheme://$host$port"
            }
        } catch (_: Exception) {
            raw.trimEnd('/')
        }
    }

    private fun hostOf(url: String): String = Uri.parse(url).host ?: url

    override fun onDestroy() {
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.destroy()
        super.onDestroy()
    }

    /** 面板在壳内导出 blob（CSV/ZIP）时，经 JS 桥把 base64 传回原生写到下载目录。 */
    inner class ShellBridge {
        @JavascriptInterface
        fun saveFile(base64: String, fileName: String, @Suppress("UNUSED_PARAMETER") mime: String) {
            Thread {
                try {
                    val bytes = Base64.decode(base64, Base64.DEFAULT)
                    val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    val safeName = fileName.ifBlank { "download-${System.currentTimeMillis()}" }
                    val file = File(dir, safeName)
                    file.parentFile?.mkdirs()
                    FileOutputStream(file).use { it.write(bytes) }
                    DownloadHistory.add(
                        this@MainActivity, safeName,
                        location = file.absolutePath,
                        status = DownloadHistory.STATUS_SUCCESS
                    )
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, R.string.download_started, Toast.LENGTH_LONG).show()
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, R.string.download_failed, Toast.LENGTH_LONG).show()
                    }
                }
            }.start()
        }
    }

    companion object {
        private const val PREFS_NAME = "controller_prefs"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_SERVER_HISTORY = "server_history"
        private const val KEY_TITLE_COLLAPSED = "title_collapsed"
        private const val EXPANDED_HEIGHT_DP = 44
        private const val COLLAPSED_HEIGHT_DP = 22
        private const val MAX_HISTORY = 5
        private const val REQ_CAMERA = 49381
        private const val BACK_EXIT_INTERVAL_MS = 2000L
    }
}
