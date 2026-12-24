package org.aw.console

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import org.aw.console.R
import android.os.Build
import androidx.core.content.FileProvider
import android.widget.Toast
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 本机诊断信息（与被控端同一套规范）：
 * - 未捕获异常只写自己的崩溃文件，然后交给系统默认处理器正常退出；
 * - 轻量运行日志按天追加，不依赖普通应用无权读取的系统 logcat；
 * - 导出 ZIP 时只包含崩溃、应用日志和脱敏设备信息，不包含登录 Cookie、面板密码或连接密钥。
 */
object Diagnostics {

    private const val MAX_LOG_BYTES = 512L * 1024L
    private const val KEEP_CRASH_FILES = 5
    private const val KEEP_FILES = 8
    private val timestampFormat = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
    private val dayFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val crashStamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)

    @Volatile
    private var handlerInstalled = false

    /** 安装未捕获异常处理器：崩溃先落盘到私有目录，再交还系统默认处理器退出。 */
    fun init(context: Context) {
        val appContext = context.applicationContext
        if (!handlerInstalled) {
            handlerInstalled = true
            log(appContext, "App", "进程启动，版本 ${versionName(appContext)} (${versionCode(appContext)})/${BuildConfig.BUILD_CHANNEL}")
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
    }

    /** 轻量运行日志，按天追加、超限滚动；日志失败不能影响主流程。 */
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

    fun hasCrash(context: Context): Boolean = latestCrashText(context) != null

    fun clearCrashes(context: Context) {
        crashFiles(context).forEach { runCatching { it.delete() } }
    }

    fun deviceInfo(context: Context, serverUrl: String): String {
        val versionCode = try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
            else @Suppress("DEPRECATION") info.versionCode.toLong()
        } catch (_: Exception) {
            0L
        }
        val buildTime = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(BuildConfig.BUILD_TIME))
        val generated = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        return buildString {
            appendLine(context.getString(R.string.diag_app, context.getString(R.string.app_name), versionCode))
            appendLine(context.getString(R.string.diag_channel, BuildConfig.BUILD_CHANNEL))
            appendLine(context.getString(R.string.diag_build_time, buildTime))
            appendLine(context.getString(R.string.diag_git, BuildConfig.GIT_COMMIT))
            appendLine(context.getString(R.string.diag_package, context.packageName))
            appendLine(context.getString(R.string.diag_vendor, "${Build.MANUFACTURER} ${Build.BRAND}"))
            appendLine(context.getString(R.string.diag_model, Build.MODEL, Build.DEVICE))
            appendLine(context.getString(R.string.diag_system, Build.VERSION.RELEASE, Build.VERSION.SDK_INT))
            appendLine(context.getString(R.string.diag_server, serverUrl.ifBlank { context.getString(R.string.server_local) }))
            appendLine(context.getString(R.string.diag_generated, generated))
        }
    }

    fun copyDeviceInfo(context: Context, serverUrl: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.app_name), deviceInfo(context, serverUrl)))
    }

    /** 打包崩溃记录、运行日志和设备信息到 ZIP；不包含 Cookie、密码或连接密钥。 */
    fun exportZip(context: Context, serverUrl: String): File {
        val appContext = context.applicationContext
        val outDir = File(appContext.cacheDir, "diagnostics").apply { mkdirs() }
        outDir.listFiles { f -> f.name.endsWith(".zip") }?.forEach { it.delete() }
        val zipFile = File(outDir, "aw-console-logs-${timestampFormat.format(Date())}.zip")

        ZipOutputStream(zipFile.outputStream()).use { zip ->
            writeTextEntry(zip, "device-info.txt", deviceInfo(appContext, serverUrl))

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

            writeTextEntry(zip, "README.txt", context.getString(R.string.diag_readme))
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

    /** 调起邮件应用反馈；可附带诊断 ZIP；没有邮件应用时复制设备信息到剪贴板兜底。 */
    fun shareFeedbackEmail(context: Context, serverUrl: String, zipFile: File? = null) {
        val crash = latestCrashText(context)?.take(4000)
        val body = buildString {
            appendLine(context.getString(R.string.diag_body_intro))
            appendLine()
            appendLine(context.getString(R.string.diag_device_section))
            append(deviceInfo(context, serverUrl))
            if (zipFile != null) {
                appendLine()
                appendLine(context.getString(R.string.diag_zip_attached))
            } else if (!crash.isNullOrBlank()) {
                appendLine()
                appendLine(context.getString(R.string.diag_crash_section))
                append(crash)
            }
        }

        val versionName = versionName(context)

        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "message/rfc822"
            putExtra(Intent.EXTRA_EMAIL, arrayOf("awmvmw@gmail.com"))
            putExtra(Intent.EXTRA_SUBJECT, context.getString(R.string.feedback_subject, versionName))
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
            context.startActivity(Intent.createChooser(intent, context.getString(R.string.feedback_chooser_title)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (_: Exception) {
            copyDeviceInfo(context, serverUrl)
            Toast.makeText(
                context,
                context.getString(R.string.feedback_no_email_app),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun writeCrash(context: Context, thread: Thread, throwable: Throwable) {
        val dir = File(context.filesDir, "crashes").apply { mkdirs() }
        dir.listFiles { f -> f.isFile && f.name.startsWith("crash-") }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(KEEP_CRASH_FILES)
            ?.forEach { runCatching { it.delete() } }
        val file = File(dir, "crash-${crashStamp.format(Date())}.txt")
        val sw = StringWriter()
        PrintWriter(sw).use { pw ->
            pw.println(context.getString(R.string.diag_time, SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())))
            pw.println(context.getString(R.string.diag_thread, thread.name))
            pw.println(deviceInfo(context, ""))
            pw.println(context.getString(R.string.diag_stack))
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

    private fun versionName(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
    } catch (_: Exception) {
        "unknown"
    }

    private fun versionCode(context: Context): Long = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
        else @Suppress("DEPRECATION") info.versionCode.toLong()
    } catch (_: Exception) {
        0L
    }
}
