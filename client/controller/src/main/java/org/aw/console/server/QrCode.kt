package org.aw.console.server

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.io.ByteArrayOutputStream

/**
 * 生成二维码 PNG 字节（复用已内嵌的 zxing core，无额外原生依赖）。
 * 颜色对齐后端 qrcode 渲染：深色码点 #0f172a，白底。
 */
object QrCode {

    private const val SIZE = 320

    fun png(payload: String): ByteArray? {
        return try {
            val matrix = QRCodeWriter().encode(
                payload, BarcodeFormat.QR_CODE, SIZE, SIZE
            )
            val bmp = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.RGB_565)
            val dark = Color.parseColor("#0f172a")
            val light = Color.WHITE
            for (y in 0 until SIZE) {
                for (x in 0 until SIZE) {
                    bmp.setPixel(x, y, if (matrix[x, y]) dark else light)
                }
            }
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            bmp.recycle()
            out.toByteArray()
        } catch (_: Exception) {
            null
        }
    }
}
