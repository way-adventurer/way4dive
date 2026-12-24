package com.way4skydive.app.service

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Bundle
import android.provider.Settings
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.content.ContextCompat
import com.way4skydive.app.Way4SkydiveApp
import com.way4skydive.app.data.ModelConfig
import com.way4skydive.app.voice.*
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.StateFlow
import android.text.TextUtils
import android.view.*
import android.view.WindowManager.LayoutParams
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.core.view.isVisible
import com.way4skydive.app.MainActivity
import com.way4skydive.app.R
import com.way4skydive.app.agent.AgentController
import kotlinx.coroutines.*
import kotlin.math.roundToInt

internal fun manualStopHandler(state: StateFlow<AgentUiState>, stopTask: () -> Unit): () -> Unit = {
    if (state.value.running) stopTask()
}

class FloatingOverlayService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val wm by lazy { getSystemService(WindowManager::class.java)!! }
    private val cyan = Color.rgb(34, 211, 238)
    private val red = Color.rgb(255, 107, 120)
    private val bridge = AccessibilityBridge
    private lateinit var panel: LinearLayout
    private lateinit var editor: EditText
    private lateinit var label: TextView
    private lateinit var mic: ImageButton
    private lateinit var wave: VoiceWaveView
    private lateinit var stop: TextView
    private lateinit var submit: TextView
    private lateinit var light: View
    private lateinit var reason: TextView
    private lateinit var confirmBar: LinearLayout
    private lateinit var pulse: ObjectAnimator
    private lateinit var params: LayoutParams
    private val speaker = VoiceFeedbackSpeaker(this)
    private lateinit var notification: Notification
    private lateinit var telemetry: TextView
    private var expanded = false
    private var config: ModelConfig? = null
    private var ownedCapture: ScreenStreamCapturer? = null
    private var microphoneReady = false
    private var partial = ""
    private var localStatus: String? = null
    private var clearLocalStatus: Job? = null
    private var wasRunning = false
    private var replacing = false
    private var receiverRegistered = false
    private val voice = ContinuousVoiceManager({ this }, scope, { _, transcript ->
        partial = transcript
        if (::confirmBar.isInitialized) render(bridge.agentState.value)
    }, ::voiceCommand, { bridge.agentState.value.running }, speaker::stop, AgentController::pauseForVoice, ::notice)

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val off = intent.action == Intent.ACTION_SCREEN_OFF
            voice.screenChanged(off)
            if (off) {
                speaker.stop()
                AgentController.stop()
            }
        }
    }
    private var editing = false
    private fun dp(n: Int) = (resources.displayMetrics.density * n).toInt()
    private fun layout(width: Int, height: Int, flags: Int) =
        LayoutParams(width, height, LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags or LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT)
    private fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER }
    private fun button(title: String, tint: Int = cyan, click: () -> Unit) = TextView(this).apply {
        text = title
        setTextColor(tint)
        textSize = 15f
        gravity = Gravity.CENTER
        minHeight = dp(48)
        minWidth = dp(44)
        setPadding(dp(6), 0, dp(6), 0)
        setOnClickListener { click() }
    }

    override fun onBind(intent: Intent?) = null
    override fun onCreate() {
        super.onCreate()
        val channel = "capsule"
        getSystemService(NotificationManager::class.java)!!.createNotificationChannel(
            NotificationChannel(channel, "悬浮胶囊", NotificationManager.IMPORTANCE_LOW))
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val close = PendingIntent.getService(this, 1,
            Intent(this, javaClass).setAction("close"), flags)
        notification = Notification.Builder(this, channel)
            .setContentTitle("Way4Skydive").setContentText("悬浮胶囊已开启")
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags))
            .setSmallIcon(R.drawable.ic_launcher).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "停止并关闭", close).build()).build()
        val base = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        // Establish microphone eligibility while the launching Activity is still visible.
        // Actual capture is opt-in and begins only when the microphone button is pressed.
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            try {
                startForeground(4, notification, base or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                microphoneReady = true
            } catch (_: SecurityException) { /* Text-only mode remains available. */ }
        }
        if (!microphoneReady) startForeground(4, notification, base)
        if (!Settings.canDrawOverlays(this)) return stopSelf()
        try {
            val cursor = CursorOverlayView(this)
            val full = layout(-1, -1, LayoutParams.FLAG_NOT_TOUCHABLE or LayoutParams.FLAG_LAYOUT_IN_SCREEN)
            // Keep the pass-through window below the system obscuring opacity threshold.
            val opacityLimit = if (Build.VERSION.SDK_INT >= 31)
                getSystemService(android.hardware.input.InputManager::class.java)!!.maximumObscuringOpacityForTouch else 1f
            full.alpha = minOf(0.75f, opacityLimit)
            full.layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            full.setFitInsetsTypes(0)
            wm.addView(cursor, full)
            bridge.cursor = cursor
            createPanel()
            // The input dispatcher combines both window alphas, independently of View.alpha.
            val passAlpha = gestureWindowAlpha(opacityLimit, full.alpha)
            bridge.passThroughForGesture = { beginPassThrough(passAlpha) }
            bridge.overlay.value = true
            ContextCompat.registerReceiver(this, screenReceiver, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }, ContextCompat.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
            bridge.feedback = { if (config?.duplex?.speak == true) speaker.say(it) }
            bridge.manualStop = manualStopHandler(bridge.agentState, ::stopTask)
            scope.launch {
                bridge.telemetry.collect { t ->
                    val phase = when (t.motion) {
                        com.way4skydive.app.stream.Motion.SCENE_CHANGED -> "CHANGED"
                        com.way4skydive.app.stream.Motion.ANIMATING -> "MOVING"
                        com.way4skydive.app.stream.Motion.STATIC -> "STATIC"
                        null -> "SNAP"
                    }
                    val out = t.tokens?.let { (if (t.estimated) "~" else "") + it } ?: "–"
                    val duplex = if (t.streaming && bridge.capture != null && t.motion != null) "ON" else "OFF"
                    telemetry.text = getString(R.string.telemetry, t.fps, phase, duplex, t.ttfa?.toString() ?: "–", out)
                }
            }
            scope.launch {
                Way4SkydiveApp.instance.settingsRepository.configFlow.flowOn(Dispatchers.IO).collect {
                    if (config != null && config != it) {
                        stopTask()
                        if (!it.duplex.video) endProjection()
                    }
                    if (voice.enabled && config != it) {
                        voice.disable()
                        notice("配置已变更，请重新开启语音")
                    }
                    config = it
                }
            }
            scope.launch {
                bridge.agentState.collect {
                    val ended = wasRunning && !it.running
                    wasRunning = it.running
                    if (ended && !replacing) voice.taskEnded()
                    render(it)
                }
            }
            bridge.hideForCapture = {
                panel.alpha = 0f
                cursor.alpha = 0f
                val restore: () -> Unit = {
                    panel.alpha = 1f
                    cursor.alpha = 1f
                }
                restore
            }
        } catch (_: RuntimeException) {
            bridge.log("无法显示胶囊，请检查悬浮权限")
            stopSelf()
        }
    }

    private fun beginPassThrough(windowAlpha: Float): () -> Unit {
        val previousAlpha = params.alpha
        val restore: () -> Unit = {
            params.flags = params.flags and LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            params.alpha = previousAlpha
            panel.alpha = 1f
            if (panel.isAttachedToWindow) {
                try {
                    wm.updateViewLayout(panel, params)
                } catch (_: RuntimeException) {
                    bridge.log("胶囊交互恢复失败，已关闭悬浮窗")
                    stopSelf()
                }
            }
        }
        try {
            params.flags = params.flags or LayoutParams.FLAG_NOT_TOUCHABLE
            params.alpha = windowAlpha
            panel.alpha = 0.2f
            wm.updateViewLayout(panel, params)
        } catch (e: RuntimeException) {
            restore()
            throw e
        }
        return restore
    }

    private fun createPanel() {
        params = layout(-2, -2, LayoutParams.FLAG_NOT_TOUCH_MODAL).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(12)
            softInputMode = LayoutParams.SOFT_INPUT_ADJUST_PAN
        }
        panel = row().apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(3), dp(10), dp(3))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E60B1220"))
                cornerRadius = dp(28).toFloat()
                setStroke(dp(1), cyan)
            }
        }
        light = View(this)
        pulse = ObjectAnimator.ofFloat(light, View.ALPHA, 1f, .3f, 1f).apply {
            duration = 1100
            repeatCount = ValueAnimator.INFINITE
        }
        val handle = FrameLayout(this).apply {
            addView(light, FrameLayout.LayoutParams(dp(10), dp(10), Gravity.CENTER))
            wave = VoiceWaveView(this@FloatingOverlayService)
            addView(wave, FrameLayout.LayoutParams(dp(24), dp(22), Gravity.CENTER))
            setOnClickListener {
                expanded = !expanded
                telemetry.isVisible = expanded
            }
            contentDescription = "展开或收起实时指标"
            drag(this)
        }
        label = button("", Color.WHITE) { if (!bridge.agentState.value.running) edit(true) }.apply {
            maxWidth = dp(174)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            drag(this)
        }
        editor = EditText(this).apply {
            hint = "输入指令"
            setHintTextColor(Color.LTGRAY)
            setTextColor(Color.WHITE)
            isSingleLine = true
            textSize = 15f
            background = null
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, _, _ -> send(); true }
        }
        mic = ImageButton(this).apply {
            background = null
            setImageResource(R.drawable.ic_mic)
            setOnClickListener { toggleVoice() }
        }
        submit = button("执行") { send() }
        stop = button("停止", red) {
            if (editing) edit(false) else stopTask()
        }
        panel.addView(row().apply {
            addView(handle, dp(30), dp(48))
            addView(label, LinearLayout.LayoutParams(-2, dp(48), 1f))
            addView(editor, LinearLayout.LayoutParams(dp(120), dp(48), 1f))
            addView(mic, dp(46), dp(48))
            addView(submit)
            addView(stop)
        })
        telemetry = button("") {
            expanded = false
            telemetry.isVisible = false
        }.apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            isVisible = false
        }
        panel.addView(telemetry)
        reason = TextView(this).apply {
            setTextColor(Color.WHITE)
            maxWidth = dp(290)
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        panel.addView(ScrollView(this).apply { addView(reason) }, -2, dp(104))
        confirmBar = row().apply {
            addView(button("取消", red) { stopTask() })
            addView(button("允许执行") { AgentController.confirm(true) })
        }
        panel.addView(confirmBar)
        render(bridge.agentState.value)
        wm.addView(panel, params)
        bridge.blocked = { x, y ->
            val pos = IntArray(2)
            panel.getLocationOnScreen(pos)
            x >= pos[0] && x < pos[0]+panel.width && y >= pos[1] && y < pos[1]+panel.height
        }
    }

    private fun drag(view: View) {
        var x = 0f
        var y = 0f
        var moved = false
        view.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    x = e.rawX - params.x
                    y = e.rawY - params.y
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX-x).toInt()
                    val dy = (e.rawY-y).toInt()
                    if (moved || kotlin.math.abs(dx-params.x)+kotlin.math.abs(dy-params.y) > dp(5)) {
                        moved = true
                        val bounds = wm.currentWindowMetrics.bounds
                        val limit = ((bounds.width()-panel.width)/2).coerceAtLeast(0)
                        params.x = dx.coerceIn(-limit, limit)
                        params.y = dy.coerceIn(0, (bounds.height()-panel.height-dp(60)).coerceAtLeast(0))
                        wm.updateViewLayout(panel, params)
                    }
                }
                MotionEvent.ACTION_UP -> if (!moved) v.performClick()
            }
            true
        }
    }

    private fun render(state: AgentUiState) {
        // Keep the same indicator during a silent round's cooldown.
        val listening = voice.phase == VoicePhase.LISTENING || voice.phase == VoicePhase.SPEAKING ||
            (voice.phase == VoicePhase.WAITING && partial.isNotBlank())
        wave.isVisible = listening && state.confirmation == null
        light.isVisible = !wave.isVisible
        val status = when (voice.phase) {
            VoicePhase.OFF -> "语音已关闭"
            VoicePhase.PAUSED -> partial.ifBlank { "语音已暂停" }
            VoicePhase.WAITING -> partial.ifBlank { "准备监听" }
            VoicePhase.LISTENING -> "待命监听中"
            VoicePhase.SPEAKING -> partial.ifBlank { "正在听…" }
            VoicePhase.RECOGNIZING -> "识别中…"
        }
        label.text = when {
            state.running && AgentController.voiceHolding -> "正在听新指令：$partial"
            state.confirmation != null -> "等待确认"
            localStatus != null -> localStatus
            state.running && voice.phase == VoicePhase.RECOGNIZING -> "执行中 · 识别中"
            state.running -> "执行中 · ${state.status}"
            voice.enabled -> status
            state == AgentUiState() -> "输入指令 · $status"
            else -> state.status
        }
        mic.setColorFilter(if (voice.enabled) cyan else Color.LTGRAY)
        mic.contentDescription = if (voice.enabled) "关闭持续语音" else "开启持续语音"
        mic.isSelected = voice.enabled
        label.isVisible = !editing
        editor.isVisible = editing
        submit.isVisible = editing
        stop.isVisible = state.running || editing
        stop.text = if (editing) "收起" else "停止"
        confirmBar.isVisible = state.confirmation != null
        (reason.parent as View).isVisible = confirmBar.isVisible
        reason.text = state.confirmation
        light.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (confirmBar.isVisible) Color.rgb(255, 175, 45) else cyan)
        }
        if (state.running && !pulse.isStarted) pulse.start()
        if (!state.running) { pulse.cancel(); light.alpha = 1f }
    }

    private fun edit(open: Boolean, keyboard: Boolean = true) {
        editing = open
        val ime = getSystemService(InputMethodManager::class.java)!!
        if (!open) {
            editor.hint = "输入指令"
            ime.hideSoftInputFromWindow(editor.windowToken, 0)
            editor.text.clear()
            editor.clearFocus()
        }
        params.flags = if (open) params.flags and LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            else params.flags or LayoutParams.FLAG_NOT_FOCUSABLE
        render(bridge.agentState.value)
        wm.updateViewLayout(panel, params)
        if (open && keyboard) editor.post {
            editor.requestFocus()
            ime.showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun send() {
        val goal = editor.text.toString().trim()
        if (goal.isEmpty()) return
        edit(false)
        AgentController.start(goal)
    }

    private fun notice(text: String) {
        bridge.log(text)
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    private fun toggleVoice() {
        if (voice.enabled) return voice.disable()
        if (!microphoneReady || checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return notice("请在首页授权麦克风，再关闭并重新启动胶囊")
        }
        val value = config ?: return notice("正在读取配置，请稍后重试")
        if (editing) edit(false)
        voice.enable(value)
    }

    private fun stopTask() {
        speaker.stop()
        AgentController.stop()
        voice.taskEnded(discardPending = true)
    }

    private fun voiceCommand(text: String) {
        if (isStopCommand(text)) return stopTask()
        if (editing) edit(false)
        replacing = true
        try {
            AgentController.stop() // Cancel the old owner before releasing its suspended step.
            AgentController.pauseForVoice(false)
            LevelCommand.parseVolume(text)?.let { return adjustVolume(it) }
            if (LevelCommand.restoreAutoBrightness(text)) return adjustBrightness(null)
            LevelCommand.parseBrightness(text)?.let { return adjustBrightness(it) }
            AgentController.start(text)
        } finally { replacing = false }
    }

    private fun adjustVolume(command: LevelCommand) {
        val status = try {
            val audio = checkNotNull(getSystemService(AudioManager::class.java))
            val stream = AudioManager.STREAM_MUSIC
            val max = audio.getStreamMaxVolume(stream)
            if (audio.isVolumeFixed || max <= 0) "当前设备音量固定" else {
                val target = command.target(audio.getStreamVolume(stream), max)
                audio.setStreamVolume(stream, target, AudioManager.FLAG_SHOW_UI)
                val actual = audio.getStreamVolume(stream)
                "媒体音量已调至 ${(actual * 100.0 / max).roundToInt()}%"
            }
        } catch (_: RuntimeException) {
            "系统未允许调节媒体音量"
        }
        showLocalStatus(status)
    }

    private fun adjustBrightness(command: LevelCommand?) {
        val status = try {
            val resolver = contentResolver
            val mode = Settings.System.SCREEN_BRIGHTNESS_MODE
            val level = Settings.System.SCREEN_BRIGHTNESS
            val manual = Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            when {
                !Settings.System.canWrite(this) -> "请在首页授权亮度调节"
                command == null -> {
                    check(Settings.System.putInt(resolver, mode, Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC))
                    "已恢复自动亮度"
                }
                else -> {
                    val current = Settings.System.getInt(resolver, level)
                    val target = command.target(current, 255).coerceAtLeast(1)
                    check(Settings.System.putInt(resolver, level, target))
                    if (Settings.System.getInt(resolver, mode, manual) != manual) {
                        check(Settings.System.putInt(resolver, mode, manual))
                    }
                    val actual = Settings.System.getInt(resolver, level)
                    "屏幕亮度已调至 ${(actual * 100.0 / 255).roundToInt()}%"
                }
            }
        } catch (_: Exception) {
            "亮度调节失败，请检查系统权限"
        }
        showLocalStatus(status)
    }

    private fun showLocalStatus(status: String) {
        bridge.log(status)
        clearLocalStatus?.cancel()
        localStatus = status
        render(bridge.agentState.value)
        clearLocalStatus = scope.launch {
            delay(1800)
            localStatus = null
            render(bridge.agentState.value)
        }
    }

    private fun projectionType() = (if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0) or
        (if (microphoneReady) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)

    private fun endProjection() {
        val capture = ownedCapture ?: return
        bridge.capture = null
        ownedCapture = null
        capture.close()
        bridge.telemetry.value = com.way4skydive.app.stream.Telemetry()
        runCatching { startForeground(4, notification, projectionType()) }
    }

    private fun beginProjection(data: Intent) {
        try {
            startForeground(4, notification, projectionType() or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            val capture = ScreenStreamCapturer(this, panel) {
                stopTask()
                endProjection()
                notice("录屏已结束，后续任务使用单帧截图")
            }
            ownedCapture = capture
            bridge.capture = capture
            capture.start(Activity.RESULT_OK, data)
        } catch (_: RuntimeException) {
            endProjection()
            notice("录屏不可用，使用单帧截图")
        }
    }

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (bridge.overlay.value && bridge.capture == null)
            intent?.getParcelableExtra<Intent>("projection")?.let(::beginProjection)
        if (intent?.action == "close") stopSelf()
        else if (bridge.overlay.value) intent?.getStringExtra("goal")?.let {
            if (editing) edit(false)
            AgentController.start(it)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        AgentController.stop()
        voice.disable()
        bridge.feedback = null
        bridge.manualStop = null
        speaker.release()
        ownedCapture?.close()
        bridge.capture = null
        ownedCapture = null
        bridge.telemetry.value = com.way4skydive.app.stream.Telemetry()
        if (receiverRegistered) unregisterReceiver(screenReceiver)
        bridge.hideForCapture = null
        bridge.passThroughForGesture = null
        scope.cancel()
        if (::pulse.isInitialized) pulse.cancel()
        if (::panel.isInitialized && panel.isAttachedToWindow) wm.removeViewImmediate(panel)
        bridge.cursor?.let { wm.removeViewImmediate(it) }
        bridge.cursor = null
        bridge.blocked = null
        bridge.overlay.value = false
        super.onDestroy()
    }
}
