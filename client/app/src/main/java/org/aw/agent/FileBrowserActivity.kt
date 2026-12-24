package org.aw.agent

import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 壳内保存目录浏览页：列出对应分类文件夹下的文件与子目录，
 * 子目录可逐级进入，文件点击交由系统/对应应用打开。不依赖外部文件管理器。
 */
class FileBrowserActivity : AppCompatActivity() {

    private lateinit var titleView: TextView
    private lateinit var listContainer: LinearLayout

    private var rootDir: File? = null
    private var currentDir: File? = null
    private var initialTitle: String = ""
    private var isCategoryMode = false
    private val navStack = ArrayDeque<File>()

    private data class Category(
        val titleRes: Int,
        val iconRes: Int,
        val publicDir: String,
        val subRel: String
    )

    private val categories = listOf(
        Category(R.string.dir_image, R.drawable.ic_palette,
            android.os.Environment.DIRECTORY_PICTURES, "AwAgent/Images"),
        Category(R.string.dir_video, R.drawable.ic_monitor,
            android.os.Environment.DIRECTORY_MOVIES, "AwAgent/Videos"),
        Category(R.string.dir_music, R.drawable.ic_music,
            android.os.Environment.DIRECTORY_MUSIC, "AwAgent/Music"),
        Category(R.string.dir_file, R.drawable.ic_doc,
            android.os.Environment.DIRECTORY_DOWNLOADS, "AwAgent/Files")
    )

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(AppSettings.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        isCategoryMode = MODE_CATEGORIES == intent?.getStringExtra(EXTRA_MODE)
        setContentView(buildContentView())

        if (isCategoryMode) {
            titleView.text = getString(R.string.save_directory)
            renderCategories()
            return
        }

        val path = intent?.getStringExtra(EXTRA_DIR)
        if (path.isNullOrBlank()) {
            finish()
            return
        }
        val dir = File(path)
        if (!dir.exists()) dir.mkdirs()
        rootDir = dir
        currentDir = dir
        initialTitle = intent?.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { dir.name }

        titleView.text = initialTitle
        render(dir)
    }

    private fun buildContentView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(this@FileBrowserActivity, R.color.bg))
        }

        // 顶部栏：返回 + 标题
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ContextCompat.getColor(this@FileBrowserActivity, R.color.surface))
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val back = ImageView(this).apply {
            setImageResource(R.drawable.ic_arrow_back)
            contentDescription = getString(R.string.browser_back)
            setOnClickListener { onBackPressed() }
            val lp = LinearLayout.LayoutParams(dp(24), dp(24))
            layoutParams = lp
        }
        titleView = TextView(this).apply {
            textSize = 18f
            setTextColor(ContextCompat.getColor(this@FileBrowserActivity, R.color.text_primary))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            lp.marginStart = dp(12)
            layoutParams = lp
        }
        bar.addView(back)
        bar.addView(titleView)

        val scroll = ScrollView(this)
        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(20))
        }
        scroll.addView(listContainer)

        root.addView(bar)
        root.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        return root
    }

    private fun render(dir: File) {
        listContainer.removeAllViews()

        val entries = dir.listFiles()
            ?.filter { !it.isHidden }
            ?.sortedWith(
                compareByDescending<File> { it.isDirectory }
                    .thenBy { it.name.lowercase(Locale.ROOT) }
            )
            ?: emptyList()

        if (entries.isEmpty()) {
            listContainer.addView(TextView(this).apply {
                text = getString(R.string.browser_empty)
                textSize = 14f
                setTextColor(ContextCompat.getColor(this@FileBrowserActivity, R.color.text_secondary))
                setPadding(dp(8), dp(28), dp(8), dp(8))
            })
            return
        }

        entries.forEach { file -> listContainer.addView(buildRow(file)) }
    }

    private fun renderCategories() {
        listContainer.removeAllViews()
        categories.forEach { listContainer.addView(buildCategoryCard(it)) }
    }

    private fun categoryDir(c: Category): File =
        File(android.os.Environment.getExternalStoragePublicDirectory(c.publicDir), c.subRel)

    private fun buildCategoryCard(c: Category): View {
        val dir = categoryDir(c)
        if (!dir.exists()) dir.mkdirs()

        val iconBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_setting_icon)
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            val icon = ImageView(this@FileBrowserActivity).apply {
                setImageResource(c.iconRes)
                layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
            }
            addView(icon)
        }

        val nameView = TextView(this).apply {
            text = getString(c.titleRes)
            textSize = 16f
            setTextColor(ContextCompat.getColor(this@FileBrowserActivity, R.color.text_primary))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val count = dir.listFiles()?.filter { !it.isHidden }?.size ?: 0
        val subView = TextView(this).apply {
            text = c.subRel + " · " + getString(R.string.browser_items, count)
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@FileBrowserActivity, R.color.text_secondary))
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            lp.marginStart = dp(14)
            layoutParams = lp
            addView(nameView)
            addView(subView)
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_settings_card)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.bottomMargin = dp(12)
            layoutParams = lp
            addView(iconBox)
            addView(textCol)
            isClickable = true
            setOnClickListener { enterCategory(dir, c.titleRes) }
        }
    }

    private fun enterCategory(dir: File, titleRes: Int) {
        navStack.clear()
        rootDir = dir
        currentDir = dir
        titleView.text = getString(titleRes)
        render(dir)
    }

    private fun buildRow(file: File): View {
        val icon = ImageView(this).apply {
            setImageResource(if (file.isDirectory) R.drawable.ic_layers else R.drawable.ic_doc)
            val lp = LinearLayout.LayoutParams(dp(24), dp(24))
            lp.marginEnd = dp(12)
            layoutParams = lp
        }

        val nameView = TextView(this).apply {
            text = file.name
            textSize = 15f
            setTextColor(ContextCompat.getColor(this@FileBrowserActivity, R.color.text_primary))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        }
        val subView = TextView(this).apply {
            text = subtitle(file)
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@FileBrowserActivity, R.color.text_secondary))
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            layoutParams = lp
            addView(nameView)
            addView(subView)
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_settings_card)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.bottomMargin = dp(10)
            layoutParams = lp
            addView(icon)
            addView(textCol)
            isClickable = true
            setOnClickListener {
                if (file.isDirectory) enterDir(file) else openFile(file)
            }
        }
    }

    private fun enterDir(dir: File) {
        currentDir?.let { navStack.addFirst(it) }
        currentDir = dir
        titleView.text = dir.name
        render(dir)
    }

    private fun openFile(file: File) {
        val ok = OpenFileCompat.tryOpen(this, Uri.fromFile(file), file.name)
        if (!ok) Toast.makeText(this, R.string.browser_open_failed, Toast.LENGTH_SHORT).show()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (navStack.isNotEmpty()) {
            currentDir = navStack.removeFirst()
            val dir = currentDir ?: run { super.onBackPressed(); return }
            titleView.text = dir.name
            render(dir)
            return
        }
        if (isCategoryMode && currentDir != null) {
            showCategories()
            return
        }
        super.onBackPressed()
    }

    private fun showCategories() {
        rootDir = null
        currentDir = null
        titleView.text = getString(R.string.save_directory)
        renderCategories()
    }

    private fun subtitle(file: File): String {
        if (file.isDirectory) return "—"
        val size = formatSize(file.length())
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date(file.lastModified()))
        return "$size · $time"
    }

    private fun formatSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val units = listOf("KB", "MB", "GB")
        var value = bytes / 1024.0
        var index = 0
        while (value >= 1024 && index < units.lastIndex) {
            value /= 1024
            index++
        }
        return String.format(Locale.ROOT, "%.1f %s", value, units[index])
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_DIR = "extra_dir"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_MODE = "extra_mode"
        const val MODE_CATEGORIES = "categories"
    }
}
