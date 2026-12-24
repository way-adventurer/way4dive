package com.way4skydive.app.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import java.util.Locale

class VoiceFeedbackSpeaker(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private var engine: TextToSpeech? = null
    private var ready = false
    private var pending: String? = null

    fun say(text: String) {
        if (ready) {
            engine?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "way4skydive")
            return
        }
        pending = text
        if (engine != null) return
        engine = TextToSpeech(context.applicationContext) { status ->
            main.post {
                val tts = engine ?: return@post
                ready = status == TextToSpeech.SUCCESS && tts.setLanguage(Locale.SIMPLIFIED_CHINESE) >= 0
                if (ready) pending?.let(::say)
                pending = null
            }
        }
    }

    fun stop() {
        pending = null
        engine?.stop()
    }

    fun release() {
        stop()
        ready = false
        engine?.shutdown()
        engine = null
    }
}
