package com.way4skydive.app.voice

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.*
import android.os.Bundle
import android.os.PowerManager
import android.speech.*
import com.way4skydive.app.data.ModelConfig
import com.way4skydive.app.service.AccessibilityBridge
import com.way4skydive.app.voice.VoiceSegmenter.Companion.FRAME
import com.way4skydive.app.voice.VoiceSegmenter.Companion.RATE
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import kotlin.coroutines.resume

enum class VoicePhase { OFF, PAUSED, WAITING, LISTENING, SPEAKING, RECOGNIZING }

class ContinuousVoiceManager(
    contextProvider: () -> Context,
    private val scope: CoroutineScope,
    private val onState: (VoicePhase, String) -> Unit,
    onCommand: (String) -> Unit,
    private val taskRunning: () -> Boolean,
    silenceSpeaker: () -> Unit,
    pauseForVoice: (Boolean) -> Unit,
    private val onError: (String) -> Unit
) {
    private val commands = VoiceCommands(silenceSpeaker, onCommand, pauseForVoice)
    private val asr = AsrClient()
    private val recorderLock = Mutex()
    private val context by lazy(contextProvider)
    private var session: Job? = null
    // Main-thread only. Pausing or dropping an utterance keeps the system service binding.
    private var recognizer: SpeechRecognizer? = null
    private var config: ModelConfig? = null
    private var paused = false
    var phase = VoicePhase.OFF
        private set
    val enabled get() = config != null

    private fun state(value: VoicePhase, partial: String = "") {
        phase = value
        onState(value, partial)
    }

    private fun unlocked() = context.getSystemService(PowerManager::class.java)!!.isInteractive &&
        !context.getSystemService(KeyguardManager::class.java)!!.isKeyguardLocked

    fun enable(value: ModelConfig) {
        config = value
        paused = !unlocked()
        restart(0)
    }

    fun disable() {
        config = null
        commands.release()
        session?.cancel()
        session = null
        recognizer?.destroy()
        recognizer = null
        state(VoicePhase.OFF)
    }

    fun screenChanged(off: Boolean) {
        if (!enabled) return
        val locked = off || !unlocked()
        if (locked == paused) return
        paused = locked
        restart(500)
    }

    fun taskEnded(discardPending: Boolean = false) {
        if (enabled && discardPending && phase != VoicePhase.WAITING) {
            restart(if (config?.asr?.cloud == true) 500 else 800)
        }
    }

    private fun restart(waitMs: Long) {
        val c = config ?: return
        commands.release()
        session?.cancel()
        session = null
        if (paused) {
            recognizer?.destroy()
            recognizer = null
            return state(VoicePhase.PAUSED)
        }
        state(VoicePhase.WAITING)
        session = scope.launch(Dispatchers.Main.immediate, start = CoroutineStart.LAZY) {
            try {
                delay(waitMs)
                if (c.asr.cloud) {
                    c.asr.credential(c)
                    cloud(c)
                } else {
                    listenContinuously(
                        recognize = {
                            currentCoroutineContext().ensureActive()
                            val speech = recognizer ?: createRecognizer().also { recognizer = it }
                            val result = withTimeoutOrNull(30_000L) { recognizeOnce(speech) }
                                ?: RecognitionRound(error = SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                            if (result.error != null || result.text.isBlank()) commands.release()
                            result
                        },
                        waiting = { quiet ->
                            state(VoicePhase.WAITING, if (quiet) "待命监听中" else "")
                        },
                        taskRunning = taskRunning,
                        deliver = ::deliver,
                        log = AccessibilityBridge::log,
                        rebuild = {
                            // Keep the silence counter across the rebind. Create after the cooldown.
                            recognizer?.destroy()
                            recognizer = null
                        }
                    )
                    ensureActive()
                    disable()
                    onError(NO_VOICE_MESSAGE)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                disable()
                onError(when (e) {
                    is IOException, is IllegalStateException, is IllegalArgumentException -> e.message ?: "语音启动失败"
                    else -> "无法启动语音，请检查麦克风权限"
                })
            }
        }
        session?.start()
    }

    private fun createRecognizer(): SpeechRecognizer {
        check(SpeechRecognizer.isRecognitionAvailable(context)) {
            "部分国行机型未预装标准系统语音服务。请在模型设置中开启云端 ASR，如 SiliconFlow SenseVoiceSmall（免费额度以平台为准）"
        }
        return SpeechRecognizer.createSpeechRecognizer(context)
    }

    private fun deliver(value: String) {
        val text = value.trim()
        val current = config
        if (current == null || paused || !unlocked()) {
            commands.release()
            return
        }
        commands.finalResult(text, taskRunning(), current.requireCommandIntent, AccessibilityBridge::log)
    }

    private suspend fun cloud(c: ModelConfig) = coroutineScope {
        val attempts = AsrSession()
        var speaking = false
        var uploading = false
        fun refresh() = state(when {
            uploading -> VoicePhase.RECOGNIZING
            speaking -> VoicePhase.SPEAKING
            else -> VoicePhase.LISTENING
        })
        val owner = currentCoroutineContext().job
        record { active ->
            if (owner.isActive) {
                speaking = active
                refresh()
                if (active) commands.beginning()
            }
        }.buffer(1, BufferOverflow.DROP_OLDEST).flowOn(Dispatchers.IO).collectLatest { wav ->
            ensureActive()
            uploading = true
            refresh()
            val result = attempts.recognize(onError) { asr.transcribe(c, wav) }
            ensureActive()
            uploading = false
            refresh()
            if (result != null) deliver(result)
        }
    }

    private fun record(onSpeech: (Boolean) -> Unit) = flow {
        recorderLock.withLock {
            check(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                "请在首页授权麦克风"
            }
            val mono = AudioFormat.CHANNEL_IN_MONO
            val pcm = AudioFormat.ENCODING_PCM_16BIT
            val min = AudioRecord.getMinBufferSize(RATE, mono, pcm)
            check(min > 0) { "设备不支持 16 kHz 录音" }
            val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, mono, pcm,
                maxOf(min, FRAME * 20))
            val effects = mutableListOf<android.media.audiofx.AudioEffect>()
            try {
                check(recorder.state == AudioRecord.STATE_INITIALIZED) { "录音初始化失败" }
                runCatching {
                    if (android.media.audiofx.AcousticEchoCanceler.isAvailable())
                        android.media.audiofx.AcousticEchoCanceler.create(recorder.audioSessionId)?.let {
                            effects.add(it)
                            it.enabled = true
                        }
                }
                runCatching {
                    if (android.media.audiofx.NoiseSuppressor.isAvailable())
                        android.media.audiofx.NoiseSuppressor.create(recorder.audioSessionId)?.let {
                            effects.add(it)
                            it.enabled = true
                        }
                }
                recorder.startRecording()
                check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "麦克风不可用" }
                val vad = VoiceSegmenter()
                val frame = ShortArray(FRAME)
                withContext(Dispatchers.Main.immediate) { onSpeech(false) }
                while (currentCoroutineContext().isActive) {
                    var offset = 0
                    while (offset < FRAME) {
                        currentCoroutineContext().ensureActive()
                        val n = recorder.read(frame, offset, FRAME - offset, AudioRecord.READ_BLOCKING)
                        check(n > 0) { "录音中断，请重新开启语音" }
                        offset += n
                    }
                    val before = vad.speaking
                    val wav = vad.accept(frame)
                    if (before != vad.speaking) withContext(Dispatchers.Main.immediate) { onSpeech(vad.speaking) }
                    if (wav != null) emit(wav)
                }
            } finally {
                runCatching { recorder.stop() }
                effects.forEach { runCatching { it.release() } }
                recorder.release()
            }
        }
    }

    private suspend fun recognizeOnce(speech: SpeechRecognizer): RecognitionRound =
        suspendCancellableCoroutine { cont ->
            var peak: Float? = null
            var hasPartial = false
            var partialTimeout: Job? = null
            fun round(text: String = "", error: Int? = null) =
                RecognitionRound(text, error, peak, hasPartial)
            fun result(data: Bundle?) = data?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull { it.isNotBlank() }.orEmpty()
            fun complete(value: RecognitionRound) {
                partialTimeout?.cancel()
                if (cont.isActive) cont.resume(value)
            }
            speech.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (cont.isActive) state(VoicePhase.LISTENING)
                }
                override fun onBeginningOfSpeech() {
                    if (cont.isActive) {
                        state(VoicePhase.SPEAKING)
                        commands.beginning()
                    }
                }
                override fun onRmsChanged(rmsdB: Float) {
                    if (cont.isActive && rmsdB.isFinite()) peak = maxOf(peak ?: rmsdB, rmsdB)
                }
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
                override fun onPartialResults(partialResults: Bundle?) {
                    if (!cont.isActive) return
                    val partial = result(partialResults)
                    if (partial.isNotBlank()) hasPartial = true
                    if (commands.partial(partial, taskRunning())) {
                        // A partial stop is the only early exit before the engine's terminal callback.
                        complete(round(partial))
                        speech.cancel()
                    } else if (partial.isNotBlank()) {
                        state(VoicePhase.SPEAKING, commands.heldText ?: if (config?.requireCommandIntent == true) "" else partial)
                        if (commands.heldText != null) {
                            partialTimeout?.cancel()
                            partialTimeout = scope.launch(Dispatchers.Main.immediate) {
                                delay(6000)
                                if (cont.isActive) {
                                    complete(round(error = SpeechRecognizer.ERROR_SPEECH_TIMEOUT))
                                    speech.cancel()
                                }
                            }
                        }
                    }
                }
                override fun onEndOfSpeech() {
                    if (cont.isActive) state(VoicePhase.RECOGNIZING, commands.heldText.orEmpty())
                }
                override fun onResults(results: Bundle?) {
                    complete(round(result(results)))
                }
                override fun onError(error: Int) {
                    complete(round(error = error))
                }
            })
            cont.invokeOnCancellation {
                partialTimeout?.cancel()
                // All session cancellation paths are owned by the overlay's main-thread scope.
                if (recognizer === speech) runCatching { speech.cancel() }
            }
            speech.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3))
        }
}
