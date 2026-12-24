package org.aw.console

import android.app.Application
import android.content.Context

/**
 * 应用入口：在 Application 层按已选语言包装上下文，保证各 Activity 与系统服务读取到对应语言资源。
 */
class ConsoleApp : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(AppSettings.wrap(base))
    }

    override fun onCreate() {
        super.onCreate()
        // 尽早安装崩溃落盘：BootReceiver / Service 等组件在 Activity 启动前
        // 崩溃时，也能在「关于页 → 反馈 → 崩溃日志」里看到记录。
        Diagnostics.init(this)
    }
}
