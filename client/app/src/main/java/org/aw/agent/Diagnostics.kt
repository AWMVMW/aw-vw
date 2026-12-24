package org.aw.agent

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 本机诊断信息：
 * - 未捕获异常只写自己的崩溃文件，然后交给系统默认处理器正常退出；
 * - 轻量运行日志按天追加，不依赖普通应用无权读取的系统 logcat；
 * - 导出 ZIP 时只包含崩溃、应用日志和脱敏设备信息，不包含连接密钥/设备 Token。
 */
object Diagnostics {

    private const val MAX_LOG_BYTES = 512L * 1024L
    private const val KEEP_FILES = 8
    private val timestampFormat = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
    private val dayFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)

    fun init(context: Context) {
        val appContext = context.applicationContext
        log(appContext, "App", "进程启动，版本 ${versionName()} (${versionCode()})/${BuildConfig.BUILD_CHANNEL}")

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                writeCrash(appContext, thread, throwable)
            } catch (_: Throwable) {
                // 崩溃处理器里不能再抛异常。
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    fun log(context: Context, tag: String, message: String) {
        try {
            val dir = File(context.filesDir, "logs").apply { mkdirs() }
            val file = File(dir, "app-${dayFormat.format(Date())}.log")
            if (file.exists() && file.length() > MAX_LOG_BYTES) {
                val old = File(dir, "app-${dayFormat.format(Date())}.old.log")
                if (old.exists()) old.delete()
                file.renameTo(old)
            }
            file.appendText(
                "${SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())} " +
                    "[$tag] $message\n"
            )
            cleanup(dir, "app-")
        } catch (_: Exception) {
            // 日志失败不能影响主流程。
        }
    }

    fun crashFiles(context: Context): List<File> {
        val dir = File(context.filesDir, "crashes")
        return dir.listFiles { f -> f.isFile && f.name.endsWith(".txt") }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }

    fun latestCrashText(context: Context): String? {
        return crashFiles(context).firstOrNull()?.takeIf { it.length() > 0 }?.readText()
    }

    fun deviceInfo(context: Context): String {
        val prefs = context.getSharedPreferences("config", Context.MODE_PRIVATE)
        val serverUrl = prefs.getString("server_url", "") ?: ""
        val deviceId = prefs.getString("device_id", "") ?: ""
        val operator = prefs.getString("operator_name", "") ?: ""
        return buildString {
            appendLine("应用：AW 被控端 ${versionName()} (${versionCode()})")
            appendLine("构建渠道：${BuildConfig.BUILD_CHANNEL}")
            appendLine("构建时间：${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(BuildConfig.BUILD_TIME))}")
            appendLine("Git 提交：${BuildConfig.GIT_COMMIT}")
            appendLine("包名：${context.packageName}")
            appendLine("厂商：${Build.MANUFACTURER} ${Build.BRAND}")
            appendLine("型号：${Build.MODEL} (${Build.DEVICE})")
            appendLine("系统：Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}")
            appendLine("服务器：$serverUrl")
            appendLine("设备 ID：$deviceId")
            if (operator.isNotBlank()) appendLine("最近控制者：$operator")
            appendLine("无障碍就绪：${AwAccessibilityService.isReady()}")
            appendLine("生成时间：${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
        }
    }

    fun copyDeviceInfo(context: Context) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("AW 被控端设备信息", deviceInfo(context)))
    }

    fun exportZip(context: Context): File {
        val appContext = context.applicationContext
        val outDir = File(appContext.cacheDir, "diagnostics").apply { mkdirs() }
        outDir.listFiles { f -> f.name.endsWith(".zip") }?.forEach { it.delete() }
        val zipFile = File(outDir, "aw-agent-logs-${timestampFormat.format(Date())}.zip")

        ZipOutputStream(zipFile.outputStream()).use { zip ->
            writeTextEntry(zip, "device-info.txt", deviceInfo(appContext))

            File(appContext.filesDir, "crashes").listFiles()
                ?.filter { it.isFile && it.extension == "txt" }
                ?.sortedByDescending { it.lastModified() }
                ?.take(KEEP_FILES)
                ?.forEach { writeFileEntry(zip, "crashes/${it.name}", it) }

            File(appContext.filesDir, "logs").listFiles()
                ?.filter { it.isFile && it.name.endsWith(".log") }
                ?.sortedByDescending { it.lastModified() }
                ?.take(KEEP_FILES)
                ?.forEach { writeFileEntry(zip, "logs/${it.name}", it) }

            writeTextEntry(
                zip,
                "README.txt",
                "本压缩包由AW 被控端 App 导出，包含本机崩溃记录、应用连接日志和设备信息。\n" +
                    "不包含连接密钥、设备 Token、剪贴板内容或推送文件。\n" +
                    "服务端操作审计/命令摘要请在网页面板的审计或数据导出功能中单独导出。\n"
            )
        }
        return zipFile
    }

    fun shareFile(context: Context, file: File, chooserTitle: String) {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = if (file.extension.equals("zip", ignoreCase = true)) {
                "application/zip"
            } else {
                "text/plain"
            }
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, chooserTitle).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }

    fun shareFeedbackEmail(context: Context, zipFile: File?) {
        val body = buildString {
            appendLine("请描述遇到的问题、复现步骤和发生时间：")
            appendLine()
            appendLine("---------- 设备信息 ----------")
            append(deviceInfo(context))
            if (zipFile != null) {
                appendLine()
                appendLine("诊断日志已作为 ZIP 附件加入；如附件未带上，请在“关于 - 导出运行日志”后手动添加。")
            }
        }

        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "message/rfc822"
            putExtra(Intent.EXTRA_EMAIL, arrayOf("awmvmw@gmail.com"))
            putExtra(Intent.EXTRA_SUBJECT, "AW 被控端 App 问题反馈 ${versionName()}")
            putExtra(Intent.EXTRA_TEXT, body)
            if (zipFile != null) {
                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    zipFile
                )
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(Intent.createChooser(intent, "发送问题反馈").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (_: Exception) {
            copyDeviceInfo(context)
            android.widget.Toast.makeText(
                context,
                "未找到邮件应用，设备信息已复制，可手动粘贴反馈",
                android.widget.Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun writeCrash(context: Context, thread: Thread, throwable: Throwable) {
        val dir = File(context.filesDir, "crashes").apply { mkdirs() }
        cleanup(dir, "crash-")
        val file = File(dir, "crash-${timestampFormat.format(Date())}.txt")
        val sw = StringWriter()
        PrintWriter(sw).use { pw ->
            pw.println("时间：${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
            pw.println("线程：${thread.name}")
            pw.println(deviceInfo(context))
            pw.println("---------- 异常堆栈 ----------")
            throwable.printStackTrace(pw)
        }
        file.writeText(sw.toString())
        log(context, "Crash", "已写入 ${file.name}: ${throwable.javaClass.simpleName}")
    }

    private fun writeTextEntry(zip: ZipOutputStream, name: String, content: String) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(content.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    private fun writeFileEntry(zip: ZipOutputStream, name: String, file: File) {
        zip.putNextEntry(ZipEntry(name))
        file.inputStream().use { it.copyTo(zip) }
        zip.closeEntry()
    }

    private fun cleanup(dir: File, prefix: String) {
        dir.listFiles { f -> f.isFile && f.name.startsWith(prefix) }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(KEEP_FILES)
            ?.forEach { runCatching { it.delete() } }
    }

    private fun versionName(): String {
        return try {
            val info = AwAgentApp.instance.packageManager
                .getPackageInfo(AwAgentApp.instance.packageName, 0)
            info.versionName ?: "unknown"
        } catch (_: Exception) {
            "unknown"
        }
    }

    private fun versionCode(): Long {
        return try {
            val info = AwAgentApp.instance.packageManager
                .getPackageInfo(AwAgentApp.instance.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
            else @Suppress("DEPRECATION") info.versionCode.toLong()
        } catch (_: Exception) {
            0L
        }
    }
}
