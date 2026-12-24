package com.way4skydive.app.service

import kotlinx.coroutines.flow.*

// Keep 1 - (1 - cursor) * (1 - panel) within the system's touch opacity budget.
internal fun gestureWindowAlpha(limit: Float, cursor: Float): Float =
    ((limit - cursor) / (1f - cursor)).coerceIn(0f, 0.2f)

data class AgentUiState(val status: String = "轻触输入指令", val running: Boolean = false,
                        val confirmation: String? = null)

object AccessibilityBridge {
    var ime: Way4SkydiveInputMethodService? = null
        internal set
    internal val inputActive = MutableStateFlow(false)
    val isInputActive = inputActive.asStateFlow()
    var service: Way4SkydiveAccessibilityService? = null
        private set
    private val connected = MutableStateFlow(false)
    val isServiceConnected = connected.asStateFlow()
    internal val overlay = MutableStateFlow(false)
    val isOverlayRunning = overlay.asStateFlow()
    internal val state = MutableStateFlow(AgentUiState())
    val agentState = state.asStateFlow()
    private val entries = MutableStateFlow(emptyList<String>())
    val logs = entries.asStateFlow()
    private var captureRef = java.lang.ref.WeakReference<ScreenStreamCapturer>(null)
    var capture: ScreenStreamCapturer?
        get() = captureRef.get()
        set(value) { captureRef = java.lang.ref.WeakReference(value) }
    val telemetry = MutableStateFlow(com.way4skydive.app.stream.Telemetry())
    var feedback: ((String) -> Unit)? = null
    var manualStop: (() -> Unit)? = null
    var hideForCapture: (() -> (() -> Unit))? = null
    var passThroughForGesture: (() -> (() -> Unit))? = null
    var cursor: CursorOverlayView? = null
    var blocked: ((Float, Float) -> Boolean)? = null

    internal suspend fun withGesturePassThrough(
        x: Float, y: Float, x2: Float = x, y2: Float = y,
        awaitFrame: suspend () -> Unit,
        dispatch: suspend () -> Unit
    ) {
        val hit = blocked
        if (hit == null || !(hit(x, y) || ((x != x2 || y != y2) && hit(x2, y2)))) {
            return dispatch()
        }
        val restore = checkNotNull(passThroughForGesture) { "悬浮窗服务已断开" }.invoke()
        try {
            repeat(2) { awaitFrame() }
            dispatch()
        } finally {
            restore()
        }
    }

    fun connect(value: Way4SkydiveAccessibilityService?) {
        service = value
        connected.value = value != null
    }

    fun log(line: String) {
        val end = line.offsetByCodePoints(0, minOf(240, line.codePointCount(0, line.length)))
        entries.update { (listOf(line.substring(0, end)) + it).take(60) }
    }
    fun requestOverlayCursorTap(x: Float, y: Float) = cursor?.showTap(x, y)
    fun requestOverlayCursorSwipe(x1: Float, y1: Float, x2: Float, y2: Float) =
        cursor?.showSwipe(x1, y1, x2, y2)
}
