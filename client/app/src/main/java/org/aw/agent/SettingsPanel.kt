package org.aw.agent

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 设置页逻辑。原先是一个独立 Activity，现在内嵌进主界面的「设置」标签页，
 * 由 MainActivity 的底部导航切换显示。
 * 主题、语言、动态配色与主色已折叠进 [InterfaceSettingsActivity] 二级页。
 */
class SettingsPanel(
    private val activity: AppCompatActivity,
    private val root: View,
    private val onOpenHistory: () -> Unit
) {

    private val prefs = activity.getSharedPreferences("config", AppCompatActivity.MODE_PRIVATE)
    private fun themeColor(@androidx.annotation.ColorRes id: Int) = ContextCompat.getColor(activity, id)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var deepEntryTapCount = 0
    private var lastTitleTapAt = 0L

    init {
        bindSwitches()
        bindRows()
        tintSwitches()
        refresh()
    }

    fun refresh() {
        root.findViewById<TextView>(R.id.keepAliveSummary).text = keepAliveSummary()
        root.findViewById<TextView>(R.id.aboutText).text = buildAboutText()
        root.findViewById<TextView>(R.id.castCapabilityText).text = buildCastCapabilityText()
    }

    private fun bindSwitches() {
        root.findViewById<SwitchCompat>(R.id.autoConnectStartSwitch).apply {
            isChecked = prefs.getBoolean("auto_connect_on_start", true)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("auto_connect_on_start", checked).apply()
            }
        }

        root.findViewById<SwitchCompat>(R.id.autoReconnectSwitch).apply {
            isChecked = prefs.getBoolean("auto_reconnect", true)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("auto_reconnect", checked).apply()
                toast(activity.getString(if (checked) R.string.reconnect_on else R.string.reconnect_off))
            }
        }

        root.findViewById<SwitchCompat>(R.id.defaultDirectPushSwitch).apply {
            isChecked = prefs.getBoolean("default_direct_push", false)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("default_direct_push", checked).apply()
            }
        }

        root.findViewById<SwitchCompat>(R.id.readOnlyModeSwitch).apply {
            isChecked = prefs.getBoolean("read_only_mode", false)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("read_only_mode", checked).apply()
                toast(activity.getString(if (checked) R.string.readonly_on else R.string.readonly_off))
            }
        }
    }

    private fun bindRows() {
        // 隐藏入口：1.5 秒内连续点击标题 8 次，再校验本机构建时写入的特制口令。
        root.findViewById<View>(R.id.settingsTitle).setOnClickListener {
            val now = SystemClock.uptimeMillis()
            if (now - lastTitleTapAt > TITLE_TAP_RESET_MS) deepEntryTapCount = 0
            lastTitleTapAt = now
            deepEntryTapCount++
            if (deepEntryTapCount >= HIDDEN_ENTRY_TAPS) {
                deepEntryTapCount = 0
                showPasscodeDialog()
            }
        }

        root.findViewById<View>(R.id.interfaceRow).setOnClickListener {
            activity.startActivity(Intent(activity, InterfaceSettingsActivity::class.java))
        }

        root.findViewById<View>(R.id.aboutCard).setOnClickListener {
            activity.startActivity(Intent(activity, AboutActivity::class.java))
        }

        root.findViewById<View>(R.id.castHelpRow).setOnClickListener {
            showCastHelpDialog()
        }

        root.findViewById<View>(R.id.clipboardHistoryRow).setOnClickListener {
            showClipboardHistoryDialog()
        }

        root.findViewById<View>(R.id.keepAliveRow).setOnClickListener {
            activity.startActivity(Intent(activity, KeepAliveActivity::class.java))
        }

        root.findViewById<View>(R.id.historyRow).setOnClickListener { onOpenHistory() }

        root.findViewById<View>(R.id.savedDirRow).setOnClickListener { showSavedDirDialog() }
    }

    private fun tintSwitches() {
        val active = AppSettings.accentActive(activity)
        val checkedState = intArrayOf(android.R.attr.state_checked)
        val restState = intArrayOf()
        val track = ColorStateList(
            arrayOf(checkedState, restState),
            intArrayOf(active, themeColor(R.color.surface2))
        )
        val thumb = ColorStateList(
            arrayOf(checkedState, restState),
            intArrayOf(themeColor(R.color.surface), themeColor(R.color.surface))
        )
        listOf(
            R.id.autoConnectStartSwitch,
            R.id.autoReconnectSwitch,
            R.id.defaultDirectPushSwitch,
            R.id.readOnlyModeSwitch
        ).forEach { id ->
            root.findViewById<SwitchCompat>(id).apply {
                trackTintList = track
                thumbTintList = thumb
            }
        }
    }

    private fun keepAliveSummary(): String {
        val batteryOk = LegacyCompat.isIgnoringBatteryOptimizations(activity)
        val notificationOk = LegacyCompat.areNotificationsEnabled(activity)
        val pending = listOf(!batteryOk, !notificationOk).count { it }
        val oem = KeepAliveHelper.manufacturerName()
        return if (pending == 0) {
            activity.getString(R.string.keep_alive_ok, oem)
        } else {
            activity.getString(R.string.keep_alive_pending, oem, pending)
        }
    }

    private fun buildCastCapabilityText(): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            activity.getString(R.string.cast_summary_supported)
        } else {
            activity.getString(R.string.cast_summary_old)
        }
    }

    private fun showCastHelpDialog() {
        val sdk = Build.VERSION.SDK_INT
        val castLine = if (sdk >= Build.VERSION_CODES.LOLLIPOP) {
            activity.getString(R.string.cast_line_supported)
        } else {
            activity.getString(R.string.cast_line_old)
        }

        val touchLine = if (sdk >= Build.VERSION_CODES.N) {
            activity.getString(R.string.touch_supported)
        } else {
            activity.getString(R.string.touch_old)
        }

        val message = buildString {
            appendLine(castLine)
            appendLine()
            appendLine(touchLine)
            appendLine()
            appendLine(activity.getString(R.string.clipboard_help))
            appendLine()
            appendLine(activity.getString(R.string.group_broadcast_help))
            appendLine()
            appendLine(activity.getString(R.string.mirror_plan_help))
            appendLine()
            appendLine(activity.getString(R.string.mirror_entry_help))
        }

        val textView = TextView(activity).apply {
            text = message
            textSize = 13f
            setTextColor(themeColor(R.color.text_primary))
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val scroll = ScrollView(activity).apply { addView(textView) }

        AlertDialog.Builder(activity)
            .setTitle(R.string.section_remote)
            .setView(scroll)
            .setPositiveButton(R.string.ok, null)
            .show()
    }

    private fun showSavedDirDialog() {
        val intent = Intent(activity, FileBrowserActivity::class.java).apply {
            putExtra(FileBrowserActivity.EXTRA_MODE, FileBrowserActivity.MODE_CATEGORIES)
        }
        activity.startActivity(intent)
    }

    private fun showClipboardHistoryDialog() {
        fun buildContentView(): View {
            val records = ClipboardHistoryStore.getAll(activity)
            val container = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(8), dp(20), 0)
            }

            if (records.isEmpty()) {
                container.addView(TextView(activity).apply {
                    text = activity.getString(R.string.clipboard_history_empty)
                    textSize = 13f
                    setTextColor(themeColor(R.color.text_secondary))
                    setLineSpacing(dp(3).toFloat(), 1f)
                    setPadding(0, dp(12), 0, dp(12))
                })
            } else {
                records.forEach { item ->
                    val time = ClipboardHistoryStore.formatTime(item.optLong("time", 0L))
                    val content = item.optString("text", "")

                    val timeView = TextView(activity).apply {
                        text = time
                        textSize = 11f
                        setTextColor(themeColor(R.color.text_secondary))
                    }
                    val bodyView = TextView(activity).apply {
                        text = content
                        textSize = 14f
                        setTextColor(themeColor(R.color.text_primary))
                        setLineSpacing(dp(2).toFloat(), 1f)
                        setPadding(0, dp(5), 0, 0)
                        maxLines = 12
                    }
                    val card = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setBackgroundResource(R.drawable.bg_settings_card)
                        setPadding(dp(14), dp(11), dp(14), dp(12))
                        isClickable = true
                        setOnClickListener { copyToClipboard(content) }
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(10) }
                        addView(timeView)
                        addView(bodyView)
                    }
                    container.addView(card)
                }

                container.addView(TextView(activity).apply {
                    text = activity.getString(R.string.clipboard_history_hint)
                    textSize = 11f
                    setTextColor(themeColor(R.color.text_secondary))
                    setLineSpacing(dp(2).toFloat(), 1f)
                    setPadding(0, dp(2), 0, dp(8))
                })
            }

            return ScrollView(activity).apply { addView(container) }
        }

        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.clipboard_history)
            .setView(buildContentView())
            .setPositiveButton(R.string.ok, null)
            .setNegativeButton(R.string.history_clear, null)
            .create()

        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            if (ClipboardHistoryStore.getAll(activity).isEmpty()) {
                dialog.dismiss()
                return@setOnClickListener
            }
            AlertDialog.Builder(activity)
                .setTitle(R.string.clipboard_clear_title)
                .setMessage(R.string.clipboard_clear_confirm)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.history_clear) { _, _ ->
                    ClipboardHistoryStore.clear(activity)
                    toast(activity.getString(R.string.clipboard_cleared))
                    dialog.dismiss()
                }
                .show()
        }
    }

    private fun copyToClipboard(text: String) {
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("clipboard-history", text))
        toast(activity.getString(R.string.clipboard_copied))
    }

    private fun buildAboutText(): String {
        val version = try {
            activity.packageManager.getPackageInfo(activity.packageName, 0).versionName ?: "unknown"
        } catch (_: Exception) {
            "unknown"
        }
        return "v$version · ${Build.MODEL} · Android ${Build.VERSION.RELEASE}"
    }

    private fun showPasscodeDialog() {
        val input = EditText(activity).apply {
            hint = activity.getString(R.string.passcode_hint)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextColor(themeColor(R.color.text_primary))
            setHintTextColor(themeColor(R.color.text_secondary))
            setBackgroundResource(R.drawable.bg_dialog_input)
            setPadding(dp(14), dp(13), dp(14), dp(13))
            textSize = 15f
        }
        val hint = TextView(activity).apply {
            text = activity.getString(R.string.passcode_verified_hint)
            textSize = 13f
            setTextColor(themeColor(R.color.text_secondary))
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(dp(20), 0, dp(20), dp(10))
        }
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(hint)
            addView(input)
        }

        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.hidden_overview_title)
            .setView(container)
            .setPositiveButton(R.string.enter, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)

        dialog.show()
        styleDarkDialog(dialog)
        input.requestFocus()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val passcode = input.text?.toString().orEmpty().trim()
            if (passcode == BuildConfig.HIDDEN_PASSCODE) {
                dialog.dismiss()
                Diagnostics.log(activity, "HiddenEntry", "口令验证通过，打开设备概览")
                showDeviceOverviewDialog()
            } else {
                input.error = activity.getString(R.string.passcode_incorrect)
                Diagnostics.log(activity, "HiddenEntry", "口令验证失败")
            }
        }
    }

    private fun showDeviceOverviewDialog() {
        val content = TextView(activity).apply {
            text = activity.getString(R.string.reading_devices)
            textSize = 13f
            setTextColor(themeColor(R.color.text_primary))
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(20), dp(10), dp(20), dp(4))
        }
        val scroll = ScrollView(activity).apply { addView(content) }

        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.device_overview_title)
            .setView(scroll)
            .setNegativeButton(R.string.close, null)
            .setNeutralButton(R.string.refresh, null)
            .create()
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)
        dialog.show()
        styleDarkDialog(dialog)
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            content.text = activity.getString(R.string.refreshing)
            loadDeviceOverview(content)
        }
        loadDeviceOverview(content)
    }

    private fun styleDarkDialog(dialog: AlertDialog) {
        dialog.window?.setBackgroundDrawableResource(R.drawable.bg_dialog_card)
        dialog.findViewById<TextView>(android.R.id.title)?.setTextColor(themeColor(R.color.text_primary))
        dialog.findViewById<TextView>(android.R.id.message)?.setTextColor(themeColor(R.color.text_secondary))
        val accent = AppSettings.accentActive(activity)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(accent)
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(themeColor(R.color.text_secondary))
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(accent)
    }

    private fun loadDeviceOverview(target: TextView) {
        val savedUrl = prefs.getString("server_url", null) ?: ""
        val base = try {
            ServerConfig.panelUrl(savedUrl)
        } catch (e: Exception) {
            target.text = activity.getString(R.string.server_url_invalid, e.message)
            return
        }
        val currentDeviceId = prefs.getString("device_id", "") ?: ""

        Thread {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL("$base/api/devices").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 6000
                    readTimeout = 8000
                    requestMethod = "GET"
                }
                val code = connection.responseCode
                val body = (if (code in 200..299) connection.inputStream else connection.errorStream)
                    ?.bufferedReader()?.use { it.readText() }
                    .orEmpty()
                if (code !in 200..299) {
                    showOverviewText(target, activity.getString(R.string.read_failed_http, code))
                    return@Thread
                }
                showOverviewText(target, formatDeviceOverview(body, currentDeviceId))
            } catch (e: Exception) {
                showOverviewText(target, activity.getString(R.string.cannot_connect_server, e.message))
            } finally {
                connection?.disconnect()
            }
        }.start()
    }

    private fun formatDeviceOverview(body: String, currentDeviceId: String): String {
        val root = JSONObject(body)
        val activeArray = root.optJSONArray("devices")
        val info = root.optJSONObject("device_info")
        val activeIds = HashSet<String>()
        if (activeArray != null) {
            for (i in 0 until activeArray.length()) {
                activeArray.optString(i).takeIf { it.isNotBlank() }?.let(activeIds::add)
            }
        }

        val allIds = LinkedHashSet(activeIds)
        if (info != null) {
            val keys = info.keys()
            while (keys.hasNext()) allIds.add(keys.next())
        }

        if (allIds.isEmpty()) return activity.getString(R.string.no_server_devices)

        return buildString {
            appendLine(activity.getString(R.string.overview_summary, activeIds.size, allIds.size))
            appendLine()
            allIds.sortedByDescending { it in activeIds }.forEach { id ->
                val item = info?.optJSONObject(id)
                val online = id in activeIds
                val name = item?.optString("device_name")?.takeIf { it.isNotBlank() }
                    ?: item?.optString("model")?.takeIf { it.isNotBlank() }
                    ?: id
                val model = item?.optString("model").orEmpty()
                val android = item?.optString("android_version").orEmpty()
                val battery = item?.opt("battery")
                val heartbeat = item?.optString("last_heartbeat").orEmpty()
                    .replace("T", " ")
                    .takeIf { it.isNotBlank() }

                append(if (online) "🟢 " else "⚪ ")
                append(name)
                if (id == currentDeviceId) append("（${activity.getString(R.string.local_device)}）")
                appendLine()
                append("   ${activity.getString(R.string.label_id)}：").appendLine(id)
                if (model.isNotBlank() && model != name) append("   ${activity.getString(R.string.label_model)}：").appendLine(model)
                if (android.isNotBlank() && android != activity.getString(R.string.unknown)) {
                    append("   ${activity.getString(R.string.label_system)}：Android ").appendLine(android)
                }
                if (battery != null && battery != JSONObject.NULL) {
                    append("   ${activity.getString(R.string.label_battery)}：").append(battery).appendLine("%")
                }
                append("   ${activity.getString(R.string.label_status)}：").append(if (online) activity.getString(R.string.status_connected) else activity.getString(R.string.status_disconnected))
                if (!heartbeat.isNullOrBlank()) append(" · ${activity.getString(R.string.label_last_heartbeat)} ").append(heartbeat.take(19))
                appendLine()
                appendLine()
            }
        }.trimEnd()
    }

    private fun showOverviewText(target: TextView, text: String) {
        mainHandler.post {
            if (!activity.isFinishing && !activity.isDestroyed) target.text = text
        }
    }

    private fun dp(value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()

    private fun toast(text: String) {
        Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val HIDDEN_ENTRY_TAPS = 8
        private const val TITLE_TAP_RESET_MS = 1500L
    }
}
