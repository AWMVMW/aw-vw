package org.aw.console

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.TextView
import com.journeyapps.barcodescanner.CaptureActivity

/**
 * 扫码取景页。
 *
 * ZXing 自带取景界面只有手势返回，没有可见退出入口；
 * 这里在右上角叠一个圆形 ✕ 按钮，点一下直接结束扫码返回 App。
 */
class ScanCaptureActivity : CaptureActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppSettings.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val density = resources.displayMetrics.density
        val dp40 = (40 * density).toInt()

        val closeButton = TextView(this).apply {
            text = "✕"
            textSize = 19f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x80000000.toInt())
            }
            contentDescription = getString(R.string.scan_close_description)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                setResult(RESULT_CANCELED)
                finish()
            }
        }

        val params = FrameLayout.LayoutParams(dp40, dp40).apply {
            gravity = Gravity.TOP or Gravity.END
            topMargin = (22 * density).toInt()
            rightMargin = (16 * density).toInt()
        }

        // addContentView 叠加到库自带内容根布局，不影响取景与水印层。
        addContentView(closeButton, params)
    }
}
