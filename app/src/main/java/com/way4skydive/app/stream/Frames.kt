package com.way4skydive.app.stream

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs

enum class Motion { STATIC, ANIMATING, SCENE_CHANGED }

class FrameDiffDetector {
    private var last: IntArray? = null

    fun sample(pixels: IntArray, width: Int, height: Int, stride: Int = width): IntArray {
        require(width > 0 && height > 0 && stride >= width && pixels.size >= stride * height)
        return IntArray(1024) { i ->
            val p = pixels[(2 * (i / 32) + 1) * height / 64 * stride + (2 * (i % 32) + 1) * width / 64]
            (77 * (p shr 16 and 255) + 150 * (p shr 8 and 255) + 29 * (p and 255)) shr 8
        }
    }

    fun detect(gray: IntArray): Motion {
        val before = last
        last = gray
        return if (before == null) Motion.SCENE_CHANGED else classify(mad(before, gray))
    }

    companion object {
        fun mad(a: IntArray, b: IntArray): Double {
            require(a.size == 1024 && b.size == 1024)
            var sum = 0
            for (i in a.indices) sum += abs(a[i] - b[i])
            return sum / (255.0 * a.size)
        }
        fun classify(value: Double) = when {
            value < .015 -> Motion.STATIC
            value <= .08 -> Motion.ANIMATING
            else -> Motion.SCENE_CHANGED
        }
    }
}

data class Frame(val time: Long, val jpeg: String, val motion: Motion, val gray: IntArray = intArrayOf(),
                 val window: Int = -1, val epoch: Long = 0)

class FrameRingBuffer(private val capacity: Int = 5) {
    init { require(capacity > 0) }
    private val frames = ArrayDeque<Frame>()
    private val current = MutableStateFlow<Frame?>(null)
    val latest = current.asStateFlow()
    private var epoch = 0L

    @Synchronized fun append(frame: Frame) {
        val prev = frames.lastOrNull()
        if (prev != null && frame.time <= prev.time) return
        if (prev == null || prev.window != frame.window || frame.motion == Motion.SCENE_CHANGED) epoch++
        val stamped = frame.copy(epoch = epoch)
        frames.addLast(stamped)
        if (frames.size > capacity) frames.removeFirst()
        current.value = stamped
    }

    @Synchronized fun recent(count: Int = capacity) = frames.takeLast(count)
    @Synchronized fun clear() {
        frames.clear()
        current.value = null
    }
}

// Owned by the dispatch coroutine. A scene jump invalidates every older request,
// including responses already waiting for the execution slot.
internal class FrameGate {
    private val jobs = mutableMapOf<Long, Job>()
    private var epoch = -1L
    private var accepted = -1L
    val size get() = jobs.size

    fun observe(value: Long) {
        if (value <= epoch) return
        epoch = value
        jobs.values.forEach { it.cancel() }
        jobs.clear()
    }

    fun track(frame: Frame, job: Job) {
        if (frame.epoch != epoch) job.cancel() else jobs[frame.time] = job
    }

    fun accept(frame: Frame): Boolean {
        jobs.remove(frame.time)
        if (frame.epoch != epoch || frame.time <= accepted) return false
        accepted = frame.time
        jobs.keys.filter { it < accepted }.forEach { jobs.remove(it)?.cancel() }
        return true
    }

    fun cancel() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
    }
}

// A late response cannot displace a newer result, even if both complete in one scheduler tick.
internal class LatestSlot<T> {
    private var stamp = Long.MIN_VALUE
    private var value: T? = null
    @Synchronized fun offer(time: Long, item: T) {
        if (time <= stamp) return
        stamp = time
        value = item
    }
    @Synchronized fun take(): T? = value.also { value = null }
}

internal class ActionDebouncer {
    private var last: String? = null
    fun reset() { last = null }
    fun repeated(key: String?, static: Boolean): Boolean {
        val duplicate = static && key != null && key == last
        last = key
        return duplicate
    }
}

data class Telemetry(val fps: Double = 0.0, val motion: Motion? = null, val ttfa: Long? = null,
                     val tokens: Int? = null, val estimated: Boolean = false, val streaming: Boolean = false)
