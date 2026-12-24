// ==================== 应用主入口 ====================
package org.aw.agent

import android.app.Application
import android.content.Context
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.DynamicColorsOptions

class AwAgentApp : Application() {
    companion object {
        lateinit var instance: AwAgentApp
            private set
    }

    override fun attachBaseContext(base: Context) {
        // 让 Application/前台服务/通知等非 Activity 资源也使用应用内所选语言。
        super.attachBaseContext(AppSettings.wrap(base))
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        AppSettings.applyTheme()
        // 动态配色（Material You）：仅在开关开启且 Android 12+ 时，把系统壁纸动态色覆盖到各 Activity 主题；
        // 关闭或低版本时 precondition 不通过，回落预设主题与主色。
        val options = DynamicColorsOptions.Builder()
            .setPrecondition { activity, _ -> AppSettings.dynamicColorEnabled(activity) }
            .build()
        DynamicColors.applyToActivitiesIfAvailable(this, options)
        Diagnostics.init(this)
        DiscoveryListener.start()
    }
}
