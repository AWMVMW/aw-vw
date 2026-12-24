package org.aw.agent

import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.TextView
import com.journeyapps.barcodescanner.CaptureActivity

/**
 * 扫码取景页。
 *
 * ZXing 自带的取景界面只有手势返回，没有可见的退出入口；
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
            setBackgroundResource(R.drawable.bg_scan_close)
            contentDescription = "关闭扫码"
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

        // addContentView 会叠加到 Activity 的内容根布局，不影响库自带的取景与水印层。
        addContentView(closeButton, params)
    }
}
