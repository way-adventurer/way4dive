package com.way4skydive.app.agent

import com.way4skydive.app.service.RecoverableActionException
import com.way4skydive.app.service.StaleFrameException
import com.way4skydive.app.service.VisualPastePending
import com.way4skydive.app.stream.ActionDebouncer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.IOException

private class InterruptedByVoice : CancellationException()

/** One gate per task. Cancel the current child, never the task that owns its history. */
internal class VoiceGate {
    private val held = MutableStateFlow(false)
    val paused get() = held.value
    private var active: Job? = null

    fun pause(value: Boolean) {
        val child = synchronized(this) {
            held.value = value
            if (value) active else null
        }
        child?.cancel(InterruptedByVoice())
    }

    suspend fun <T> runStep(block: suspend () -> T): T = coroutineScope {
        held.first { !it }
        val child = async(start = CoroutineStart.LAZY) { block() }
        synchronized(this@VoiceGate) {
            if (held.value) child.cancel(InterruptedByVoice()) else active = child
        }
        try {
            child.await()
        } finally {
            synchronized(this@VoiceGate) { if (active === child) active = null }
        }
    }
}

internal enum class RepeatDecision { EXECUTE, OBSERVE, CORRECT, STOP }

/** State belongs to one goal. A discarded prediction never becomes a successful action. */
internal class TaskLoop(
    private val gate: VoiceGate = VoiceGate(),
    private val discardFrame: () -> Unit = {}
) {
    private val entries = ArrayDeque<String>()
    val history get() = entries.toList()
    private val debounce = ActionDebouncer()
    private var repeats = 0
    private var failures = 0
    private var requestErrors = 0
    var completedSteps = 0L
        private set
    private var action: String? = null

    fun record(message: String) {
        entries.addLast(message.take(400))
        if (entries.size > 6) entries.removeFirst()
    }

    fun receivedPrediction() { requestErrors = 0 }

    fun checkCurrent(current: Boolean) {
        if (!current) throw StaleFrameException()
    }

    fun repeatDecision(key: String?, static: Boolean): RepeatDecision {
        if (!debounce.repeated(key, static)) {
            repeats = 0
            return RepeatDecision.EXECUTE
        }
        repeats++
        if (repeats >= 4) return RepeatDecision.STOP
        if (repeats == 1) {
            record("动作 ${key?.take(100)} 后页面可能仍在加载，已暂缓重复操作，请观察最新画面")
            return RepeatDecision.OBSERVE
        }
        record("动作 ${key?.take(100)} 后画面仍未变化，可能是加载中或坐标偏移。请换按钮、先滑动或输出 NOOP，不要重复原坐标")
        return RepeatDecision.CORRECT
    }

    suspend fun execute(details: String, dispatch: suspend () -> Unit) {
        action = details.take(160)
        dispatch()
        completedSteps++
        failures = 0
        action = null
    }

    suspend fun run(
        maxSteps: Int,
        status: suspend (String) -> Unit,
        pause: suspend (Long) -> Unit = { delay(it) },
        step: suspend TaskLoop.(Int) -> String?
    ): String {
        require(maxSteps >= 0)
        var round = 0
        var idleRounds = 0
        while (maxSteps == 0 || completedSteps < maxSteps) {
            val before = completedSteps
            currentCoroutineContext().ensureActive()
            action = null
            try {
                gate.runStep { step(++round) }?.let { return it }
            } catch (_: InterruptedByVoice) {
                currentCoroutineContext().ensureActive()
                debounce.reset()
                repeats = 0
                discardFrame()
                status("语音插话，暂停当前步骤")
                continue
            } catch (pending: VisualPastePending) {
                debounce.reset()
                repeats = 0
                val focus = if (pending.tapped) "并激活输入框/搜索框" else "，请先定位并激活输入框/搜索框"
                record("已将「${pending.text.take(260)}」复制到剪贴板$focus：若键盘顶部出现剪贴板候选词条请直接 TAP 它，否则对当前输入框位置执行 LONGPRESS 再点击「粘贴」；文字填入后请按用户目标继续点击对应的「搜索」或「发送」按钮")
                status("正在查找剪贴板候选")
            } catch (_: StaleFrameException) {
                debounce.reset()
                repeats = 0
                status("窗口已变化，重新观察")
            } catch (e: RecoverableActionException) {
                // A failed attempt mustn't trigger the static-screen duplicate guard next time.
                debounce.reset()
                repeats = 0
                val hint = if (action?.startsWith("type") == true) {
                    "请先点击输入框；若显示“按住说话”，先点击键盘图标切换到文字模式，再输入"
                } else "请观察最新画面，检查转场是否结束，再选择下一步"
                record("${action?.let { "动作 $it 未生效" } ?: "观察未完成"}：${e.message}。$hint")
                if (++failures > 3) return "连续 4 次操作未成功，${e.message}"
                status("${e.message}，重新观察（$failures/3）")
            } catch (e: IOException) {
                if (++requestErrors >= 3) return "连续 3 次请求失败，${e.message?.take(100)}"
                status("请求失败，重新观察（$requestErrors/2）")
                pause(600L * requestErrors)
            }
            idleRounds = if (before == completedSteps) idleRounds + 1 else 0
            if (idleRounds >= 20) return "连续 20 轮未执行有效动作，已停止等待"
        }
        return "已达步数上限"
    }
}
