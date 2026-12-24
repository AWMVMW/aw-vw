package org.aw.console

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import java.util.Locale

/**
 * 主控壳语言偏好。主题/外观由系统 DayNight 与面板控制，这里只管理应用内语言。
 * 语言选择先存在本机 SharedPreferences，不依赖服务端同步。
 */
object AppSettings {
    private const val PREFS = "console_settings"
    private const val KEY_LANG = "app_lang"

    const val LANG_SYSTEM = "system"
    const val LANG_ZH_CN = "zh-CN"
    const val LANG_EN = "en"
    const val LANG_ZH_TW = "zh-TW"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun language(context: Context): String {
        val saved = prefs(context).getString(KEY_LANG, LANG_SYSTEM) ?: LANG_SYSTEM
        return if (saved in listOf(LANG_SYSTEM, LANG_ZH_CN, LANG_EN, LANG_ZH_TW)) saved else LANG_SYSTEM
    }

    fun setLanguage(context: Context, lang: String) {
        prefs(context).edit().putString(KEY_LANG, lang).apply()
        // 同步给 AppCompat；Android 13+ 会进一步写入系统 per-app 语言。
        val locales = when (lang) {
            LANG_EN -> LocaleListCompat.forLanguageTags("en")
            LANG_ZH_TW -> LocaleListCompat.forLanguageTags("zh-TW")
            LANG_ZH_CN -> LocaleListCompat.forLanguageTags("zh-CN")
            else -> LocaleListCompat.getEmptyLocaleList()
        }
        AppCompatDelegate.setApplicationLocales(locales)
    }

    /**
     * 切换语言后清空任务栈并重启主页，确保后台主页与已构建界面全部按新语言重建。
     * 不杀进程，前台本地服务不受影响。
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

    fun wrap(context: Context): Context {
        val locale = resolvedLocale(context)
        val config = Configuration(context.resources.configuration)
        config.setLocale(locale)
        // createConfigurationContext 返回的本身就是 ContextImpl，不能再包一层
        // ContextWrapper：否则 BroadcastReceiver 实例化时 ActivityThread 会把
        // Application base 强转成 ContextImpl 而抛 ClassCastException。
        return context.createConfigurationContext(config)
    }
}
