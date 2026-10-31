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

    /**
     * Every callback waiting on a bind that is in flight, the first tap's included.
     *
     * One shared list matters: the later taps were once filed somewhere the answer
     * never looked, so a second tap during a slow bind got no reply and its play
     * button stayed greyed with nothing left to un-grey it.
     */
    private val waiters = mutableListOf<(Boolean, Boolean) -> Unit>()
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
     *
     * Every caller gets an answer, not just the first one. A second tap while a
     * bind is in flight used to return without one, so the pill that had been
     * greyed out to wait for the engine stayed greyed with nothing left to
     * un-grey it: the tap looked ignored, because it was.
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
        if (pendingPrepare) {
            waiters += onReady
            return
        }
        pendingPrepare = true
        waiters += onReady
        fun answer(ok: Boolean, timedOut: Boolean) {
            val calling = waiters.toList()
            waiters.clear()
            calling.forEach { it(ok, timedOut) }
        }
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
                        override fun onError(utteranceId: String?) = skipBadChunk(utteranceId)
                    })
                }
                answer(ready, false)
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
                answer(false, true)
            }
        }, 15_000)
    }

    /**
     * One line the engine refused is not the end of the book.
     *
     * A single bad utterance used to stop everything and reset the play icon, so
     * an odd character 200 pages in silently finished reading with no explanation.
     * The line is skipped and the next one is queued instead; only running off the
     * end of the book is allowed to say the book is finished.
     */
    private fun skipBadChunk(utteranceId: String?) {
        val index = utteranceId?.toIntOrNull() ?: return
        if (index != next - 1) return // a stale error after stop or jump
        if (!speaking) return
        AppLog.w("tts", "chunk $index was refused, moving on")
        next = index + 1
        if (next >= chunks.size) {
            speaking = false
            onFinished()
        } else {
            queueAhead()
        }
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
    fun setText(body: String) = setChunks(split(body))

    /**
     * Take an already split book.
     *
     * Splitting is a pass over every character of it, which belongs off the main
     * thread, so the reader does that part itself and hands the list over here.
     */
    fun setChunks(planned: List<Chunk>) {
        chunks = planned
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

    /**
     * Move the needle without speaking.
     *
     * This is where a skip lands while the reading is paused: the place changes,
     * the page follows it, and the next play starts from there instead of from
     * wherever the voice stopped.
     */
    fun seek(chunk: Int) {
        next = chunk.coerceIn(0, (chunks.size - 1).coerceAtLeast(0))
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
