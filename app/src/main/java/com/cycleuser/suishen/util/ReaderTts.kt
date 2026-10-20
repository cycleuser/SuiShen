package com.cycleuser.suishen.util

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/**
 * Reads a book out loud, one sentence group at a time.
 *
 * The system text-to-speech engine is used on purpose: it is already on the phone,
 * it works offline with the local voices, and reading a novel aloud is not the
 * place to spend two gigabytes on a neural vocoder. What is ours is the pacing -
 * a long book is split into chunks, the reader is told which chunk is speaking so
 * it can highlight and scroll, and stopping keeps the place.
 */
class ReaderTts(
    context: Context,
    private val onChunk: (index: Int) -> Unit,
    private val onFinished: () -> Unit,
) {

    private var tts: TextToSpeech? = null
    private var ready = false
    private var pendingPrepare = false
    private var chunks: List<Chunk> = emptyList()
    private var next = 0
    private var speaking = false
    private var rate = 1.0f

    data class Chunk(val text: String, val start: Int, val end: Int)

    val isSpeaking: Boolean get() = speaking

    /**
     * Binds to the system engine, with a watchdog.
     *
     * The connection is usually immediate, but a wedged engine leaves the
     * callback un-fired forever: the user taps a pill that does nothing, with
     * no way to know. The watchdog answers no after fifteen seconds, shuts the
     * dead client down, and the next prepare call builds a new one - which is
     * exactly the second chance a wedged bind sometimes needs.
     */
    fun prepare(engineContext: Context, onReady: (ok: Boolean, timedOut: Boolean) -> Unit = { _, _ -> }) {
        if (tts != null && !ready && !pendingPrepare) {
            // A client exists but never came up: a wedged bind. Start over.
            AppLog.w("tts", "rebuilding a bind that never came up")
            runCatching { tts?.shutdown() }
            tts = null
        }
        if (tts != null) {
            onReady(ready, false)
            return
        }
        if (pendingPrepare) return // the watchdog is running; it will answer
        pendingPrepare = true
        var settled = false
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        var client: TextToSpeech? = null
        client = TextToSpeech(engineContext.applicationContext) { status ->
            if (!settled) {
                settled = true
                pendingPrepare = false
                main.removeCallbacksAndMessages(null)
                ready = status == TextToSpeech.SUCCESS
                if (ready) {
                    tts?.language = pickLanguage()
                    tts?.setSpeechRate(rate)
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            val index = utteranceId?.toIntOrNull() ?: return
                            speaking = true
                            onChunk(index)
                        }

                        override fun onDone(utteranceId: String?) {
                            val index = utteranceId?.toIntOrNull() ?: return
                            if (index != next - 1) return // a stale callback after stop or jump
                            if (!speaking) return
                            next = index + 1
                            if (next >= chunks.size) {
                                speaking = false
                                onFinished()
                            } else {
                                queueAhead()
                            }
                        }

                        @Deprecated("older engines only call this one")
                        override fun onError(utteranceId: String?) {
                            speaking = false
                            onFinished()
                        }
                    })
                }
                onReady(ready, false)
            } else {
                // The engine answered after the watchdog gave up: keep nothing
                // half-bound around for a later tap to trip over.
                runCatching { tts?.shutdown() }
                tts = null
            }
        }
        tts = client
        main.postDelayed({
            if (!settled) {
                settled = true
                pendingPrepare = false
                AppLog.w("tts", "the engine did not answer the connection in 15 s")
                runCatching { tts?.shutdown() }
                tts = null
                ready = false
                onReady(false, true)
            }
        }, 15_000)
    }

    /**
     * Chinese and English both appear in these collections, so the voice follows
     * the text rather than the phone's locale: a Chinese book on an English phone
     * should still be read by a Chinese voice if one is installed.
     */
    private fun pickLanguage(): Locale {
        val engine = tts ?: return Locale.getDefault()
        val sample = chunks.firstOrNull()?.text.orEmpty()
        val chinese = sample.count { it.code in 0x4E00..0x9FFF }
        val target = if (chinese * 3 > sample.length) Locale.SIMPLIFIED_CHINESE else Locale.US
        val available = engine.isLanguageAvailable(target)
        return if (available >= TextToSpeech.LANG_AVAILABLE) target else Locale.getDefault()
    }

    /** Splits [body] into chunks of roughly a paragraph, keeping character ranges. */
    fun setText(body: String) {
        chunks = split(body)
        next = 0
    }

    /** Which chunk holds this absolute character offset, or the first chunk. */
    fun chunkAt(offset: Int): Int {
        val index = chunks.indexOfFirst { offset < it.end }
        return if (index < 0) 0 else index
    }

    /** The chunk the engine reports as speaking, or null past the end. */
    fun chunk(index: Int): Chunk? = chunks.getOrNull(index)

    fun start(fromChunk: Int = next) {
        next = fromChunk.coerceIn(0, (chunks.size - 1).coerceAtLeast(0))
        speakFrom(next)
    }

    /**
     * Queues a short lookahead from the current chunk, never the whole book.
     *
     * Queuing ~20,000 engine.speak() calls for a 5 MB work ANRs the app before
     * the first word is spoken; the engine only needs enough work to bridge a
     * callback, and [onDone] tops the queue up.
     */
    private fun speakFrom(index: Int) {
        val engine = tts
        if (engine == null || !ready || chunks.isEmpty()) return
        speaking = true
        queueAhead()
    }

    private fun queueAhead() {
        val engine = tts ?: return
        val limit = minOf(chunks.size, next + LOOKAHEAD)
        for (i in next until limit) {
            val id = i.toString()
            val mode = if (i == next) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            runCatching { engine.speak(chunks[i].text, mode, null, id) }
                .onFailure { AppLog.w("tts", "speak $i failed: ${it.message}") }
        }
    }

    fun pause() {
        speaking = false
        runCatching { tts?.stop() }
    }

    fun resume() = start(next)

    fun setRate(value: Float) {
        rate = value.coerceIn(0.6f, 1.8f)
        runCatching { tts?.setSpeechRate(rate) }
    }

    fun shutdown() {
        speaking = false
        pendingPrepare = false
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
        ready = false
    }

    companion object {
        /** How many queued chunks stand between play and the engine running dry. */
        private const val LOOKAHEAD = 16

        /**
         * Paragraph-sized chunks: big enough that the engine is not restarted every
         * sentence, small enough that a highlight and a pause land where the reader
         * expects.
         */
        fun split(body: String, target: Int = 260): List<Chunk> {
            val out = mutableListOf<Chunk>()
            var start = 0
            while (start < body.length) {
                var end = (start + target).coerceAtMost(body.length)
                if (end < body.length) {
                    // Prefer to break at a sentence end within the window.
                    val window = body.substring(start, end)
                    val stop = window.lastIndexOfAny(charArrayOf('。', '！', '？', '.', '!', '?', '\n'))
                    if (stop > target / 3) end = start + stop + 1
                }
                val text = body.substring(start, end).trim()
                if (text.isNotEmpty()) out.add(Chunk(text, start, end))
                start = end
            }
            return out
        }
    }
}
