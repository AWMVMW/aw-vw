package org.aw.console

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 主控端壳的设备信息与反馈助手。
 * 只收集壳自身与连接相关的脱敏信息，不包含登录 Cookie、面板密码或连接密钥。
 */
object Diagnostics {

    fun deviceInfo(context: Context, serverUrl: String): String {
        val versionName = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
        } catch (_: Exception) {
            "unknown"
        }
        val versionCode = try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
            else @Suppress("DEPRECATION") info.versionCode.toLong()
        } catch (_: Exception) {
            0L
        }
        return buildString {
            appendLine("应用：AW 主控端 $versionName ($versionCode)")
            appendLine("构建渠道：${BuildConfig.BUILD_CHANNEL}")
            appendLine("构建时间：${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(BuildConfig.BUILD_TIME))}")
            appendLine("Git 提交：${BuildConfig.GIT_COMMIT}")
            appendLine("包名：${context.packageName}")
            appendLine("厂商：${Build.MANUFACTURER} ${Build.BRAND}")
            appendLine("型号：${Build.MODEL} (${Build.DEVICE})")
            appendLine("系统：Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}")
            appendLine("服务器：$serverUrl")
            appendLine("生成时间：${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
        }
    }

    fun copyDeviceInfo(context: Context, serverUrl: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("AW 主控端设备信息", deviceInfo(context, serverUrl)))
    }

    /** 调起邮件应用反馈；没有邮件应用时复制设备信息到剪贴板兜底。 */
    fun shareFeedbackEmail(context: Context, serverUrl: String) {
        val body = buildString {
            appendLine("请描述遇到的问题、复现步骤和发生时间：")
            appendLine()
            appendLine("---------- 设备信息 ----------")
            append(deviceInfo(context, serverUrl))
        }

        val versionName = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
        } catch (_: Exception) {
            ""
        }

        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "message/rfc822"
            putExtra(Intent.EXTRA_EMAIL, arrayOf("awmvmw@gmail.com"))
            putExtra(Intent.EXTRA_SUBJECT, "AW 主控端 App 问题反馈 $versionName")
            putExtra(Intent.EXTRA_TEXT, body)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(Intent.createChooser(intent, "发送问题反馈").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (_: Exception) {
            copyDeviceInfo(context, serverUrl)
            Toast.makeText(
                context,
                "未找到邮件应用，设备信息已复制，可手动粘贴反馈",
                Toast.LENGTH_LONG
            ).show()
        }
    }
}
