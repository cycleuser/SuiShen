package com.cycleuser.suishen.util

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
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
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

    /**
     * Speak, starting the engine first if nothing has yet.
     *
     * Talking back used to depend on the phone already having been asked to talk
     * when the app started: the engine was only built at startup when the setting
     * had been left on before, so the first spoken answer of a session - and
     * every answer sent with the voice flag from the microphone - was swallowed
     * without a word about it.
     */
    fun speak(context: Context, text: String) {
        if (tts == null) init(context)
        speak(text)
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
