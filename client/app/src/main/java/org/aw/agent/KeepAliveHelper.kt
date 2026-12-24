package org.aw.agent

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * 国产 ROM 保活相关设置跳转。
 *
 * 厂商没有公开统一的“自启动是否允许”查询接口，因此这里只负责：
 * 1. 尽量跳到对应设置页；
 * 2. 跳不过去时回退到系统应用详情；
 * 3. 给出当前厂商需要手动检查的路径说明。
 */
object KeepAliveHelper {

    data class Status(
        val connected: Boolean,
        val autoConnect: Boolean,
        val autoReconnect: Boolean,
        val resumeWanted: Boolean,
        val notifications: Boolean,
        val batteryWhitelisted: Boolean
    )

    fun status(context: Context): Status {
        val prefs = context.getSharedPreferences("config", Context.MODE_PRIVATE)
        return Status(
            connected = ConnectionService.isConnected,
            autoConnect = prefs.getBoolean("auto_connect_on_start", true),
            autoReconnect = prefs.getBoolean("auto_reconnect", true),
            resumeWanted = prefs.getBoolean("resume_on_start", true),
            notifications = LegacyCompat.areNotificationsEnabled(context),
            batteryWhitelisted = LegacyCompat.isIgnoringBatteryOptimizations(context)
        )
    }

    fun manufacturerKey(): String {
        val m = Build.MANUFACTURER.lowercase()
        val b = Build.BRAND.lowercase()
        return when {
            m.contains("xiaomi") || b.contains("xiaomi") ||
                m.contains("redmi") || b.contains("redmi") ||
                b.contains("poco") -> "xiaomi"

            m.contains("oppo") || b.contains("oppo") ||
                m.contains("oneplus") || b.contains("oneplus") ||
                m.contains("realme") || b.contains("realme") -> "oppo"

            m.contains("vivo") || b.contains("vivo") ||
                m.contains("iqoo") || b.contains("iqoo") -> "vivo"

            m.contains("huawei") || b.contains("huawei") ||
                m.contains("honor") || b.contains("honor") -> "huawei"

            m.contains("samsung") || b.contains("samsung") -> "samsung"

            m.contains("meizu") || b.contains("meizu") -> "meizu"

            m.contains("smartisan") || b.contains("smartisan") ||
                m.contains("yulong") || b.contains("yulong") -> "smartisan"

            else -> "other"
        }
    }

    fun manufacturerName(): String = when (manufacturerKey()) {
        "xiaomi" -> "小米 / 红米 / POCO"
        "oppo" -> "OPPO / 一加 / realme"
        "vivo" -> "vivo / iQOO"
        "huawei" -> "华为 / 荣耀"
        "samsung" -> "三星"
        "meizu" -> "魅族"
        "smartisan" -> "锤子 / 坚果"
        else -> "原生 / 其他安卓"
    }

    fun guideText(): String = when (manufacturerKey()) {
        "xiaomi" -> """
            小米 / 红米 / POCO 建议检查：
            1. 设置 → 应用设置 → 应用管理 → AW 被控端 → 自启动，允许自启动。
            2. 同一页面进入“电池省电策略”，选择“无限制”。
            3. 打开多任务界面，长按或下拉AW 被控端卡片，点锁形图标加锁。
            4. 如安装了手机管家，清理加速时不要勾选本应用。
        """.trimIndent()

        "oppo" -> """
            OPPO / 一加 / realme 建议检查：
            1. 设置 → 应用 → 自启动管理，允许AW 被控端自启动和关联启动。
            2. 设置 → 电池 → 应用耗电管理 / 后台耗电管理，允许本应用完全后台行为。
            3. 多任务界面下拉应用卡片并锁定，避免一键清理。
            4. 若有“睡眠待机优化”或“应用休眠”，把本应用加入例外。
        """.trimIndent()

        "vivo" -> """
            vivo / iQOO 建议检查：
            1. i 管家 → 应用管理 → 权限管理 → 自启动，允许AW 被控端。
            2. 设置 → 电池 → 后台耗电管理，允许本应用高耗电后台运行。
            3. 多任务界面下拉卡片加锁。
            4. 一键加速前不要勾选AW 被控端。
        """.trimIndent()

        "huawei" -> """
            华为 / 荣耀 建议检查：
            1. 手机管家 → 应用启动管理，关闭自动管理后手动允许自启动、关联启动和后台活动。
            2. 设置 → 电池 → 启动管理 / 更多电池设置，允许后台活动。
            3. 多任务界面给AW 被控端加锁。
            4. 清理加速时将本应用加入保护名单。
        """.trimIndent()

        "samsung" -> """
            三星建议检查：
            1. 设置 → 应用 → AW 被控端 → 电池，选择“不受限制”。
            2. 设置 → 电池和设备维护 → 电池 → 后台使用限制，关闭“让未使用的应用进入休眠”或将本应用加入例外。
            3. 多任务界面锁定应用卡片。
            4. 如开启自适应电池，首次使用后保持几天不要手动划掉应用。
        """.trimIndent()

        "meizu" -> """
            魅族建议检查：
            1. 手机管家 → 权限管理 → 自启动管理，允许AW 被控端。
            2. 手机管家 → 省电模式 → 后台管理，允许后台运行。
            3. 多任务界面锁定应用卡片。
        """.trimIndent()

        "smartisan" -> """
            锤子 / 坚果 Smartisan OS 建议检查：
            1. 安全中心 → 权限管理 → 自启动管理，允许AW 被控端自启动。
            2. 安全中心 → 省电管理 / 电池，允许本应用后台运行，清理时不要勾选。
            3. 多任务界面下拉或长按应用卡片，加入锁定/白名单。
        """.trimIndent()

        else -> """
            原生或其他安卓系统建议检查：
            1. 系统设置 → 应用 → AW 被控端 → 电池，选择“不受限制”或允许后台活动。
            2. 允许通知，避免前台服务状态被系统折叠后误清理。
            3. 多任务界面锁定AW 被控端卡片。
            4. 如果系统有“自动休眠 / 深度清理 / 省电模式”，把本应用加入例外。
        """.trimIndent()
    }

    fun appDetailsIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun notificationSettingsIntent(context: Context): Intent {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        } else {
            appDetailsIntent(context)
        }
        return intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    @android.annotation.SuppressLint("BatteryLife")
    fun batteryOptimizationIntent(context: Context): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            appDetailsIntent(context)
        }
    }

    /** 厂商自启动页没有统一 API，按常见 ROM 组件依次尝试。 */
    fun autoStartIntent(context: Context): Intent? {
        val candidates = when (manufacturerKey()) {
            "xiaomi" -> listOf(
                ComponentName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity"
                )
            )

            "oppo" -> listOf(
                ComponentName(
                    "com.coloros.safecenter",
                    "com.coloros.safecenter.permission.startup.StartupAppListActivity"
                ),
                ComponentName(
                    "com.coloros.safecenter",
                    "com.coloros.safecenter.startupapp.StartupAppListActivity"
                ),
                ComponentName(
                    "com.oppo.safe",
                    "com.oppo.safe.permission.startup.StartupAppListActivity"
                )
            )

            "vivo" -> listOf(
                ComponentName(
                    "com.iqoo.secure",
                    "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"
                ),
                ComponentName(
                    "com.vivo.permissionmanager",
                    "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"
                )
            )

            "huawei" -> listOf(
                ComponentName(
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
                ),
                ComponentName(
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.optimize.process.ProtectActivity"
                )
            )

            "meizu" -> listOf(
                ComponentName(
                    "com.meizu.safe",
                    "com.meizu.safe.security.SHOW_APPSEC"
                )
            )

            else -> emptyList()
        }

        for (cn in candidates) {
            val intent = Intent().setComponent(cn).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (context.packageManager.resolveActivity(intent, 0) != null) return intent
        }

        // 三星、Pixel 和大部分新系统没有独立自启动页，应用详情里的电池/通知设置更有效。
        return null
    }

    fun openAutoStartOrDetails(context: Context): Boolean {
        val special = autoStartIntent(context)
        if (special != null && runCatching { context.startActivity(special) }.isSuccess) {
            return true
        }
        context.startActivity(appDetailsIntent(context))
        return false
    }
}
