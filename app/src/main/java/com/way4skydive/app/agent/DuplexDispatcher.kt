package com.way4skydive.app.agent

import android.os.SystemClock
import com.way4skydive.app.data.*
import com.way4skydive.app.llm.*
import com.way4skydive.app.service.*
import com.way4skydive.app.stream.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

internal data class Planned(val scene: Scene, val frame: Frame, val prediction: Prediction)

internal fun adaptiveBatch(frames: List<Frame>, latest: Frame, after: Long): List<Frame> {
    if (latest.time <= after) return emptyList()
    // The ring increments epoch at each scene change, including an IME opening.
    return frames.filter {
        it.epoch == latest.epoch && it.window == latest.window &&
            it.time > after && it.time < latest.time && latest.time - it.time <= 2200
    }.takeLast(2) + latest
}

// Keep retries within the owning frame job so a scene change cancels both transports.
internal suspend fun inferAction(
    client: LlmClient, config: ModelConfig, stream: Boolean, goal: String,
    history: List<String>, nodes: String, frames: List<Frame>
): Prediction {
    val start = System.nanoTime()
    if (stream) {
        try {
            return client.streamNextAction(config, goal, frames, nodes, history)
        } catch (e: StreamActionException) {
            currentCoroutineContext().ensureActive()
            AccessibilityBridge.log("${e.message}，本帧改用非流式 JSON 重试一次")
        }
    }
    val action = client.requestNextAction(config, goal, frames.last().jpeg, nodes, history)
    return Prediction(action, (System.nanoTime() - start) / 1_000_000, 0, false, -1,
        if (stream) "fallback" else "json")
}

internal class DuplexDispatcher(
    private val client: LlmClient, private val config: ModelConfig,
    private val service: Way4SkydiveAccessibilityService, private val ring: FrameRingBuffer?
) {
    private val d = config.duplex
    private val stream = d.enabled && config.protocol == ApiProtocol.OPENAI_COMPATIBLE
    private val now get() = SystemClock.elapsedRealtime()
    private var earliest = 0L
    private var after = 0L
    private var lastCapture = -2000L
    private var lastActionFrame: Frame? = null

    fun discardThroughNow() {
        after = now
    }

    fun current(p: Planned): Boolean {
        if (ring == null) return true
        if (p.frame.gray.isEmpty()) return (ring.latest.value?.time ?: 0) <= p.frame.time
        val latest = ring.latest.value ?: return false
        return p.frame.epoch == latest.epoch &&
            FrameDiffDetector.mad(p.frame.gray, latest.gray) <= .08
    }

    fun staticSinceAction(p: Planned): Boolean {
        val old = lastActionFrame ?: return false
        if (p.frame.window != old.window) return false
        if (p.frame.gray.isEmpty() || old.gray.isEmpty()) {
            return if (p.scene.nodes.isBlank()) p.frame.jpeg == old.jpeg else previousNodes == p.scene.nodes
        }
        return p.frame.epoch == old.epoch && FrameDiffDetector.mad(p.frame.gray, old.gray) < .015
    }
    private var previousNodes = ""

    suspend fun advance(p: Planned, waitForChange: Boolean, executed: Boolean, observationMs: Long? = null) {
        if (executed) {
            lastActionFrame = p.frame
            previousNodes = p.scene.nodes
        }
        after = if (waitForChange) p.frame.time else now
        if (ring == null || p.frame.gray.isEmpty()) {
            delay(observationMs ?: config.stepDelayMs)
            return
        }
        // The producer stays live. Wake on change, or recheck a static page after a bounded wait.
        withTimeoutOrNull(observationMs ?: if (waitForChange) 3500L else 550L) {
            ring.latest.filterNotNull().first {
                it.time > after && (it.epoch != p.frame.epoch ||
                    FrameDiffDetector.mad(it.gray, p.frame.gray) >= .015)
            }
        }
    }

    suspend fun next(goal: String, history: List<String>): Planned {
        if (ring != null) {
            val plan = withTimeoutOrNull(55000) { race(goal, history, ring) }
            if (plan != null) {
                // Consume the frame even if verification or dispatch subsequently fails.
                after = plan.frame.time
                return plan
            }
        }
        // Some devices stop delivering projection frames on a static screen.
        return snapshot(goal, history)
    }

    private suspend fun snapshot(goal: String, history: List<String>): Planned {
        delay(maxOf(earliest, lastCapture + 1050) - now)
        val scene = try {
            service.observe()
        } finally {
            lastCapture = now
        }
        val frame = Frame(now, scene.image, Motion.STATIC, window = scene.window)
        after = frame.time
        earliest = now + d.minDispatchIntervalMs
        return Planned(scene, frame, inferAction(client, config, stream, goal, history, scene.nodes, listOf(frame)))
    }

    private suspend fun race(goal: String, history: List<String>, frames: FrameRingBuffer): Planned? = coroutineScope {
        val fallbackAt = maxOf(now, earliest) + 1500L
        val gate = FrameGate()
        val hand = LatestSlot<Planned>()
        val wake = Channel<Unit>(Channel.CONFLATED)
        val monitor = launch { frames.latest.collect { wake.trySend(Unit) } }
        var dispatched = -1L
        var result: Planned? = null
        try {
            while (result == null) {
                currentCoroutineContext().ensureActive()
                val latest = frames.latest.value
                if (gate.size == 0 && now >= fallbackAt &&
                    (latest == null || latest.time <= maxOf(after, dispatched))) return@coroutineScope null
                if (latest == null) {
                    gate.cancel()
                    withTimeoutOrNull(200) { wake.receive() }
                    continue
                }
                gate.observe(latest.epoch)
                val ready = hand.take()
                if (ready != null && gate.accept(ready.frame) && current(ready)) {
                    result = ready
                    break
                }
                val burst = d.duplexInferenceMode == InferenceMode.BURST_STREAM
                val canSend = latest.time > dispatched && latest.time > after && now >= earliest &&
                    gate.size < d.maxInFlight && (gate.size == 0 || burst || latest.motion != Motion.STATIC)
                if (canSend) {
                    val scene = withContext(Dispatchers.Main) { service.inspect(latest.jpeg) }
                    if (scene.window != latest.window) {
                        dispatched = latest.time
                        continue
                    }
                    val batch = if (burst || !stream) listOf(latest) else adaptiveBatch(frames.recent(), latest, after)
                    dispatched = latest.time
                    earliest = now + d.minDispatchIntervalMs
                    val job = launch(start = CoroutineStart.LAZY) {
                        val prediction = inferAction(client, config, stream, goal, history, scene.nodes, batch)
                        ensureActive()
                        hand.offer(latest.time, Planned(scene, latest, prediction))
                        wake.trySend(Unit)
                    }
                    gate.track(latest, job)
                    job.start()
                }
                val timeout = if (now < earliest) earliest - now else 200L
                withTimeoutOrNull(timeout.coerceAtLeast(1)) { wake.receive() }
            }
            checkNotNull(result)
        } finally {
            monitor.cancel()
            gate.cancel()
        }
    }

    fun report(p: Prediction) {
        AccessibilityBridge.telemetry.update {
            it.copy(ttfa = p.ttfaMs, tokens = p.tokens.takeIf { n -> n > 0 },
                estimated = p.estimated, streaming = stream && p.boundary != "fallback")
        }
    }
}
