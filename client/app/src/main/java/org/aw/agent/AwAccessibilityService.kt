package org.aw.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AwAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 上次自动确认录屏弹窗的时间戳，避免事件风暴里重复点 */
    private var lastAutoConfirmMs = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        val gestureCap = serviceInfo?.let {
            (it.capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES) != 0
        }
        Log.i(
            TAG,
            "accessibility connected: gestureCap=$gestureCap " +
                "retrieveWindow=${serviceInfo?.canRetrieveWindowContent}"
        )
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 全局动作、手势注入和文本设置都由面板命令主动触发；
        // 这里只在系统弹出 MediaProjection 录屏授权框时，自动点掉确认按钮（无 root 免手动）。
        autoConfirmProjectionIfPresent()
    }

    /**
     * 识别系统 MediaProjection 授权弹窗并自动点击「开始/允许」。
     * 仅在 systemui 窗口、且文案确属录屏授权时才动作，避免误点其他系统对话框。
     */
    private fun autoConfirmProjectionIfPresent() {
        mainHandler.post {
            try {
                val root = rootInActiveWindow ?: return@post
                val pkg = root.packageName?.toString() ?: ""
                if (pkg != "com.android.systemui") return@post
                if (!looksLikeProjectionDialog(root)) return@post
                val now = System.currentTimeMillis()
                if (now - lastAutoConfirmMs < 3_000L) return@post
                val button = findConfirmButton(root) ?: return@post
                lastAutoConfirmMs = now
                val clicked = button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                Log.i(TAG, "auto-confirmed projection dialog, clicked=$clicked")
            } catch (e: Exception) {
                Log.w(TAG, "auto confirm failed: ${e.message}")
            }
        }
    }

    private fun looksLikeProjectionDialog(root: AccessibilityNodeInfo): Boolean {
        val texts = collectTexts(root)
        return texts.any { t ->
            t.contains("截取您的屏幕") || t.contains("截取屏幕") ||
                t.contains("录制") || t.contains("录屏") ||
                t.contains("screen") || t.contains("record") ||
                t.contains("screen recording")
        }
    }

    private fun findConfirmButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        // 标准 AlertDialog 确认按钮文案为「立即开始/允许」；排除取消/关闭类按钮。
        return findNode(root) { node ->
            if (!node.isClickable) return@findNode false
            val t = node.text?.toString() ?: return@findNode false
            CONFIRM_WORDS.any { t.contains(it) } && !CANCEL_WORDS.any { t.contains(it) }
        }
    }

    private fun collectTexts(root: AccessibilityNodeInfo): List<String> {
        val out = ArrayList<String>()
        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null) return
            node.text?.let { if (it.isNotBlank()) out.add(it.toString()) }
            for (i in 0 until node.childCount) walk(node.getChild(i))
        }
        walk(root)
        return out
    }

    private fun findNode(
        root: AccessibilityNodeInfo,
        pred: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        fun walk(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) return null
            if (pred(node)) return node
            for (i in 0 until node.childCount) {
                val hit = walk(node.getChild(i))
                if (hit != null) return hit
            }
            return null
        }
        return walk(root)
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        private var instance: AwAccessibilityService? = null

        /** 确认按钮文案（中/繁中/英兜底） */
        private val CONFIRM_WORDS = listOf(
            "立即开始", "开始录制", "开始", "允许录制", "允许", "继续",
            "立即開始", "開始", "允許",
            "Start now", "Allow recording", "Allow", "Start"
        )
        /** 排除：取消/关闭类按钮，避免误点 */
        private val CANCEL_WORDS = listOf("取消", "关闭", "Cancel", "Close", "Dismiss")

        fun isReady(): Boolean = instance != null

        /** dispatchGesture 从 Android 7.0 (API 24) 起才开放 */
        fun isGestureSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N

        fun globalAction(action: Int): Boolean {
            val service = instance ?: return false
            return try {
                service.performGlobalAction(action)
            } catch (_: Exception) {
                false
            }
        }

        // ==================== 手势注入 ====================

        /**
         * 在当前屏幕绝对坐标上执行一次手势。调用方应在工作线程调用（内部会切主线程并等待回调）。
         * @param durationMs 按下到抬起的时长；普通点击约 40~90ms，长按约 500~800ms。
         */
        private const val TAG = "AwGesture"

        fun gesture(
            path: Path,
            durationMs: Long,
            startTimeMs: Long = 0L
        ): Boolean {
            if (!isGestureSupported()) {
                Log.w(TAG, "gesture unsupported on API ${Build.VERSION.SDK_INT}")
                return false
            }
            val service = instance ?: run {
                Log.w(TAG, "gesture skipped: accessibility instance null")
                return false
            }
            val duration = durationMs.coerceIn(1L, 60_000L)

            // 注意：命令分发在主线程，不能在这里等 onCompleted 回调，否则会堵住主线程，
            // 回调永远排不上来（表现为超时后才 onCompleted）。dispatchGesture 是 one-way，
            // 返回 true 只代表系统已受理；真正完成/取消通过回调记录日志即可。
            return try {
                val stroke = GestureDescription.StrokeDescription(path, startTimeMs, duration)
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                service.dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            Log.i(TAG, "gesture completed duration=$duration")
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            Log.w(TAG, "gesture cancelled by system duration=$duration")
                        }
                    },
                    service.mainHandler
                )
            } catch (e: Exception) {
                Log.e(TAG, "dispatchGesture threw", e)
                false
            }
        }

        fun tap(x: Float, y: Float, longPress: Boolean = false): Boolean {
            val path = Path().apply { moveTo(x, y) }
            return gesture(path, if (longPress) 650L else 55L)
        }

        fun swipe(
            x1: Float, y1: Float,
            x2: Float, y2: Float,
            durationMs: Long = 280L
        ): Boolean {
            val path = Path().apply {
                moveTo(x1, y1)
                lineTo(x2, y2)
            }
            return gesture(path, durationMs)
        }

        // ==================== 文本输入 ====================

        /**
         * 向当前聚焦的可编辑控件写入文本。
         * 优先 ACTION_SET_TEXT；失败时把文本放进剪贴板再尝试 ACTION_PASTE。
         * @return "set_text" / "pasted" 表示成功；"no_service" / "no_focus" / "failed" 表示失败原因。
         */
        fun inputText(text: String): String {
            val service = instance ?: return "no_service"
            val result = arrayOf("failed")
            val latch = CountDownLatch(1)

            val runnable = Runnable {
                try {
                    val root = service.rootInActiveWindow
                    var node: AccessibilityNodeInfo? =
                        root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    if (node == null || !node.isEditable) {
                        node = findEditableNode(root)
                    }

                    if (node == null) {
                        result[0] = "no_focus"
                    } else {
                        val args = Bundle().apply {
                            putCharSequence(
                                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                                text
                            )
                        }
                        val setOk = try {
                            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                        } catch (_: Exception) {
                            false
                        }

                        if (setOk) {
                            result[0] = "set_text"
                        } else {
                            // 降级链：写剪贴板 → 模拟粘贴
                            setClipboard(text)
                            val pasteOk = try {
                                node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                            } catch (_: Exception) {
                                false
                            }
                            result[0] = if (pasteOk) "pasted" else "failed"
                        }
                    }
                } catch (_: Exception) {
                    result[0] = "failed"
                } finally {
                    latch.countDown()
                }
            }

            if (Looper.myLooper() == Looper.getMainLooper()) runnable.run()
            else service.mainHandler.post(runnable)

            latch.await(3000L, TimeUnit.MILLISECONDS)
            return result[0]
        }

        private fun findEditableNode(node: AccessibilityNodeInfo?, depth: Int = 0): AccessibilityNodeInfo? {
            if (node == null || depth > 12) return null
            if (node.isEditable) return node
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                val found = findEditableNode(child, depth + 1)
                if (found != null) return found
            }
            return null
        }

        // ==================== 剪贴板 ====================

        fun setClipboard(text: String): Boolean {
            val service = instance ?: return false
            return try {
                val cm = service.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    ?: return false
                cm.setPrimaryClip(ClipData.newPlainText("aw-agent", text))
                true
            } catch (_: Exception) {
                false
            }
        }

        /**
         * 读取剪贴板。Android 10+ 只允许前台应用/默认输入法等读取，
         * 后台常驻服务可能拿到 null 或旧内容，调用方需把“可能被系统限制”提示给面板。
         */
        fun getClipboard(): String? {
            val service = instance ?: return null
            return try {
                val cm = service.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    ?: return null
                val clip = cm.primaryClip ?: return null
                if (clip.itemCount == 0) return ""
                clip.getItemAt(0)?.coerceToText(service)?.toString()
            } catch (_: Exception) {
                null
            }
        }
    }
}
