package org.aw.console

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 关于页：版本信息、检查更新（OTA）、意见反馈、许可与隐私说明。
 * 外观走 DayNight 语义色，背景/文字随系统深浅色切换。
 */
class AboutActivity : AppCompatActivity() {

    private val handler = Handler(Looper.getMainLooper())
    private var otaDownloadId = -1L
    private var otaApkFile: File? = null

    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
            val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
            if (id == otaDownloadId) {
                handler.postDelayed({ installApk() }, 400)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(createContentView())
        runCatching {
            ContextCompat.registerReceiver(
                this,
                downloadReceiver,
                IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
                ContextCompat.RECEIVER_EXPORTED
            )
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { unregisterReceiver(downloadReceiver) }
    }

    private fun createContentView(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(colorBg)
            isFillViewport = true
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(32))
        }
        scroll.addView(container)

        container.addView(createHeader())
        container.addView(createUpdateCard())
        container.addView(createFeedbackCard())
        container.addView(createMetaBlock())

        return scroll
    }

    private fun createHeader(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(18))
        }
        val icon = TextView(this).apply {
            text = "🖥️"
            textSize = 30f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(58), dp(58)).apply { marginEnd = dp(14) }
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = getString(R.string.app_name)
            setTextColor(colorText)
            textSize = 21f
            paint.isFakeBoldText = true
        })
        texts.addView(TextView(this).apply {
            text = getString(R.string.about_desc)
            setTextColor(colorMuted)
            textSize = 13f
            setPadding(0, dp(4), 0, 0)
        })
        texts.addView(TextView(this).apply {
            text = "v${versionName()} (${versionCode()})"
            setTextColor(colorMuted)
            textSize = 11f
            setPadding(0, dp(5), 0, 0)
        })
        row.addView(icon)
        row.addView(texts)
        return row
    }

    private fun createUpdateCard(): View {
        val card = card()
        card.addView(row(
            "🔄",
            getString(R.string.about_check_update),
            getString(R.string.about_check_update_summary),
            onClick = ::checkUpdate
        ))
        card.addView(divider())
        val keptAlive = org.aw.console.server.BatteryHelper.isIgnoringOptimizations(this)
        card.addView(row(
            "⚡",
            getString(R.string.about_keepalive),
            if (keptAlive) getString(R.string.about_keepalive_on)
            else getString(R.string.about_keepalive_summary),
            onClick = ::showKeepAlive
        ))
        return card
    }

    private fun showKeepAlive() {
        if (org.aw.console.server.BatteryHelper.isIgnoringOptimizations(this)) {
            Toast.makeText(this, R.string.about_keepalive_on, Toast.LENGTH_SHORT).show()
            return
        }
        val ok = org.aw.console.server.BatteryHelper.requestIgnore(this)
        if (!ok) {
            Toast.makeText(this, R.string.about_keepalive_summary, Toast.LENGTH_SHORT).show()
        }
    }

    private fun createFeedbackCard(): View {
        val card = card()
        card.addView(row(
            "✉️",
            getString(R.string.about_feedback),
            getString(R.string.about_feedback_summary),
            onClick = ::showFeedbackMenu
        ))
        card.addView(divider())
        card.addView(row(
            "🐙",
            getString(R.string.about_source),
            getString(R.string.about_source_summary),
            onClick = ::openGithub
        ))
        card.addView(divider())
        card.addView(row(
            "📄",
            getString(R.string.about_license),
            getString(R.string.about_license_summary),
            onClick = { showLongText(getString(R.string.about_license), LICENSE_TEXT) }
        ))
        card.addView(divider())
        card.addView(row(
            "🔒",
            getString(R.string.about_privacy),
            getString(R.string.about_privacy_summary),
            onClick = { showLongText(getString(R.string.about_privacy), PRIVACY_TEXT) }
        ))
        return card
    }

    private fun createMetaBlock(): View {
        val meta = TextView(this).apply {
            text = buildMetaText()
            setTextColor(colorMuted)
            textSize = 12f
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(4), dp(14), dp(4), 0)
        }
        return meta
    }

    private fun card(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground()
            setPadding(dp(16), dp(4), dp(16), dp(4))
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(18) }
        }
        return card
    }

    private fun row(
        icon: String,
        title: String,
        summary: String?,
        onClick: () -> Unit
    ): View {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setBackgroundResource(selectableItem())
            setPadding(0, dp(13), 0, dp(13))
            setOnClickListener { onClick() }
        }
        layout.addView(TextView(this).apply {
            text = icon
            textSize = 20f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(14) }
        })
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(this).apply {
            text = title
            setTextColor(colorText)
            textSize = 15f
        })
        if (!summary.isNullOrBlank()) {
            texts.addView(TextView(this).apply {
                text = summary
                setTextColor(colorMuted)
                textSize = 12f
                setLineSpacing(dp(2).toFloat(), 1f)
                setPadding(0, dp(3), dp(10), 0)
            })
        }
        layout.addView(texts)
        layout.addView(TextView(this).apply {
            text = "›"
            setTextColor(colorMuted)
            textSize = 23f
        })
        return layout
    }

    private fun divider(): View = View(this).apply {
        setBackgroundColor(colorDivider)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
    }

    private fun showFeedbackMenu() {
        val items = arrayOf(
            getString(R.string.about_copy_info),
            getString(R.string.about_email)
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.about_feedback)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        Diagnostics.copyDeviceInfo(this, currentServer())
                        Toast.makeText(this, R.string.device_info_copied, Toast.LENGTH_SHORT).show()
                    }
                    1 -> Diagnostics.shareFeedbackEmail(this, currentServer())
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun openGithub() {
        val url = BuildConfig.GITHUB_URL
        if (url.isBlank()) {
            Toast.makeText(this, R.string.source_pending, Toast.LENGTH_SHORT).show()
            return
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.cannot_open_link, e.message), Toast.LENGTH_LONG).show()
        }
    }

    private fun showLongText(title: String, content: String) {
        val textView = TextView(this).apply {
            text = content
            textSize = 13f
            setTextColor(colorText)
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val scroll = ScrollView(this).apply { addView(textView) }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(scroll)
            .setPositiveButton(R.string.ok, null)
            .show()
    }

    // ==================== OTA 检查更新 ====================

    private fun checkUpdate() {
        val repo = BuildConfig.GITHUB_REPO
        if (repo.isNotBlank()) checkFromGitHub(repo) else checkFromServer()
    }

    private fun checkFromServer() {
        val base = normalizeBase(currentServer())
        if (base.isBlank()) {
            Toast.makeText(this, R.string.server_url_required, Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, R.string.update_in_progress, Toast.LENGTH_SHORT).show()
        val code = versionCode()

        Thread {
            try {
                val url = URL("$base/api/ota/latest?product=console&version_code=$code")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 12000
                    requestMethod = "GET"
                }
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val manifest = JSONObject(text)
                handler.post { showUpdateDialog(base, manifest) }
            } catch (e: Exception) {
                handler.post {
                    Toast.makeText(
                        this,
                        getString(R.string.update_failed, e.message ?: e.javaClass.simpleName),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    private fun checkFromGitHub(repo: String) {
        Toast.makeText(this, R.string.update_in_progress, Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val conn = (URL("https://api.github.com/repos/$repo/releases/latest").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 12000
                    requestMethod = "GET"
                    setRequestProperty("Accept", "application/vnd.github+json")
                }
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val rel = JSONObject(text)
                val assets = rel.optJSONArray("assets")
                var asset: JSONObject? = null
                var assetCode = -1L
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.optJSONObject(i) ?: continue
                        val name = a.optString("name")
                        if (!name.startsWith("aw-console-")) continue
                        val code = codeFromAssetName(name)
                        if (code >= assetCode) { asset = a; assetCode = code }
                    }
                }
                val chosen = asset
                if (chosen == null) {
                    handler.post { Toast.makeText(this, R.string.update_no_url, Toast.LENGTH_SHORT).show() }
                    return@Thread
                }
                if (assetCode <= versionCode()) {
                    handler.post {
                        AlertDialog.Builder(this)
                            .setTitle(R.string.update_latest)
                            .setMessage(getString(R.string.update_current, versionName(), versionCode()))
                            .setPositiveButton(R.string.ok, null).show()
                    }
                    return@Thread
                }
                val manifest = JSONObject().apply {
                    put("available", true)
                    put("version_name", versionNameFromAsset(chosen.optString("name"))
                        ?: rel.optString("tag_name", "新版本"))
                    put("release_notes", rel.optString("body", ""))
                    put("download_url", chosen.optString("browser_download_url"))
                }
                handler.post { showUpdateDialog("", manifest) }
            } catch (e: Exception) {
                handler.post {
                    Toast.makeText(this, getString(R.string.update_failed, e.message ?: e.javaClass.simpleName), Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun codeFromAssetName(name: String): Long {
        val m = Regex("""-(\d+)\.apk$""").find(name) ?: return -1L
        return m.groupValues[1].toLongOrNull() ?: -1L
    }

    private fun versionNameFromAsset(name: String): String? {
        val m = Regex("""^aw-console-(.+)-\d+\.apk$""").find(name) ?: return null
        return m.groupValues[1]
    }

    private fun showUpdateDialog(base: String, manifest: JSONObject) {
        if (!manifest.optBoolean("available", false)) {
            AlertDialog.Builder(this)
                .setTitle(R.string.update_latest)
                .setMessage(getString(R.string.update_current, versionName(), versionCode()))
                .setPositiveButton(R.string.ok, null)
                .show()
            return
        }

        val versionName = manifest.optString("version_name", "新版本")
        val notes = manifest.optString("release_notes", "")
        val path = manifest.optString("download_url", "")
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.update_new_available, versionName))
            .setMessage(notes.ifBlank { getString(R.string.about_check_update_summary) })
            .setPositiveButton(R.string.update_download_install) { _, _ ->
                if (path.isBlank()) {
                    Toast.makeText(this, R.string.update_no_url, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val apkUrl = if (path.startsWith("http", true)) path else base + path
                enqueueApkDownload(apkUrl, "aw-console-$versionName.apk")
            }
            .setNegativeButton(R.string.update_later, null)
            .show()
    }

    private fun enqueueApkDownload(url: String, filename: String) {
        try {
            val safeName = filename.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            val dir = File(getExternalFilesDir(null), "updates").apply { mkdirs() }
            val target = File(dir, safeName)
            if (target.exists()) target.delete()

            val request = DownloadManager.Request(Uri.parse(url)).apply {
                setTitle(safeName)
                setMimeType("application/vnd.android.package-archive")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setAllowedOverMetered(true)
                setAllowedOverRoaming(true)
                setDestinationUri(Uri.fromFile(target))
            }
            val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
            otaDownloadId = dm.enqueue(request)
            otaApkFile = target
            Toast.makeText(this, R.string.update_downloading, Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.update_failed, e.message), Toast.LENGTH_LONG).show()
        }
    }

    private fun installApk() {
        val file = otaApkFile
        if (file == null || !file.exists() || file.length() < 1024) {
            Toast.makeText(this, R.string.install_failed, Toast.LENGTH_LONG).show()
            return
        }
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, R.string.install_failed, Toast.LENGTH_LONG).show()
        }
    }

    // ==================== 工具 ====================

    private fun currentServer(): String {
        val prefs = getSharedPreferences("controller_prefs", MODE_PRIVATE)
        val history = prefs.getString("server_history", "") ?: ""
        if (!history.isBlank()) {
            runCatching {
                val arr = org.json.JSONArray(history)
                if (arr.length() > 0) return arr.getString(0)
            }
        }
        return prefs.getString("server_url", "") ?: ""
    }

    private fun normalizeBase(input: String): String {
        var raw = input.trim()
        if (raw.isEmpty()) return ""
        if (!raw.contains("://")) raw = "http://$raw"
        return try {
            val uri = Uri.parse(raw)
            val host = uri.host ?: return raw.trimEnd('/')
            val scheme = uri.scheme ?: "http"
            val port = if (uri.port > 0) ":${uri.port}" else ""
            "$scheme://$host$port"
        } catch (_: Exception) {
            raw.trimEnd('/')
        }
    }

    private fun buildMetaText(): String {
        val buildTime = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            .format(Date(BuildConfig.BUILD_TIME))
        return "包名：$packageName\n" +
            "构建渠道：${BuildConfig.BUILD_CHANNEL}\n" +
            "构建时间：$buildTime\n" +
            "Git 提交：${BuildConfig.GIT_COMMIT}"
    }

    private fun versionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "unknown"
    } catch (_: Exception) {
        "unknown"
    }

    private fun versionCode(): Long = try {
        val info = packageManager.getPackageInfo(packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
        else @Suppress("DEPRECATION") info.versionCode.toLong()
    } catch (_: Exception) {
        0L
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun cardBackground(): GradientDrawable = GradientDrawable().apply {
        setColor(ContextCompat.getColor(this@AboutActivity, R.color.card_bg))
        cornerRadius = dp(16).toFloat()
    }

    private fun selectableItem(): Int {
        val outValue = android.util.TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
        return outValue.resourceId
    }

    private val colorBg: Int get() = ContextCompat.getColor(this, R.color.screen_bg)
    private val colorText: Int get() = ContextCompat.getColor(this, R.color.text_primary)
    private val colorMuted: Int get() = ContextCompat.getColor(this, R.color.text_secondary)
    private val colorDivider: Int get() = ContextCompat.getColor(this, R.color.divider)

    companion object {
        private const val LICENSE_TEXT =
            "AndroidX Core / AppCompat / Material / ConstraintLayout — Apache License 2.0\n" +
                "org.json 20231013 — Apache License 2.0\n" +
                "zxing-android-embedded 4.3.0 — Apache License 2.0\n" +
                "ZXing Core 3.3.0 — Apache License 2.0\n\n" +
                "Apache License 2.0 副本：https://www.apache.org/licenses/LICENSE-2.0\n" +
                "各项目原始版权与许可条款以对应仓库发布版本为准。"

        private const val PRIVACY_TEXT =
            "主控端是承载服务端网页控制台的本地壳应用，本身不接入第三方广告或统计 SDK。\n\n" +
                "1. 登录态：面板账号、登录 Cookie 和本地设置保存在本机 WebView 数据与应用私有目录，清除缓存会一并移除。\n" +
                "2. 连接数据：你填写的服务端地址仅保存在本机，用于打开对应控制台；壳不主动向其他服务器上报。\n" +
                "3. 下载文件：从面板下载的资料（CSV/ZIP 等）保存在本机公共下载目录；下载记录仅存在本机。\n" +
                "4. 反馈信息：发送邮件或复制设备信息时，只包含型号、系统版本、应用版本和服务端地址，不包含密码、Cookie 或连接密钥。\n" +
                "5. 卸载应用会删除本机保存的地址、登录态与下载记录。"
    }
}
