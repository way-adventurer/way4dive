package com.way4skydive.app.voice

import android.speech.SpeechRecognizer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.IOException

internal const val NO_VOICE_MESSAGE = "未检测到语音，已停止监听，点麦克风可重新开启"

internal data class RecognitionRound(
    val text: String = "",
    val error: Int? = null,
    val rmsPeak: Float? = null,
    val hasPartial: Boolean = false
) {
    // Some engines never send RMS. A real transcript still counts as input.
    val heardAudio get() = text.isNotBlank() || hasPartial || (rmsPeak != null && rmsPeak >= 2f)
}

/** One retry budget per run of consecutive transient errors. Silence is a completed round. */
internal suspend fun listenContinuously(
    recognize: suspend () -> RecognitionRound,
    waiting: (quiet: Boolean) -> Unit,
    deliver: (String) -> Unit,
    log: (String) -> Unit,
    pause: suspend (Long) -> Unit = { delay(it) },
    rebuild: () -> Unit = {},
    taskRunning: () -> Boolean = { false }
) {
    var failures = 0
    var silentRounds = 0
    while (true) {
        currentCoroutineContext().ensureActive()
        val round = recognize()
        currentCoroutineContext().ensureActive()
        val noMatch = round.error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
            round.error == SpeechRecognizer.ERROR_NO_MATCH ||
            (round.error == null && round.text.isBlank())
        val running = taskRunning()
        silentRounds = if (!running && noMatch && !round.heardAudio) silentRounds + 1 else 0
        val diagnostics = "error=${round.error ?: 0} rms=${round.rmsPeak ?: "未上报"} heardAudio=${round.heardAudio}"
        when (val code = round.error) {
            null, SpeechRecognizer.ERROR_SPEECH_TIMEOUT, SpeechRecognizer.ERROR_NO_MATCH -> {
                failures = 0
                if (noMatch) {
                    log("系统语音 $diagnostics 静默=$silentRounds/6")
                    if (silentRounds >= 6) return
                    waiting(true)
                    if (silentRounds == 2) {
                        log("连续两轮未检测到声音，重建系统语音识别器")
                        rebuild()
                    }
                } else {
                    waiting(false)
                    deliver(round.text)
                }
                pause(800)
            }
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_CLIENT,
            SpeechRecognizer.ERROR_AUDIO, SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> {
                if (++failures > 4 && running) {
                    log("系统语音错误 ($code)，任务中重建识别器")
                    rebuild()
                    failures = 0
                    waiting(false)
                    pause(1800)
                    continue
                }
                if (failures > 4) {
                    throw IOException("系统语音错误 ($code)，连续重试 4 次仍失败，请检查网络和麦克风或切换云端 ASR")
                }
                waiting(false)
                log("系统语音错误 ($code) $diagnostics，900 ms 后重试 $failures/4")
                pause(900)
            }
            else -> throw IOException("系统语音错误 ($code)，请检查权限或切换云端 ASR")
        }
    }
}
