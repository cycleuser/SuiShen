package com.cycleuser.assistant.util

import android.content.Context
import android.speech.tts.TextToSpeech
import java.util.Locale

/**
 * Optional voice output.
 *
 * A phone assistant that answers silently is only half useful when the user is
 * driving or cooking, so replies can be spoken. Initialisation is lazy and every
 * failure is swallowed: a missing TTS engine must never break a conversation.
 */
object Speaker {

    private var tts: TextToSpeech? = null
    private var ready = false
    private var pending: String? = null

    fun init(context: Context) {
        if (tts != null) return
        tts = TextToSpeech(context.applicationContext) { status ->
            ready = status == TextToSpeech.SUCCESS
            if (ready) {
                tts?.language = Locale.getDefault()
                tts?.setSpeechRate(1.05f)
                pending?.let { speak(it) }
                pending = null
            } else {
                AppLog.w("tts", "text-to-speech engine unavailable")
            }
        }
    }

    fun speak(text: String) {
        val clean = text.trim().take(600)
        if (clean.isEmpty()) return
        val engine = tts
        if (engine == null) {
            pending = clean
            return
        }
        if (!ready) {
            pending = clean
            return
        }
        runCatching {
            engine.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "cycleuser")
        }.onFailure { AppLog.w("tts", "speak failed: ${it.message}") }
    }

    fun stop() {
        runCatching { tts?.stop() }
    }

    fun shutdown() {
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
        ready = false
    }
}
