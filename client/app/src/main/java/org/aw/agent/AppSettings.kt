package org.aw.agent

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import java.util.Locale

/**
 * 外观与语言偏好。主题和语言都先存在本机 SharedPreferences，不依赖服务端同步。
 */
object AppSettings {
    private const val PREFS = "config"
    private const val KEY_THEME = "theme_mode"
    private const val KEY_LANG = "app_lang"
    private const val KEY_ACCENT = "accent"
    private const val KEY_DYNAMIC = "dynamic_color"

    const val THEME_SYSTEM = "system"
    const val THEME_LIGHT = "light"
    const val THEME_DARK = "dark"

    const val LANG_SYSTEM = "system"
    const val LANG_ZH_CN = "zh-CN"
    const val LANG_EN = "en"
    const val LANG_ZH_TW = "zh-TW"

    const val ACCENT_BLUE = "blue"
    const val ACCENT_PURPLE = "purple"
    const val ACCENT_GREEN = "green"
    const val ACCENT_ORANGE = "orange"

    val ACCENTS = listOf(ACCENT_BLUE, ACCENT_PURPLE, ACCENT_GREEN, ACCENT_ORANGE)

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun themeMode(context: Context): String {
        val saved = prefs(context).getString(KEY_THEME, THEME_SYSTEM) ?: THEME_SYSTEM
        return if (saved in listOf(THEME_SYSTEM, THEME_LIGHT, THEME_DARK)) saved else THEME_SYSTEM
    }

    fun language(context: Context): String {
        val saved = prefs(context).getString(KEY_LANG, LANG_SYSTEM) ?: LANG_SYSTEM
        return if (saved in listOf(LANG_SYSTEM, LANG_ZH_CN, LANG_EN, LANG_ZH_TW)) saved else LANG_SYSTEM
    }

    fun accent(context: Context): String {
        val saved = prefs(context).getString(KEY_ACCENT, ACCENT_BLUE) ?: ACCENT_BLUE
        return if (saved in ACCENTS) saved else ACCENT_BLUE
    }

    fun setAccent(context: Context, key: String) {
        prefs(context).edit().putString(KEY_ACCENT, key).apply()
    }

    /** Android 12（API 31）及以上才支持壁纸动态取色 */
    fun isDynamicColorSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    /** 是否启用 Material You 动态配色：受系统版本与开关共同约束 */
    fun dynamicColorEnabled(context: Context): Boolean =
        isDynamicColorSupported() && prefs(context).getBoolean(KEY_DYNAMIC, false)

    fun setDynamicColor(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_DYNAMIC, enabled).apply()
    }

    /** 从当前主题属性解析颜色，解析不到时回落预设色 */
    private fun themeColor(context: Context, attr: Int, fallback: Int): Int {
        val ta = context.obtainStyledAttributes(intArrayOf(attr))
        val color = ta.getColor(0, fallback)
        ta.recycle()
        return color
    }

    /** 主操作色（按钮背景、强调文字）；动态配色开启时取主题动态主色 */
    fun accentPrimary(context: Context): Int {
        if (dynamicColorEnabled(context)) {
            return themeColor(
                context,
                com.google.android.material.R.attr.colorPrimary,
                primaryByKey(accent(context))
            )
        }
        return primaryByKey(accent(context))
    }

    /** 浅一档激活色（导航高亮、可点文字、开关选中）；动态配色开启时取主题变体色 */
    fun accentActive(context: Context): Int {
        if (dynamicColorEnabled(context)) {
            return themeColor(
                context,
                com.google.android.material.R.attr.colorPrimaryVariant,
                accentPrimary(context)
            )
        }
        return activeByKey(accent(context))
    }

    fun primaryByKey(key: String): Int = when (key) {
        ACCENT_PURPLE -> 0xFF8B5CF6.toInt()
        ACCENT_GREEN -> 0xFF22C55E.toInt()
        ACCENT_ORANGE -> 0xFFF97316.toInt()
        else -> 0xFF3B82F6.toInt()
    }

    fun activeByKey(key: String): Int = when (key) {
        ACCENT_PURPLE -> 0xFFA78BFA.toInt()
        ACCENT_GREEN -> 0xFF4ADE80.toInt()
        ACCENT_ORANGE -> 0xFFFB923C.toInt()
        else -> 0xFF60A5FA.toInt()
    }

    fun setTheme(context: Context, mode: String) {
        prefs(context).edit().putString(KEY_THEME, mode).apply()
        applyTheme()
    }

    fun setLanguage(context: Context, lang: String) {
        prefs(context).edit().putString(KEY_LANG, lang).apply()
        // 同步给 AppCompat；在 Android 13+ 会进一步写入系统 per-app 语言，
        // 让最近任务/系统设置等系统界面里的应用名也有机会跟随。
        val locales = when (lang) {
            LANG_EN -> LocaleListCompat.forLanguageTags("en")
            LANG_ZH_TW -> LocaleListCompat.forLanguageTags("zh-TW")
            LANG_ZH_CN -> LocaleListCompat.forLanguageTags("zh-CN")
            else -> LocaleListCompat.getEmptyLocaleList()
        }
        AppCompatDelegate.setApplicationLocales(locales)
    }

    /**
     * 切换语言后清空任务栈并重启主页，确保后台的主页、动态构建的卡片和各页面
     * 全部按新语言重建（仅 recreate 当前二级页无法刷新返回后的主页）。
     * 不杀进程，前台连接服务不受影响。
     */
    fun restartTask(context: Context) {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
        if (launch != null) {
            launch.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            )
            context.startActivity(launch)
        }
        if (context is Activity) context.finish()
    }

    fun applyTheme() {
        val mode = when (themeMode(AwAgentApp.instance)) {
            THEME_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
            THEME_DARK -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        AppCompatDelegate.setDefaultNightMode(mode)
    }

    private fun resolvedLocale(context: Context): Locale {
        return when (language(context)) {
            LANG_EN -> Locale("en")
            LANG_ZH_TW -> Locale("zh", "TW")
            LANG_ZH_CN -> Locale("zh", "CN")
            else -> {
                val system = Locale.getDefault()
                val tag = system.language
                if (tag == "zh") {
                    val country = system.country ?: ""
                    if (country in listOf("TW", "HK", "MO")) Locale("zh", "TW") else Locale("zh", "CN")
                } else Locale("en")
            }
        }
    }

    fun wrap(context: Context): ContextWrapper {
        val locale = resolvedLocale(context)
        val config = Configuration(context.resources.configuration)
        config.setLocale(locale)
        return ContextWrapper(context.createConfigurationContext(config))
    }
}
