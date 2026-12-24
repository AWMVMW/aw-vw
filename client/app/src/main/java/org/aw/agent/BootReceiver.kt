package org.aw.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

/**
 * 开机完成后按用户设置尝试恢复长连接。
 * 国产 ROM 可能仍被“自启动管理”拦截，这属于系统策略，需要在保活中心引导手动允许。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return

        val prefs = context.getSharedPreferences("config", Context.MODE_PRIVATE)
        val autoConnect = prefs.getBoolean("auto_connect_on_start", true)
        val resumeWanted = prefs.getBoolean("resume_on_start", true)
        val hasServer = !prefs.getString("server_url", "").isNullOrBlank()

        if (!autoConnect || !resumeWanted || !hasServer) return

        val service = Intent(context, ConnectionService::class.java)
        runCatching { ContextCompat.startForegroundService(context, service) }
    }
}
