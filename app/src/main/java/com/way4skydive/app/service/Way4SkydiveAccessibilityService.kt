package com.way4skydive.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.*
import android.graphics.*
import android.os.Bundle
import android.provider.Settings
import android.util.Base64
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.way4skydive.app.agent.AgentController
import com.way4skydive.app.llm.cleanTypeText
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

data class Scene(val image: String, val nodes: String, val window: Int, val bounds: Rect)

class Way4SkydiveAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() = AccessibilityBridge.connect(this)
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = AgentController.stop()
    override fun onUnbind(intent: Intent?): Boolean {
        disconnect()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        disconnect()
        super.onDestroy()
    }

    private fun disconnect() {
        if (AccessibilityBridge.service === this) {
            AgentController.stop()
            AccessibilityBridge.connect(null)
        }
    }

    private val screen get() = getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
    private val layouts = LayoutGeneration()
    private var keyboardTop: Int? = null

    private fun layoutId(node: AccessibilityNodeInfo) = layouts.observe(node.windowId, keyboardTop)

    private suspend fun root(): AccessibilityNodeInfo = awaitActiveRoot { activeRoot() }

    private fun activeRoot(): AccessibilityNodeInfo? {
        check(AccessibilityBridge.isOverlayRunning.value && Settings.canDrawOverlays(this)) { "悬浮窗不可用" }
        check(!getSystemService(KeyguardManager::class.java)!!.isDeviceLocked) { "请先解锁设备" }
        val node = applicationRoot() ?: return null
        check(node.packageName != packageName) { "请切换到目标应用后重试" }
        check(node.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.isPassword != true) { "密码框已阻止操作" }
        return node
    }

    private fun applicationRoot(): AccessibilityNodeInfo? {
        val active = rootInActiveWindow
        val windowsNow = windows
        val ime = windowsNow.filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        keyboardTop = ime.mapNotNull { window ->
            val r = Rect()
            window.getBoundsInScreen(r)
            if (r.isEmpty) null else r.top
        }.minOrNull()
        if (ime.isEmpty()) return active
        val current = windowsNow.firstOrNull { it.id == active?.windowId }
        if (current != null && current.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
            current.type != AccessibilityWindowInfo.TYPE_APPLICATION) return active
        return windowsNow.asSequence()
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && (it.isActive || it.isFocused) }
            .sortedByDescending { it.isActive }
            .mapNotNull { it.root }
            .firstOrNull { it.isVisibleToUser }
            // Some foreground windows expose an empty root. Preserve their identity for
            // screenshot verification only. Never select an IME as an application root.
            ?: active?.takeIf {
                current?.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                    (current.isActive || current.isFocused)
            }
    }

    // The capture callback must never block the main thread. The next sample retries naturally.
    fun safeWindow(): Int? = runCatching { activeRoot()?.let(::layoutId) }.getOrNull()

    suspend fun inspect(image: String): Scene {
        val node = root()
        val bounds = screen
        return Scene(image, extract(node, bounds), layoutId(node), bounds)
    }

    private var lastVolume = -1000L
    private var lastKey = 0
    override fun onKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
            event.keyCode in listOf(android.view.KeyEvent.KEYCODE_VOLUME_UP, android.view.KeyEvent.KEYCODE_VOLUME_DOWN)) {
            if (!AccessibilityBridge.agentState.value.running) {
                lastVolume = -1000L
                lastKey = 0
                return false
            }
            if (lastKey == event.keyCode && event.eventTime - lastVolume in 1..450) {
                AccessibilityBridge.manualStop?.invoke()
                lastVolume = -1000L
            } else lastVolume = event.eventTime
            lastKey = event.keyCode
        }
        return false
    }

    suspend fun verify(scene: Scene): Boolean {
        check(AccessibilityBridge.service === this) { "无障碍服务已断开" }
        return layoutId(root()) == scene.window && scene.bounds == screen
    }

    suspend fun observe(): Scene = withContext(Dispatchers.Main.immediate) {
        val node = root()
        val layout = layoutId(node)
        val bounds = screen
        val nodes = extract(node, bounds)
        val restore = AccessibilityBridge.hideForCapture?.invoke()
        val bitmap = try {
            withTimeoutOrNull(5000) {
                // Wait for the transparent frame to reach the display compositor.
                if (restore != null) {
                    android.view.Choreographer.getInstance().awaitFrame()
                    android.view.Choreographer.getInstance().awaitFrame()
                }
                screenshot()
            } ?: throw RecoverableActionException("截图超时")
        } finally {
            restore?.invoke()
        }
        val image = try {
            withContext(Dispatchers.Default) {
                val scale = minOf(1f, 1080f / maxOf(bitmap.width, bitmap.height))
                val resized = Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).roundToInt(),
                    (bitmap.height * scale).roundToInt(), true)
                try {
                    val out = ByteArrayOutputStream()
                    check(resized.compress(Bitmap.CompressFormat.JPEG, 65, out))
                    Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                } finally { if (resized !== bitmap) resized.recycle() }
            }
        } finally { bitmap.recycle() }
        Scene(image, nodes, layout, bounds).also {
            if (!verify(it)) throw StaleFrameException()
        }
    }

    private suspend fun android.view.Choreographer.awaitFrame() = suspendCancellableCoroutine<Unit> { cont ->
        postFrameCallback { if (cont.isActive) cont.resume(Unit) }
    }

    private suspend fun screenshot(): Bitmap = suspendCancellableCoroutine { cont ->
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                result.hardwareBuffer.use { buffer ->
                    if (!cont.isActive) return
                    val bitmap = runCatching {
                        Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)?.let {
                            try { it.copy(Bitmap.Config.ARGB_8888, false) } finally { it.recycle() }
                        }
                    }.getOrNull()
                    if (bitmap != null) cont.resume(bitmap)
                    else cont.resumeWithException(RecoverableActionException("截图转换失败"))
                }
            }
            override fun onFailure(errorCode: Int) {
                val error = when (errorCode) {
                    ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT, ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR,
                    ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY -> RecoverableActionException("暂时无法截图 ($errorCode)")
                    else -> IllegalStateException("系统禁止截图 ($errorCode)")
                }
                cont.resumeWithException(error)
            }
        })
    }

    private fun extract(root: AccessibilityNodeInfo, bounds: Rect): String = buildString {
        keyboardTop?.let {
            appendLine("软键盘顶部 y=${it * 1000 / bounds.height()}，请根据当前全屏图重新定位输入栏和发送按钮。")
        }
        var count = 0
        var visited = 0
        val r = Rect()
        fun visit(n: AccessibilityNodeInfo, depth: Int) {
            if (++visited > 1200 || depth > 60 || count >= 80) return
            if (n.isVisibleToUser) {
                check(!n.isPassword) { "检测到密码字段，已停止" }
                n.getBoundsInScreen(r)
                val label = listOfNotNull(n.text, n.contentDescription).distinct()
                    .joinToString(" ").take(100).replace('\n', ' ')
                if (r.intersect(bounds) && (n.isClickable || n.isEditable || label.isNotBlank())) {
                    appendLine("[${count++}] ${if (n.isEditable) "输入" else if (n.isClickable) "点击" else ""}$label (${r.centerX()*1000/bounds.width()},${r.centerY()*1000/bounds.height()})")
                }
            }
            for (i in 0 until n.childCount) {
                if (count >= 80 || visited >= 1200) break
                n.getChild(i)?.let { visit(it, depth + 1) }
            }
        }
        visit(root, 0)
    }

    private fun point(x: Int, y: Int): PointF {
        val b = screen
        return PointF(x * (b.width()-1) / 1000f, y * (b.height()-1) / 1000f)
    }

    suspend fun performTap(normX: Int, normY: Int) {
        val p = point(normX, normY)
        throughPanel(p, p, 80) {
            AccessibilityBridge.requestOverlayCursorTap(p.x, p.y)
            gesture(Path().apply { moveTo(p.x, p.y) }, 80)
        }
    }

    suspend fun performSwipe(x: Int, y: Int, x2: Int, y2: Int, durationMs: Long = 350) {
        val a = point(x, y)
        val b = point(x2, y2)
        throughPanel(a, b, durationMs) {
            AccessibilityBridge.requestOverlayCursorSwipe(a.x, a.y, b.x, b.y)
            gesture(Path().apply { moveTo(a.x, a.y); lineTo(b.x, b.y) }, durationMs)
        }
    }

    private suspend fun throughPanel(a: PointF, b: PointF, duration: Long, dispatch: suspend () -> Unit) {
        // Also restore touchability if the display stops producing frames or a ROM drops a callback.
        withTimeoutOrNull(duration + 2000L) {
            AccessibilityBridge.withGesturePassThrough(a.x, a.y, b.x, b.y,
                awaitFrame = { android.view.Choreographer.getInstance().awaitFrame() },
                dispatch = dispatch)
        } ?: throw RecoverableActionException("手势等待超时")
    }

    private suspend fun gesture(path: Path, duration: Long) {
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, duration)).build()
        val ok = suspendCancellableCoroutine<Boolean> { cont ->
            if (!cont.isActive) return@suspendCancellableCoroutine
            val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription) = cont.resume(true)
                override fun onCancelled(gestureDescription: GestureDescription) = cont.resume(false)
            }, null)
            if (!accepted) cont.resumeWithException(RecoverableActionException("系统未接受手势"))
        }
        requireCompletedGesture(ok)
    }

    suspend fun performLongPress(x: Int, y: Int, duration: Long = 650L) {
        val p = point(x, y)
        throughPanel(p, p, duration) {
            gesture(Path().apply { moveTo(p.x, p.y) }, duration)
        }
    }

    suspend fun performType(text: String, normX: Int?, normY: Int?) {
        require((normX == null) == (normY == null))
        val cleaned = cleanTypeText(text)
        if (cleaned.isBlank()) throw RecoverableActionException("输入内容为空")
        val target = if (normX != null && normY != null) InputPoint(normX, normY) else null
        val initial = root()
        val app = initial.packageName?.toString() ?: throw StaleFrameException()
        val bounds = screen
        fun sameApp(): AccessibilityNodeInfo? {
            val current = activeRoot() ?: return null
            if (current.packageName?.toString() != app || bounds != screen) throw StaleFrameException()
            return current
        }
        val keyboard = if (!usesAiKeyboard()) null else object : AiInput {
            override fun ready(): Boolean {
                val ime = AccessibilityBridge.ime ?: return false
                if (!ime.hasActiveConnection()) return false
                val editor = ime.currentInputEditorInfo ?: return false
                check(!passwordInput(editor.inputType)) { "密码框已阻止操作" }
                return editor.packageName == app
            }
            override fun commitText(text: String): Boolean {
                if (sameApp() == null || !ready()) throw StaleFrameException()
                return AccessibilityBridge.ime?.commitText(text) == true
            }
        }
        enterText(cleaned, target, ::performTap, { point ->
            sameApp()?.let { findInputField(it, point) }
        }, ime = keyboard, copyForVisualPaste = { value ->
            sameApp() ?: throw StaleFrameException()
            keyboard?.ready() // Recheck late password flags before touching the clipboard.
            copyForInput(value)
        })
    }

    private fun copyForInput(text: String) {
        getSystemService(ClipboardManager::class.java)!!.setPrimaryClip(ClipData.newPlainText("Way4Skydive", text))
    }

    private fun findInputField(root: AccessibilityNodeInfo, target: InputPoint?): InputField? {
        val bounds = screen
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { AndroidField(it, bounds) }
        return selectInputField(target, focused) {
            val fields = mutableListOf<InputField>()
            var visited = 0
            fun visit(node: AccessibilityNodeInfo, depth: Int) {
                if (++visited > 1200 || depth > 60) return
                if (node.isVisibleToUser && node.isEditable) fields.add(AndroidField(node, bounds))
                for (i in 0 until node.childCount) {
                    if (visited >= 1200) break
                    node.getChild(i)?.let { visit(it, depth + 1) }
                }
            }
            visit(root, 0)
            fields
        }
    }

    private inner class AndroidField(
        private val node: AccessibilityNodeInfo,
        private val screenBounds: Rect
    ) : InputField {
        override val focused get() = node.isFocused
        override val editable get() = node.isEditable
        override val visible get() = node.isVisibleToUser
        override val password get() = node.isPassword
        override val center: InputPoint by lazy {
            val r = Rect()
            node.getBoundsInScreen(r)
            InputPoint(
                ((r.centerX() - screenBounds.left) * 1000 / screenBounds.width()).coerceIn(0, 1000),
                ((r.centerY() - screenBounds.top) * 1000 / screenBounds.height()).coerceIn(0, 1000)
            )
        }

        override fun focus() = node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        override fun click() = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        override fun setText(text: String): Boolean {
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }

        override fun paste(text: String): Boolean {
            // Re-check safety before placing user text on the system clipboard.
            if (activeRoot() == null || !node.refresh()) return false
            check(!node.isPassword) { "密码框已阻止操作" }
            if (!node.isEditable) return false
            copyForInput(text)
            return node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }
    }

    fun performBack() {
        if (!performGlobalAction(GLOBAL_ACTION_BACK)) throw RecoverableActionException("返回失败")
    }
    fun performHome() {
        if (!performGlobalAction(GLOBAL_ACTION_HOME)) throw RecoverableActionException("返回桌面失败")
    }
}
