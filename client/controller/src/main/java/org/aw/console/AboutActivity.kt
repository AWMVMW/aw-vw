package org.aw.console

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.GradientDrawable
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ImageView
import android.widget.PopupWindow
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

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppSettings.wrap(newBase))
    }

    private val handler = Handler(Looper.getMainLooper())
    private var otaDownloadId = -1L
    private var otaApkFile: File? = null
    private lateinit var langRow: View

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
        container.addView(createSettingsCard())
        container.addView(createPrimaryCard())
        container.addView(createFeedbackCard())

        return scroll
    }

    private fun createHeader(): View {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(18))
            isClickable = true
            clipChildren = false
            setBackgroundResource(selectableItem())
        }
        val icon = ImageView(this).apply {
            setImageDrawable(runCatching {
                ContextCompat.getDrawable(this@AboutActivity, R.mipmap.ic_launcher)
            }.getOrNull())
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
        header.addView(icon)
        header.addView(texts)

        val metadata = TextView(this).apply {
            visibility = View.GONE
            setTextColor(colorMuted)
            textSize = 12f
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = cardBackground()
            text = buildMetaText()
        }
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(header)
            addView(metadata, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(16) })
        }

        var expanded = false
        header.setOnClickListener {
            expanded = !expanded
            metadata.visibility = if (expanded) View.VISIBLE else View.GONE
        }
        return wrapper
    }

    private fun createUpdateCard(): View {
        val card = card()
        card.addView(row(
            R.drawable.ic_refresh,
            getString(R.string.about_check_update),
            getString(R.string.about_check_update_summary),
            onClick = ::checkUpdate
        ))
        card.addView(divider())
        val keptAlive = org.aw.console.server.BatteryHelper.isIgnoringOptimizations(this)
        card.addView(row(
            R.drawable.ic_schedule,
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

    private fun createPrimaryCard(): View {
        val card = card()
        card.addView(row(
            R.drawable.ic_code,
            getString(R.string.about_source),
            getString(R.string.about_source_summary),
            onClick = ::openGithub
        ))
        card.addView(divider())
        card.addView(row(
            R.drawable.ic_doc,
            getString(R.string.license),
            getString(R.string.license_apache),
            onClick = { showLongText(getString(R.string.license), termsText()) }
        ))
        card.addView(divider())
        card.addView(row(
            R.drawable.ic_layers,
            getString(R.string.third_party_license),
            getString(R.string.license_apache),
            onClick = { showLongText(getString(R.string.third_party_license), licenseText()) }
        ))
        return card
    }

    private fun createFeedbackCard(): View {
        val card = card()
        card.addView(row(
            R.drawable.ic_bug,
            getString(R.string.diagnostics),
            getString(R.string.diagnostics_summary),
            onClick = ::showDiagnosticsMenu
        ))
        card.addView(divider())
        card.addView(row(
            R.drawable.ic_link,
            getString(R.string.feedback),
            getString(R.string.feedback_summary),
            onClick = ::showFeedbackOptions
        ))
        card.addView(divider())
        card.addView(row(
            R.drawable.ic_doc,
            getString(R.string.privacy_policy),
            getString(R.string.privacy_summary),
            onClick = { showLongText(getString(R.string.privacy_policy), getString(R.string.privacy_text)) }
        ))
        return card
    }

    private fun createSettingsCard(): View {
        val card = card()
        langRow = row(
            R.drawable.ic_language,
            getString(R.string.language),
            languageLabel(),
            onClick = ::showLanguagePopup
        )
        card.addView(langRow)
        return card
    }

    private fun languageLabel(): String = when (AppSettings.language(this)) {
        AppSettings.LANG_EN -> getString(R.string.lang_en)
        AppSettings.LANG_ZH_TW -> getString(R.string.lang_zh_tw)
        AppSettings.LANG_ZH_CN -> getString(R.string.lang_zh_cn)
        else -> getString(R.string.lang_system)
    }

    private fun showLanguagePopup() {
        val values = listOf(
            AppSettings.LANG_SYSTEM, AppSettings.LANG_ZH_CN,
            AppSettings.LANG_EN, AppSettings.LANG_ZH_TW
        )
        val labels = values.map {
            when (it) {
                AppSettings.LANG_EN -> getString(R.string.lang_en)
                AppSettings.LANG_ZH_TW -> getString(R.string.lang_zh_tw)
                AppSettings.LANG_ZH_CN -> getString(R.string.lang_zh_cn)
                else -> getString(R.string.lang_system)
            }
        }
        val current = AppSettings.language(this)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground()
            setPadding(dp(4), dp(10), dp(4), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val popup = PopupWindow(
            container,
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
            true
        )

        values.forEachIndexed { i, v ->
            val selected = v == current
            val item = TextView(this).apply {
                text = labels[i]
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                textSize = 15f
                setTextColor(colorText)
                setPadding(dp(16), dp(13), dp(16), dp(13))
                if (selected) setTypeface(typeface, Typeface.BOLD)
                setOnClickListener {
                    popup.dismiss()
                    AppSettings.setLanguage(this@AboutActivity, v)
                    AppSettings.restartTask(this@AboutActivity)
                }
            }
            container.addView(item)
            if (i < values.size - 1) container.addView(divider())
        }
        popup.elevation = dp(10).toFloat()
        popup.showAsDropDown(langRow, 0, 0, Gravity.END)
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
        iconRes: Int,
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
        if (iconRes != 0) {
            layout.addView(ImageView(this).apply {
                setImageResource(iconRes)
                background = ContextCompat.getDrawable(this@AboutActivity, R.drawable.bg_setting_icon)
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(14) }
                setPadding(dp(11), dp(11), dp(11), dp(11))
                contentDescription = title
            })
        }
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

    private fun showDiagnosticsMenu() {
        AlertDialog.Builder(this)
            .setTitle(R.string.diagnostics)
            .setItems(arrayOf(
                getString(R.string.crash_records),
                getString(R.string.export_logs)
            )) { _, which ->
                when (which) {
                    0 -> showCrashRecords()
                    1 -> exportAndShareLogs()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showCrashRecords() {
        val files = Diagnostics.crashFiles(this)
        if (files.isEmpty()) {
            Toast.makeText(this, R.string.no_crash_records, Toast.LENGTH_SHORT).show()
            return
        }
        val names = files.take(10).map {
            SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date(it.lastModified()))
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.crash_records_title, names.size))
            .setItems(names) { _, which ->
                val file = files[which]
                AlertDialog.Builder(this)
                    .setTitle(file.name)
                    .setMessage(file.readText().take(12000))
                    .setPositiveButton(R.string.share_file) { _, _ ->
                        Diagnostics.shareFile(this, file, getString(R.string.share_crash_record))
                    }
                    .setNegativeButton(R.string.close, null)
                    .show()
            }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private fun exportAndShareLogs() {
        Toast.makeText(this, R.string.packing_diagnostics, Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val zip = Diagnostics.exportZip(this, currentServer())
                handler.post {
                    Diagnostics.shareFile(this, zip, getString(R.string.export_logs))
                }
            } catch (e: Exception) {
                handler.post {
                    Toast.makeText(this, getString(R.string.export_failed, e.message), Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun showFeedbackOptions() {
        AlertDialog.Builder(this)
            .setTitle(R.string.feedback)
            .setItems(arrayOf(
                getString(R.string.feedback_copy_info),
                getString(R.string.feedback_email)
            )) { _, which ->
                when (which) {
                    0 -> {
                        Diagnostics.copyDeviceInfo(this, currentServer())
                        Toast.makeText(this, R.string.device_info_copied, Toast.LENGTH_SHORT).show()
                    }
                    1 -> {
                        Toast.makeText(this, R.string.preparing_log_attachment, Toast.LENGTH_SHORT).show()
                        Thread {
                            val zip = runCatching { Diagnostics.exportZip(this, currentServer()) }.getOrNull()
                            handler.post { Diagnostics.shareFeedbackEmail(this, currentServer(), zip) }
                        }.start()
                    }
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
        return listOf(
            getString(R.string.meta_package, packageName),
            getString(R.string.meta_channel, BuildConfig.BUILD_CHANNEL),
            getString(R.string.meta_build_time, buildTime),
            getString(R.string.meta_git, BuildConfig.GIT_COMMIT)
        ).joinToString("\n")
    }

    private fun termsText(): String =
        "本应用是面向个人自有设备的远程控制控制台，仅可用于你拥有或已获得明确授权的手机、平板和服务器。\n\n" +
            "1. 通过控制台连接、查看和操作被控设备，均应在合法授权范围内进行。\n" +
            "2. 不得利用本应用未经授权访问、控制他人设备，不得用于跟踪、骚扰、窃取数据或破坏系统安全。\n" +
            "3. 本应用按“现状”提供，因网络故障、系统杀后台、机型兼容、配置错误或第三方系统限制造成的不可用或数据损失，作者不承担责任。\n" +
            "4. 你应妥善保管面板账号、登录态、服务器地址和连接密钥；因凭据泄露导致的访问风险由使用者自行承担。\n" +
            "5. 部分功能依赖通知、悬浮窗、后台保活等系统权限；拒绝权限只会影响对应功能，不影响其他模块。\n\n" +
            "这是本地草稿，正式开源或公开发布前建议再按实际部署方式补充服务器责任、数据保留和免责条款。"

    private fun licenseText(): String =
        "AndroidX Core / AppCompat / Material / ConstraintLayout — Apache License 2.0\n" +
            "org.json 20231013 — Apache License 2.0\n" +
            "zxing-android-embedded 4.3.0 — Apache License 2.0\n" +
            "ZXing Core 3.3.0 — Apache License 2.0\n\n" +
            "Apache License 2.0: https://www.apache.org/licenses/LICENSE-2.0\n" +
            getString(R.string.license_note)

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
}
