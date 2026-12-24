package org.aw.agent

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat

/**
 * 「界面设置」二级页：主题模式、动态配色、主色与语言。
 * 从主页设置面板折叠进来，主页只保留入口行。
 */
class InterfaceSettingsActivity : AppCompatActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppSettings.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.page_interface_settings)

        findViewById<View>(R.id.backBtn).setOnClickListener { finish() }

        findViewById<View>(R.id.themeRow).setOnClickListener { showThemeDialog() }
        findViewById<View>(R.id.langRow).setOnClickListener { showLanguageDialog() }

        findViewById<SwitchCompat>(R.id.dynamicColorSwitch).apply {
            isChecked = AppSettings.dynamicColorEnabled(this@InterfaceSettingsActivity)
            isEnabled = AppSettings.isDynamicColorSupported()
            setOnCheckedChangeListener { _, checked ->
                AppSettings.setDynamicColor(this@InterfaceSettingsActivity, checked)
                recreate()
            }
        }

        bindAccentPalette()
        refresh()
        tintDynamicSwitch()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        findViewById<TextView>(R.id.themeSummary).text = themeLabel()
        findViewById<TextView>(R.id.langSummary).text = languageLabel()
        updateDynamicColorUi()
    }

    /** 动态配色开关的副标题、可用性与主色色板置灰状态同步 */
    private fun updateDynamicColorUi() {
        val supported = AppSettings.isDynamicColorSupported()
        val enabled = AppSettings.dynamicColorEnabled(this)
        findViewById<SwitchCompat>(R.id.dynamicColorSwitch).isEnabled = supported
        findViewById<TextView>(R.id.dynamicColorSummary).text = when {
            !supported -> getString(R.string.dynamic_color_unsupported)
            enabled -> getString(R.string.dynamic_color_on)
            else -> getString(R.string.dynamic_color_hint)
        }
        bindAccentPalette()
    }

    private fun themeLabel(): String = when (AppSettings.themeMode(this)) {
        AppSettings.THEME_LIGHT -> getString(R.string.theme_light)
        AppSettings.THEME_DARK -> getString(R.string.theme_dark)
        else -> getString(R.string.theme_system)
    }

    private fun languageLabel(): String = when (AppSettings.language(this)) {
        AppSettings.LANG_EN -> getString(R.string.lang_en)
        AppSettings.LANG_ZH_TW -> getString(R.string.lang_zh_tw)
        AppSettings.LANG_ZH_CN -> getString(R.string.lang_zh_cn)
        else -> getString(R.string.lang_system)
    }

    private fun showThemeDialog() {
        val values = listOf(AppSettings.THEME_SYSTEM, AppSettings.THEME_LIGHT, AppSettings.THEME_DARK)
        val labels = values.map {
            when (it) {
                AppSettings.THEME_LIGHT -> getString(R.string.theme_light)
                AppSettings.THEME_DARK -> getString(R.string.theme_dark)
                else -> getString(R.string.theme_system)
            }
        }.toTypedArray()
        val checked = values.indexOf(AppSettings.themeMode(this))
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.theme_mode))
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                AppSettings.setTheme(this, values[which])
                dialog.dismiss()
                recreate()
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    private fun showLanguageDialog() {
        val values = listOf(AppSettings.LANG_SYSTEM, AppSettings.LANG_ZH_CN, AppSettings.LANG_EN, AppSettings.LANG_ZH_TW)
        val labels = values.map {
            when (it) {
                AppSettings.LANG_EN -> getString(R.string.lang_en)
                AppSettings.LANG_ZH_TW -> getString(R.string.lang_zh_tw)
                AppSettings.LANG_ZH_CN -> getString(R.string.lang_zh_cn)
                else -> getString(R.string.lang_system)
            }
        }.toTypedArray()
        val checked = values.indexOf(AppSettings.language(this))
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.language))
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                AppSettings.setLanguage(this, values[which])
                dialog.dismiss()
                // 清空任务栈重启，使主页及所有已构建界面立即整体换语言。
                AppSettings.restartTask(this)
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    private fun bindAccentPalette() {
        val palette = findViewById<LinearLayout>(R.id.accentPalette)
        palette.removeAllViews()
        val dynamic = AppSettings.dynamicColorEnabled(this)
        val current = AppSettings.accent(this)
        AppSettings.ACCENTS.forEachIndexed { index, key ->
            val selected = key == current
            val size = dp(if (selected) 26 else 22)
            val dot = View(this)
            val circle = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(AppSettings.primaryByKey(key))
                if (selected) setStroke(dp(2), ContextCompat.getColor(this@InterfaceSettingsActivity, R.color.text_primary))
            }
            dot.background = circle
            dot.isClickable = !dynamic
            dot.alpha = if (dynamic) 0.35f else 1f
            dot.setOnClickListener {
                if (dynamic || AppSettings.accent(this) == key) return@setOnClickListener
                AppSettings.setAccent(this, key)
                bindAccentPalette()
                tintDynamicSwitch()
            }
            val lp = LinearLayout.LayoutParams(size, size).apply {
                marginStart = dp(if (index == 0) 0 else 10)
            }
            dot.layoutParams = lp
            dot.contentDescription = accentLabelByKey(key)
            palette.addView(dot)
        }
    }

    private fun accentLabelByKey(key: String): String = when (key) {
        AppSettings.ACCENT_PURPLE -> getString(R.string.accent_purple)
        AppSettings.ACCENT_GREEN -> getString(R.string.accent_green)
        AppSettings.ACCENT_ORANGE -> getString(R.string.accent_orange)
        else -> getString(R.string.accent_blue)
    }

    private fun tintDynamicSwitch() {
        val active = AppSettings.accentActive(this)
        val checkedState = intArrayOf(android.R.attr.state_checked)
        val restState = intArrayOf()
        val track = ColorStateList(
            arrayOf(checkedState, restState),
            intArrayOf(active, ContextCompat.getColor(this, R.color.surface2))
        )
        val thumb = ColorStateList(
            arrayOf(checkedState, restState),
            intArrayOf(ContextCompat.getColor(this, R.color.surface), ContextCompat.getColor(this, R.color.surface))
        )
        findViewById<SwitchCompat>(R.id.dynamicColorSwitch).apply {
            trackTintList = track
            thumbTintList = thumb
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
