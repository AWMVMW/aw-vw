package org.aw.agent

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import android.util.Log
import java.io.ByteArrayOutputStream

/**
 * 投屏抓帧（图片模式）。
 *
 * 用 MediaProjection 把屏幕渲染到一个 ImageReader 上，取最新一帧缩到小尺寸后压成 JPEG，
 * 再交给上层通过现有 WebSocket 推给面板。不做视频编码，Android 5.0 (API 21) 起可用。
 *
 * 目标约 15 帧/秒：抓帧节奏由 minFrameIntervalMs 控制，慢了会自动丢帧而不是排队。
 */
class ScreenCastManager(
    private val context: Context,
    private val mediaProjection: MediaProjection,
    private val onFrame: (base64: String, width: Int, height: Int) -> Unit,
    private val onState: (state: String, message: String) -> Unit
) {
    companion object {
        private const val TAG = "ScreenCast"
        private const val MAX_FPS = 30
        private const val MIN_FPS = 5

        /** 老系统（Android 6 及更早）处理能力有限，用小一点的抓帧尺寸换取帧率 */
        private fun targetWidthFor(sdk: Int): Int = if (sdk <= Build.VERSION_CODES.M) 480 else 720
    }

    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var running = false
    private var lastFrameAt = 0L
    private var capturing = false
    private var frameSeq = 0

    /** 帧率上限与 JPEG 质量都可以在投屏过程中改，面板下发 screen_tune 即可 */
    @Volatile private var targetFps = 15
    @Volatile private var jpegQuality = 55

    /** 请求后绕过一次帧率节流，把最新画面立即发出去；图片模式下等价于关键帧请求 */
    @Volatile private var forceNextFrame = false

    /** 最近一帧的体积和编码耗时，供面板判断码率/性能压力 */
    @Volatile private var lastFrameBytes = 0
    @Volatile private var lastEncodeMs: Long = 0

    fun currentFps(): Int = targetFps
    fun currentQuality(): Int = jpegQuality
    fun currentFrameBytes(): Int = lastFrameBytes
    fun currentEncodeMs(): Long = lastEncodeMs

    fun requestKeyframe() {
        forceNextFrame = true
    }

    fun updateOptions(fps: Int?, quality: Int?) {
        if (fps != null && fps > 0) {
            targetFps = fps.coerceIn(MIN_FPS, MAX_FPS)
        }
        if (quality != null && quality > 0) {
            jpegQuality = quality.coerceIn(30, 90)
        }
        Log.d(TAG, "投屏参数更新 fps=$targetFps quality=$jpegQuality")
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.d(TAG, "MediaProjection 被系统停止")
            stop("录屏授权已结束")
        }
    }

    fun start(screenWidth: Int, screenHeight: Int, densityDpi: Int, fps: Int = 15, quality: Int = 55) {
        if (running) return
        updateOptions(fps, quality)

        val targetMaxWidth = targetWidthFor(Build.VERSION.SDK_INT)
        val targetWidth = if (screenWidth <= 0) targetMaxWidth else minOf(screenWidth, targetMaxWidth)
        val scale = if (screenWidth > 0) targetWidth.toFloat() / screenWidth else 1f
        val targetHeight = ((if (screenHeight > 0) screenHeight else targetWidth * 2) * scale).toInt()
            .coerceAtLeast(1)

        val worker = HandlerThread("screen-cast").also { it.start() }
        thread = worker
        handler = Handler(worker.looper)

        // ImageReader 用缩放后的尺寸，VirtualDisplay 会自动把屏幕内容缩放进这个 buffer
        val reader = ImageReader.newInstance(targetWidth, targetHeight, PixelFormat.RGBA_8888, 2)
        imageReader = reader

        reader.setOnImageAvailableListener({ r -> handleImage(r, targetWidth, targetHeight) }, handler)

        try {
            mediaProjection.registerCallback(projectionCallback, handler)
            virtualDisplay = mediaProjection.createVirtualDisplay(
                "aw-agent-screen",
                targetWidth,
                targetHeight,
                if (densityDpi > 0) densityDpi else 320,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler
            )
        } catch (e: Exception) {
            Log.e(TAG, "创建虚拟屏幕失败", e)
            stop("创建虚拟屏幕失败：${e.message}")
            return
        }

        running = true
        frameSeq = 0
        lastFrameAt = 0L
        onState("running", "")
        Log.d(TAG, "投屏开始 ${targetWidth}x$targetHeight")
    }

    private fun handleImage(reader: ImageReader, width: Int, height: Int) {
        if (!running) return

        val now = System.currentTimeMillis()
        val minInterval = (1000L / targetFps.coerceAtLeast(1))
        val forced = forceNextFrame
        if (!forced && now - lastFrameAt < minInterval) {
            // 帧率上限：多余的帧直接丢弃，只保证拿到的是最新画面
            val dropped = try { reader.acquireLatestImage() } catch (_: Exception) { null }
            dropped?.close()
            return
        }

        val image: Image = try {
            reader.acquireLatestImage() ?: return
        } catch (e: Exception) {
            Log.w(TAG, "取帧失败: ${e.message}")
            return
        }

        if (capturing) {
            image.close()
            return
        }
        capturing = true
        forceNextFrame = false
        lastFrameAt = now

        try {
            val encodeStart = System.nanoTime()
            val jpeg = imageToJpeg(image, width, height)
            lastEncodeMs = (System.nanoTime() - encodeStart) / 1_000_000L
            lastFrameBytes = jpeg?.size ?: 0
            if (jpeg != null) {
                frameSeq++
                onFrame(Base64.encodeToString(jpeg, Base64.NO_WRAP), width, height)
            }
        } catch (e: Exception) {
            Log.w(TAG, "编码帧失败: ${e.message}")
        } finally {
            capturing = false
            image.close()
        }
    }

    private fun imageToJpeg(image: Image, width: Int, height: Int): ByteArray? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadded = rowStride / pixelStride
        val bmpWidth = minOf(width, rowPadded)

        val bitmap = Bitmap.createBitmap(rowPadded, height, Bitmap.Config.ARGB_8888)
        buffer.rewind()
        bitmap.copyPixelsFromBuffer(buffer)

        val cropped = if (rowPadded != width) {
            Bitmap.createBitmap(bitmap, 0, 0, bmpWidth, height).also { bitmap.recycle() }
        } else {
            bitmap
        }

        val out = ByteArrayOutputStream()
        cropped.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)
        cropped.recycle()
        return out.toByteArray()
    }

    fun stop(reason: String = "") {
        if (!running && virtualDisplay == null) return
        running = false

        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { mediaProjection.unregisterCallback(projectionCallback) }
        runCatching { mediaProjection.stop() }
        runCatching { thread?.quitSafely() }
        thread = null
        handler = null

        onState("stopped", reason)
        Log.d(TAG, "投屏结束 $reason")
    }

    fun isRunning(): Boolean = running
}
