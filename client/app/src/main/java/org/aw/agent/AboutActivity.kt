package org.aw.agent

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class AboutActivity : AppCompatActivity() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var otaDownloadId = -1L
    private var iconSpinAnimator: ObjectAnimator? = null

    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
            val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
            if (id == otaDownloadId) {
                mainHandler.postDelayed({ installDownloadedApk() }, 400)
            }
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppSettings.wrap(newBase))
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
        iconSpinAnimator?.cancel()
        runCatching { unregisterReceiver(downloadReceiver) }
    }

    private fun createContentView(): View {
        val scroll = ScrollView(this).apply {
            background = AppSettings.bgDrawable(this@AboutActivity)
            isFillViewport = true
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(32))
        }
        scroll.addView(container)

        container.addView(createBackRow())
        container.addView(createAppHeader())
        container.addView(createPrimaryCard())
        container.addView(sectionTitle(getString(R.string.about_diagnostics)))
        container.addView(createFeedbackCard())

        return scroll
    }

    private fun createBackRow(): View {
        return TextView(this).apply {
            text = getString(R.string.back_settings)
            setTextColor(colorMuted)
            textSize = 14f
            setPadding(0, dp(4), 0, dp(14))
            setOnClickListener { finish() }
        }
    }

    private fun createAppHeader(): View {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(18))
            isClickable = true
            clipChildren = false
            setBackgroundResource(getSelectableItemBackground())
        }

        val icon = ImageView(this).apply {
            val launcherIcon = runCatching {
                ContextCompat.getDrawable(this@AboutActivity, R.mipmap.ic_launcher)
            }.getOrNull()
            setImageDrawable(launcherIcon)
            layoutParams = LinearLayout.LayoutParams(dp(58), dp(58)).apply {
                marginEnd = dp(14)
            }
            clipToOutline = false
            isClickable = true
        }
        icon.setOnClickListener {
            iconSpinAnimator?.cancel()
            icon.rotation = 0f
            iconSpinAnimator = ObjectAnimator.ofFloat(icon, "rotation", 0f, 360f).apply {
                duration = 600
                interpolator = AccelerateDecelerateInterpolator()
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        iconSpinAnimator = null
                        icon.rotation = 0f
                    }
                    override fun onAnimationCancel(animation: Animator) {
                        iconSpinAnimator = null
                        icon.rotation = 0f
                    }
                })
                start()
            }
            toast(getString(R.string.about_icon_easter_egg))
        }
        header.addView(icon)

        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val versionName = versionName()
        val versionCode = versionCode()
        texts.addView(TextView(this).apply {
            text = getString(R.string.app_name)
            setTextColor(colorText)
            textSize = 21f
            paint.isFakeBoldText = true
        })
        texts.addView(TextView(this).apply {
            text = getString(R.string.app_description)
            setTextColor(colorMuted)
            textSize = 13f
            setPadding(0, dp(4), 0, 0)
        })
        texts.addView(TextView(this).apply {
            text = "v$versionName ($versionCode)"
            setTextColor(colorFaint)
            textSize = 11f
            setPadding(0, dp(5), 0, 0)
        })
        header.addView(texts)

        val metadata = TextView(this).apply {
            visibility = View.GONE
            setTextColor(colorMuted)
            textSize = 12f
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setBackgroundResource(R.drawable.bg_settings_card)
            text = buildMetadataText()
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

    private fun createPrimaryCard(): View {
        val card = card()
        card.addView(row(getString(R.string.check_update), getString(R.string.check_update_summary), R.drawable.ic_refresh, onClick = ::checkUpdate))
        card.addView(divider())
        card.addView(switchRow(
            getString(R.string.auto_check_update),
            R.drawable.ic_schedule,
            isAutoCheckEnabled()
        ) { enabled ->
            getSharedPreferences("config", MODE_PRIVATE).edit()
                .putBoolean("auto_check_update", enabled)
                .apply()
        })
        card.addView(divider())
        val hasGithub = BuildConfig.GITHUB_URL.isNotBlank()
        val githubSummary = if (hasGithub) BuildConfig.GITHUB_URL else getString(R.string.source_pending)
        card.addView(row(getString(R.string.source_code), githubSummary, R.drawable.ic_code, onClick = ::openGithub))
        card.addView(divider())
        card.addView(row(getString(R.string.license), getString(R.string.license_apache), R.drawable.ic_doc, onClick = {
            showLongTextDialog(getString(R.string.license), TERMS_DRAFT)
        }))
        card.addView(divider())
        card.addView(row(getString(R.string.third_party_license), getString(R.string.license_apache), R.drawable.ic_layers, onClick = ::showThirdPartyLicenses))
        return card
    }

    private fun createFeedbackCard(): View {
        val card = card()
        card.addView(row(getString(R.string.diagnostics), getString(R.string.diagnostics_summary), R.drawable.ic_bug, onClick = ::showDiagnosticsMenu))
        card.addView(divider())
        card.addView(row(getString(R.string.feedback), getString(R.string.feedback_summary), R.drawable.ic_link, onClick = ::showFeedbackOptions))
        card.addView(divider())
        card.addView(row(getString(R.string.privacy_policy), getString(R.string.privacy_summary), R.drawable.ic_doc, onClick = {
            showLongTextDialog(getString(R.string.privacy_policy), PRIVACY_DRAFT)
        }))
        return card
    }

    private fun sectionTitle(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            setTextColor(colorText)
            textSize = 14f
            paint.isFakeBoldText = true
            setPadding(0, dp(4), 0, dp(9))
        }
    }

    private fun card(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_settings_card)
            setPadding(dp(16), dp(4), dp(16), dp(4))
            // 让首尾行的点击水纹也被圆角卡片裁剪，不露出直角
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(18) }
        }
    }

    private fun row(
        title: String,
        summary: String? = null,
        iconRes: Int = 0,
        onClick: () -> Unit
    ): View {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setBackgroundResource(getSelectableItemBackground())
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

    private fun switchRow(
        title: String,
        iconRes: Int,
        checked: Boolean,
        onToggle: (Boolean) -> Unit
    ): View {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(13), 0, dp(13))
        }
        layout.addView(ImageView(this).apply {
            setImageResource(iconRes)
            background = ContextCompat.getDrawable(this@AboutActivity, R.drawable.bg_setting_icon)
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(14) }
            setPadding(dp(11), dp(11), dp(11), dp(11))
            contentDescription = title
        })
        layout.addView(TextView(this).apply {
            text = title
            setTextColor(colorText)
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        layout.addView(SwitchCompat(this).apply {
            isChecked = checked
            val active = AppSettings.accentActive(this@AboutActivity)
            val checkedState = intArrayOf(android.R.attr.state_checked)
            val thumbColor = ContextCompat.getColor(this@AboutActivity, R.color.surface)
            val trackIdle = ContextCompat.getColor(this@AboutActivity, R.color.surface2)
            thumbTintList = ColorStateList(
                arrayOf(checkedState, intArrayOf()),
                intArrayOf(thumbColor, thumbColor)
            )
            trackTintList = ColorStateList(
                arrayOf(checkedState, intArrayOf()),
                intArrayOf(active, trackIdle)
            )
            setOnCheckedChangeListener { _, value -> onToggle(value) }
        })
        return layout
    }

    private fun isAutoCheckEnabled(): Boolean =
        getSharedPreferences("config", MODE_PRIVATE).getBoolean("auto_check_update", true)

    private fun divider(): View {
        return View(this).apply {
            setBackgroundColor(colorDivider)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
        }
    }

    private fun buildMetadataText(): String {
        val buildTime = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            .format(Date(BuildConfig.BUILD_TIME))
        return "包名：$packageName\n" +
            "构建渠道：${BuildConfig.BUILD_CHANNEL}\n" +
            "构建时间：$buildTime\n" +
            "Git 提交：${BuildConfig.GIT_COMMIT}"
    }

    private fun checkUpdate() {
        val repo = BuildConfig.GITHUB_REPO
        if (repo.isNotBlank()) checkFromGitHub(repo) else checkFromServer()
    }

    private fun checkFromServer() {
        toast(getString(R.string.check_update_in_progress))
        val prefs = getSharedPreferences("config", MODE_PRIVATE)
        val savedUrl = prefs.getString("server_url", "") ?: ""
        val base = try {
            ServerConfig.panelUrl(savedUrl)
        } catch (e: Exception) {
            toast(getString(R.string.server_url_invalid, e.message))
            return
        }
        val deviceId = URLEncoder.encode(
            prefs.getString("device_id", "") ?: "",
            "UTF-8"
        )
        val url = "$base/api/ota/latest?version_code=${versionCode()}&device_id=$deviceId"

        Thread {
            try {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 12000
                    requestMethod = "GET"
                }
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val manifest = JSONObject(text)
                mainHandler.post { showUpdateDialog(base, manifest) }
            } catch (e: Exception) {
                mainHandler.post { toast(getString(R.string.check_update_failed, e.message)) }
            }
        }.start()
    }

    private fun checkFromGitHub(repo: String) {
        toast(getString(R.string.check_update_in_progress))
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
                        if (!name.startsWith("aw-agent-")) continue
                        val code = codeFromAssetName(name)
                        if (code >= assetCode) { asset = a; assetCode = code }
                    }
                }
                val chosen = asset
                if (chosen == null) {
                    mainHandler.post { toast(getString(R.string.no_download_url)) }
                    return@Thread
                }
                if (assetCode <= versionCode()) {
                    mainHandler.post {
                        AlertDialog.Builder(this@AboutActivity)
                            .setTitle(getString(R.string.latest_version))
                            .setMessage(getString(R.string.current_version, versionName(), versionCode()))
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
                mainHandler.post { showUpdateDialog("", manifest) }
            } catch (e: Exception) {
                mainHandler.post { toast(getString(R.string.check_update_failed, e.message)) }
            }
        }.start()
    }

    private fun codeFromAssetName(name: String): Long {
        val m = Regex("""-(\d+)\.apk$""").find(name) ?: return -1L
        return m.groupValues[1].toLongOrNull() ?: -1L
    }

    private fun versionNameFromAsset(name: String): String? {
        val m = Regex("""^aw-agent-(.+)-\d+\.apk$""").find(name) ?: return null
        return m.groupValues[1]
    }

    private fun showUpdateDialog(base: String, manifest: JSONObject) {
        if (!manifest.optBoolean("available", false)) {
            AlertDialog.Builder(this)
                .setTitle(getString(R.string.latest_version))
                .setMessage(getString(R.string.current_version, versionName(), versionCode()))
                .setPositiveButton(R.string.ok, null)
                .show()
            return
        }

        val versionName = manifest.optString("version_name", "新版本")
        val notes = manifest.optString("release_notes", "")
        val path = manifest.optString("download_url", "")
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.new_version_available, versionName))
            .setMessage(notes.ifBlank { getString(R.string.update_question) })
            .setPositiveButton(R.string.download_install) { _, _ ->
                if (path.isBlank()) {
                    toast(getString(R.string.no_download_url))
                    return@setPositiveButton
                }
                val apkUrl = if (path.startsWith("http", true)) path else base + path
                enqueueApkDownload(apkUrl, "aw-agent-$versionName.apk")
            }
            .setNegativeButton(R.string.later, null)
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
                setDescription(getString(R.string.ota_package_description))
                setMimeType("application/vnd.android.package-archive")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setAllowedOverMetered(true)
                setAllowedOverRoaming(true)
                setDestinationUri(Uri.fromFile(target))
            }
            val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
            otaDownloadId = dm.enqueue(request)
            getSharedPreferences("config", MODE_PRIVATE).edit()
                .putLong("ota_download_id", otaDownloadId)
                .putString("ota_path", target.absolutePath)
                .apply()
            toast(getString(R.string.download_started))
        } catch (e: Exception) {
            toast(getString(R.string.download_failed, e.message))
        }
    }

    private fun installDownloadedApk() {
        val path = getSharedPreferences("config", MODE_PRIVATE)
            .getString("ota_path", "") ?: ""
        val file = File(path)
        if (!file.exists() || file.length() < 1024) {
            toast(getString(R.string.package_missing_or_corrupt))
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
            toast(getString(R.string.cannot_open_installer, e.message))
        }
    }

    private fun showCrashRecords() {
        val files = Diagnostics.crashFiles(this)
        if (files.isEmpty()) {
            toast(getString(R.string.no_crash_records))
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
                    .setPositiveButton(R.string.share_file) { _, _ -> Diagnostics.shareFile(this, file, getString(R.string.share_crash_record)) }
                    .setNegativeButton(R.string.close, null)
                    .show()
            }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private fun exportAndShareLogs() {
        toast(getString(R.string.packing_diagnostics))
        Thread {
            try {
                val zip = Diagnostics.exportZip(this)
                mainHandler.post { Diagnostics.shareFile(this, zip, getString(R.string.export_logs)) }
            } catch (e: Exception) {
                mainHandler.post { toast(getString(R.string.export_failed, e.message)) }
            }
        }.start()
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

    private fun showFeedbackOptions() {
        AlertDialog.Builder(this)
            .setTitle(R.string.feedback)
            .setItems(arrayOf(
                getString(R.string.feedback_copy_info),
                getString(R.string.feedback_email)
            )) { _, which ->
                when (which) {
                    0 -> {
                        Diagnostics.copyDeviceInfo(this)
                        toast(getString(R.string.device_info_copied))
                    }
                    1 -> {
                        toast(getString(R.string.preparing_log_attachment))
                        Thread {
                            val zip = runCatching { Diagnostics.exportZip(this) }.getOrNull()
                            mainHandler.post { Diagnostics.shareFeedbackEmail(this, zip) }
                        }.start()
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showLongTextDialog(title: String, content: String) {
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

    private fun openGithub() {
        val url = BuildConfig.GITHUB_URL
        if (url.isBlank()) {
            toast(getString(R.string.source_pending))
            return
        }
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure { toast(getString(R.string.cannot_open_link, it.message)) }
    }

    private fun showThirdPartyLicenses() {
        showLongTextDialog(getString(R.string.third_party_license), THIRD_PARTY_LICENSES)
    }

    private fun versionName(): String {
        return try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "unknown"
        } catch (_: Exception) {
            "unknown"
        }
    }

    private fun versionCode(): Long {
        return try {
            val info = packageManager.getPackageInfo(packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
            else @Suppress("DEPRECATION") info.versionCode.toLong()
        } catch (_: Exception) {
            0L
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun getSelectableItemBackground(): Int {
        val outValue = android.util.TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
        return outValue.resourceId
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    private val colorBg: Int get() = ContextCompat.getColor(this, R.color.bg)
    private val colorText: Int get() = ContextCompat.getColor(this, R.color.text_primary)
    private val colorMuted: Int get() = ContextCompat.getColor(this, R.color.text_secondary)
    private val colorFaint: Int get() = ContextCompat.getColor(this, R.color.nav_inactive)
    private val colorDivider: Int get() = ContextCompat.getColor(this, R.color.divider)

    companion object {
        private const val THIRD_PARTY_LICENSES =
            "AndroidX Core / AppCompat / Material / ConstraintLayout — Apache License 2.0\n" +
                "OkHttp 4.12.0 — Apache License 2.0\n" +
                "org.json 20231013 — Apache License 2.0\n" +
                "zxing-android-embedded 4.3.0 — Apache License 2.0\n" +
                "ZXing Core 3.3.0 — Apache License 2.0\n\n" +
                "Apache License 2.0 副本：https://www.apache.org/licenses/LICENSE-2.0\n" +
                "各项目原始版权与许可条款以对应仓库发布版本为准。"

        private const val TERMS_DRAFT =
            "本应用是面向个人自有设备的代理工具，仅可用于你拥有或已获得明确授权的手机、平板和服务器。\n\n" +
                "1. 远程点按、文字输入、剪贴板、文件推送、定位、录音和投屏等能力，均应在合法授权范围内使用。\n" +
                "2. 不得利用本应用未经授权访问、控制他人设备，不得用于跟踪、骚扰、窃取数据或破坏系统安全。\n" +
                "3. 本应用按“现状”提供，因网络故障、系统杀后台、机型兼容、配置错误或第三方系统限制造成的不可用或数据损失，作者不承担责任。\n" +
                "4. 你应妥善保管服务器地址、连接密钥、设备 Token 和面板账号；因凭据泄露导致的访问风险由使用者自行承担。\n" +
                "5. 部分功能依赖无障碍、通知、定位、悬浮窗、设备管理员等系统权限；拒绝权限只会影响对应功能，不影响其他模块。\n\n" +
                "这是本地草稿，正式开源或公开发布前建议再按实际部署方式补充服务器责任、数据保留和免责条款。"

        private const val PRIVACY_DRAFT =
            "本应用采用“自建服务器 + 自有设备”的部署方式，不包含官方统一云服务，也不接入第三方广告或统计 SDK。\n\n" +
                "1. 连接数据：设备 ID、型号、系统版本、心跳、在线状态和命令执行结果会发送到你配置的服务器，用于面板展示和操作审计。\n" +
                "2. 远程功能：投屏帧、音频、位置、文件、剪贴板和输入内容仅在你主动发起或配置的远程操作期间传输到你的服务器与控制面板。\n" +
                "3. 本地日志：崩溃堆栈、连接状态和诊断信息保存在应用私有目录；导出 ZIP 前可自行查看，ZIP 不包含连接密钥和设备 Token。\n" +
                "4. 系统权限：无障碍用于手势和输入，定位用于远程查找，录音/投屏用于声音和画面回传，通知用于保活与命令提示；权限可随时在系统设置中关闭。\n" +
                "5. 数据保留：服务端审计、推送记录和上传文件的保留周期由你的服务器配置决定；卸载应用或清除应用数据会删除本机保存的配置、Token 和日志。\n" +
                "6. 反馈邮箱：发送邮件时会包含你主动附上的设备信息和日志，请确认其中不包含不愿提供的内容。\n\n" +
                "这是本地草稿，正式公开前建议结合服务端日志、备份和实际数据保存周期再完善。"
    }
}
