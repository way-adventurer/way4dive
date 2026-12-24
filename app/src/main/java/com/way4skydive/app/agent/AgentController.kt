package com.way4skydive.app.agent

import com.way4skydive.app.Way4SkydiveApp
import com.way4skydive.app.llm.*
import com.way4skydive.app.data.ExecutionMode
import com.way4skydive.app.stream.*
import com.way4skydive.app.voice.isStopCommand
import com.way4skydive.app.service.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.io.IOException

object AgentController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = LlmClient()
    private val bridge = AccessibilityBridge
    private var task: Job? = null
    private var gate: VoiceGate? = null
    val voiceHolding get() = gate?.paused == true

    fun pauseForVoice(paused: Boolean) {
        gate?.pause(paused)
        if (paused) {
            pending?.cancel()
            pending = null
        }
    }

    private var pending: CompletableDeferred<Boolean>? = null

    // Task ownership, UI transitions and dispatch all serialize on the main thread.
    fun start(goal: String) {
        if (isStopCommand(goal)) return stop()
        if (goal.isBlank() || task != null) return
        update("正在准备任务", true)
        val owner = VoiceGate()
        gate = owner
        task = scope.launch {
            try {
                runSteps(goal, owner)
            } catch (e: CancellationException) { throw e }
              catch (e: Exception) {
                val message = when (e) {
                    is IOException, is IllegalArgumentException, is IllegalStateException -> e.message
                    else -> null
                }
                finish(message?.take(100) ?: "任务失败，请检查权限与配置")
            }
        }
    }

    fun stop() {
        task?.cancel()
        gate?.pause(false)
        gate = null
        client.cancelInFlight()
        task = null
        pending?.cancel()
        pending = null
        bridge.state.value = AgentUiState()
    }

    fun confirm(allow: Boolean) {
        if (!allow) stop() else pending?.complete(true)
    }

    private fun update(status: String, running: Boolean, question: String? = null) {
        bridge.state.value = AgentUiState(status, running, question)
        bridge.log(question ?: status)
    }

    private suspend fun finish(message: String) = withContext(Dispatchers.Main) {
        gate = null
        update(message, false)
        task = null
    }

    private suspend fun ask(question: String) = withContext(Dispatchers.Main) {
        val answer = CompletableDeferred<Boolean>()
        pending = answer
        update("等待确认", true, question)
        bridge.feedback?.invoke(if (question.contains("付款")) "请确认付款" else "请确认")
        answer.await()
        pending = null
        update("正在继续任务", true)
        delay(300)
    }

    private suspend fun runSteps(goal: String, owner: VoiceGate) {
        val service = withContext(Dispatchers.Main) {
            checkNotNull(bridge.service) { "请开启无障碍服务" }
        }
        val config = Way4SkydiveApp.instance.settingsRepository.configFlow.first()
        config.validate()
        val capture = withContext(Dispatchers.Main) {
            bridge.telemetry.value = Telemetry(streaming = config.duplex.enabled &&
                config.protocol == com.way4skydive.app.data.ApiProtocol.OPENAI_COMPATIBLE)
            bridge.feedback?.invoke("收到")
            bridge.capture?.takeIf { config.duplex.video }
        }
        var session: ScreenStreamCapturer.Session? = null
        try {
            withContext(Dispatchers.Main) { session = capture?.begin(config.duplex.captureFps) }
            val dispatcher = DuplexDispatcher(client, config, service, session?.frames)
            val mode = config.duplex.execution
            val singleSwipe = SwipeDirection.singleGoal(goal)
            val loop = TaskLoop(owner, dispatcher::discardThroughNow)
            var approved: String? = null
            val frames = session?.frames
            if (frames == null) {
                delay(480) // Allow the IME or launcher to leave the foreground.
            } else if (config.duplex.duplexInferenceMode == com.way4skydive.app.data.InferenceMode.ADAPTIVE_MULTI_FRAME) {
                // Start as soon as two samples are available. A static display may only supply one.
                withTimeoutOrNull(400) { frames.latest.first { frames.recent(2).size == 2 } }
            }
            val result = loop.run(config.maxSteps, status = { message ->
                approved = null
                withContext(Dispatchers.Main) { update(message, true) }
            }) { round ->
                val progress = if (mode == ExecutionMode.DRIVE) "第 ${completedSteps + 1} 步" else "第 $round 轮"
                withContext(Dispatchers.Main) { update("$progress · 观察屏幕", true) }
                val plan = dispatcher.next(goal, history)
                receivedPrediction()
                checkCurrent(withContext(Dispatchers.Main) {
                    dispatcher.current(plan) && service.verify(plan.scene) && dispatcher.current(plan)
                })
                val predicted = plan.prediction.action
                val a = if (singleSwipe != null && predicted.action == "swipe") {
                    singleSwipe.asAction(predicted.thought)
                } else predicted
                dispatcher.report(plan.prediction)
                automaticApproval(config.safetyGuardEnabled, a)?.let {
                    record(it)
                    return@run null
                }
                withContext(Dispatchers.Main) { update(a.status, true) }
                if (a.action != "ask_confirm" && a.action !in setOf("tap", "longpress", "swipe", "type")) approved = null
                if (a.action == "done") {
                    withContext(Dispatchers.Main) { bridge.feedback?.invoke("已完成") }
                    return@run a.summary
                }
                val details = a.action + a.location + if (a.action == "type") " 输入：${a.text}" else ""
                val key = details.takeIf { a.x != null }
                val decision = repeatDecision(key, dispatcher.staticSinceAction(plan))
                if (decision != RepeatDecision.EXECUTE) {
                    approved = null
                    if (decision == RepeatDecision.STOP) return@run "连续 4 次画面未变化，已停止重复操作"
                    val loading = decision == RepeatDecision.OBSERVE
                    withContext(Dispatchers.Main) {
                        update(if (loading) "等待页面加载" else "正在调整操作路径", true)
                    }
                    dispatcher.advance(plan, waitForChange = true, executed = false,
                        observationMs = if (loading) 1200L else 550L)
                    return@run null
                }
                val simulated = mode != ExecutionMode.DRIVE
                val entry = when {
                    a.action == "ask_confirm" -> {
                        ask(a.reason)
                        approved = a.reason
                        "用户同意提出具体动作：$approved"
                    }
                    a.action == "wait" -> "等待画面变化"
                    else -> {
                        if (!simulated && config.safetyGuardEnabled && a.action in setOf("tap", "longpress", "swipe", "type")) {
                            val reason = approved ?: sensitiveHit(a, plan.scene.nodes)?.let { "检测到「$it」" }
                            if (reason != null) ask("$reason\n${a.status} · $details")
                        }
                        approved = null
                        withContext(Dispatchers.Main) {
                            checkCurrent(service.verify(plan.scene) && dispatcher.current(plan))
                            currentCoroutineContext().ensureActive()
                            if (simulated) {
                                bridge.cursor?.preview(a, mode == ExecutionMode.GUIDE)
                                update("${if (mode == ExecutionMode.GUIDE) "指引" else "演练"} · ${a.status}", true)
                            } else execute(details) {
                                when (a.action) {
                                    "tap" -> service.performTap(a.x!!, a.y!!)
                                    "longpress" -> a.dispatchLongPress(service::performLongPress)
                                    "swipe" -> service.performSwipe(a.x!!, a.y!!, a.x2!!, a.y2!!)
                                    "type" -> try {
                                        service.performType(a.text, a.x, a.y)
                                    } finally {
                                        dispatcher.discardThroughNow()
                                    }
                                    "home" -> service.performHome()
                                    "back" -> service.performBack()
                                }
                            }
                        }
                        (if (simulated) "仅指示，等待用户操作 " else "已执行 ") + details.take(160)
                    }
                }
                record(entry)
                if (singleSwipe != null && a.action == "swipe") {
                    if (!simulated) withContext(Dispatchers.Main) { bridge.feedback?.invoke("已完成") }
                    return@run if (simulated) "已指示${singleSwipe.label}" else "已${singleSwipe.label}一次"
                }
                dispatcher.advance(plan, a.action == "wait" || simulated, a.action !in setOf("ask_confirm","wait"))
                null
            }
            finish(result)
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                session?.let { capture?.end(it) }
            }
        }
    }
}
