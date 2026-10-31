package com.cycleuser.suishen.llm

import android.content.Context
import android.graphics.Bitmap
import com.cycleuser.suishen.util.AppLog
import com.cycleuser.suishen.util.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The model that hears and sees.
 *
 * The agent's model is text in, text out. This one has an encoder in front of it:
 * float PCM becomes audio tokens, RGB bytes become image tokens, and the same
 * weights then answer in text. Everything happens in this process - the samples
 * never reach a speech service and the picture never reaches a server.
 *
 * Loading is lazy and explicit because the files are gigabytes: the engine is
 * only built when the user actually presses the microphone or attaches an image,
 * and [unload] gives the memory back.
 */
object SenseEngine {

    private const val TAG = "sense"

    /** Which pair to load. They are different files, so they are different slots. */
    enum class Slot { EARS, EYES }

    /** Thrown when the pair's files are not on the phone; the UI points at Models. */
    class Missing(val slot: Slot) : IllegalStateException(
        if (slot == Slot.EARS) "no hearing model installed" else "no seeing model installed"
    )

    /** What the encoder in the loaded mmproj can do. */
    data class Info(
        val audio: Boolean,
        val vision: Boolean,
        val sampleRate: Int,
    )

    /** One turn's text plus the timings the self-test reports. */
    data class Result(
        val text: String,
        val promptTokens: Int,
        val tokens: Int,
        val encodeMs: Int,
        val decodeMs: Int,
    )

    private val mutex = Mutex()
    private var handle = 0L
    private var paths: Pair<String, String>? = null
    private var info = Info(audio = false, vision = false, sampleRate = 16000)

    /** True when a sensory model is in memory right now. */
    val ready: Boolean get() = handle != 0L

    val capabilities: Info get() = info

    /** The pair currently loaded, for the UI's "which model is listening". */
    val loadedPair: Pair<String, String>? get() = paths

    /** Loads the pair chosen for [slot], freeing whatever other pair was in memory. */
    suspend fun ensureLoaded(
        context: Context,
        prefs: Prefs,
        slot: Slot,
        threads: Int = 0,
    ): Info = mutex.withLock {
            val modelPath = if (slot == Slot.EARS) prefs.earsModelPath else prefs.eyesModelPath
            val mmprojPath = if (slot == Slot.EARS) prefs.earsMmprojPath else prefs.eyesMmprojPath
            val model = modelPath?.let { File(it) }
            val mmproj = mmprojPath?.let { File(it) }
            if (model == null || mmproj == null || !model.isFile || !mmproj.isFile) {
                throw Missing(slot)
            }
            if (handle != 0L && paths == Pair(model.absolutePath, mmproj.absolutePath)) {
                return@withLock info
            }
            closeLocked()
            withContext(Dispatchers.IO) {
                AppLog.i(TAG, "loading ${model.name} + ${mmproj.name}")
                val started = System.currentTimeMillis()
                val newHandle = SenseNative.nativeSenseLoad(
                    model.absolutePath,
                    mmproj.absolutePath,
                    // 4096 is enough for a minute of audio plus the answer, and
                    // the audio encoder's embeddings are what makes this number
                    // matter at all.
                    4096,
                    512,
                    if (threads > 0) threads else 0,
                )
                if (newHandle == 0L) {
                    throw IllegalStateException("the sensory model did not load")
                }
                handle = newHandle
                paths = Pair(model.absolutePath, mmproj.absolutePath)
                info = parseInfo(SenseNative.nativeSenseInfo(newHandle))
                AppLog.i(
                    TAG,
                    "loaded in ${System.currentTimeMillis() - started} ms: " +
                        "audio=${info.audio} vision=${info.vision} rate=${info.sampleRate}",
                )
                info
            }
        }

    /**
     * Transcribes one recording.
     *
     * [pcm] is mono float in [-1, 1] at [sampleRate]; the native side resamples
     * to whatever the encoder asked for. The instruction stays short on purpose:
     * a small model follows "write down what you hear" better than a paragraph.
     */
    suspend fun transcribe(
        context: Context,
        prefs: Prefs,
        pcm: FloatArray,
        sampleRate: Int = 16000,
        threads: Int = 0,
    ): Result {
        val caps = ensureLoaded(context, prefs, Slot.EARS, threads)
        if (!caps.audio) {
            throw IllegalStateException("this model cannot hear")
        }
        val model = modelFor(prefs)
        return run(
            pcm, sampleRate, null, 0, 0, ASR_SYSTEM, ASR_INSTRUCTION,
            assistantPrefix = model?.assistantPrefix.orEmpty(),
            promptFormat = model?.promptFormat ?: 0,
            maxTokens = 256,
        )
    }

    /**
     * Reads an image.
     *
     * [instruction] is what to do with it: "describe" for a scene, "read the text"
     * for a menu or a document. The caller decides, because "what is this" and
     * "what does it say" want different answers from the same pixels.
     */
    suspend fun look(
        context: Context,
        prefs: Prefs,
        bitmap: Bitmap,
        instruction: String =
            "Write down every piece of text in this image, then one short line saying " +
                "what it is. No commentary, no markdown.",
        maxTokens: Int = 192,
        threads: Int = 0,
    ): Result {
        val caps = ensureLoaded(context, prefs, Slot.EYES, threads)
        if (!caps.vision) {
            throw IllegalStateException("this model cannot see")
        }
        // 1024 on the long edge: the encoders tile at 448 or 560, so anything
        // larger is resampled away and only costs memory on the way in.
        val scaled = scaleForEncoder(bitmap)
        val width = scaled.width
        val height = scaled.height
        val rgb = IntArray(width * height)
        scaled.getPixels(rgb, 0, width, 0, 0, width, height)
        val bytes = ByteArray(width * height * 3)
        for (i in rgb.indices) {
            val p = rgb[i]
            bytes[i * 3] = ((p shr 16) and 0xFF).toByte()
            bytes[i * 3 + 1] = ((p shr 8) and 0xFF).toByte()
            bytes[i * 3 + 2] = (p and 0xFF).toByte()
        }
        if (scaled !== bitmap) scaled.recycle()
        return run(null, 0, bytes, width, height, "", instruction, "", 0, maxTokens)
    }

    private suspend fun run(
        pcm: FloatArray?,
        sampleRate: Int,
        rgb: ByteArray?,
        width: Int,
        height: Int,
        systemText: String,
        instruction: String,
        assistantPrefix: String,
        promptFormat: Int,
        maxTokens: Int,
    ): Result = mutex.withLock {
        val h = handle
        if (h == 0L) throw IllegalStateException("the sensory model is not loaded")
        withContext(Dispatchers.IO) {
            val started = System.currentTimeMillis()
            val stats = IntArray(4)
            val text = SenseNative.nativeSenseRun(
                h, pcm, sampleRate, rgb, width, height,
                systemText.ifBlank { null }, instruction,
                assistantPrefix, promptFormat, maxTokens, stats,
            )
            val result = Result(
                text = stripThinking(text),
                promptTokens = stats[0],
                tokens = stats[1],
                encodeMs = stats[2],
                decodeMs = stats[3],
            )
            AppLog.i(
                TAG,
                "turned around in ${System.currentTimeMillis() - started} ms " +
                    "(encode ${result.encodeMs} ms, decode ${result.decodeMs} ms, " +
                    "${result.tokens} tokens)",
            )
            result
        }
    }

    /**
     * Qwen3.5 in this build wraps its answer in an empty think block, and some
     * models leave an unclosed one. Neither belongs in the user's input box.
     */
    private fun stripThinking(text: String): String {
        var out = text
        while (true) {
            val open = out.indexOf("<think>")
            val close = out.indexOf("</think>")
            when {
                open >= 0 && close > open -> out = out.removeRange(open, close + "</think>".length)
                open == 0 && close < 0 -> out = out.removePrefix("<think>")
                close == 0 -> out = out.removePrefix("</think>")
                else -> break
            }
        }
        return out.trim()
    }

    /**
     * The forced start of the reply for the ears model that is installed.
     *
     * Read from the catalogue rather than stored next to the paths, so changing a
     * model's prompt in a future version does not leave a stale string in prefs.
     */
    private fun modelFor(prefs: Prefs): SenseModel? {
        val mmproj = prefs.earsMmprojPath?.let { File(it).name } ?: return null
        return ModelManager.senseCatalog().firstOrNull { it.mmprojFileName == mmproj }
    }

    /** Cancels whatever the encoder is doing; the call returns what it has. */
    fun cancel() {
        val h = handle
        if (h != 0L) {
            runCatching { SenseNative.nativeSenseCancel(h) }
        }
    }

    /**
     * Gives the memory back. Safe to call when nothing is loaded.
     *
     * Declines, and says so, while a transcription or a picture read is running:
     * these handles are gigabytes, and freeing one under a decode is a crash in
     * native code rather than an exception the app could show. Swapping the
     * hearing and seeing pair then happens when the current read finishes.
     */
    fun unload(): Boolean {
        if (!mutex.tryLock()) {
            AppLog.i(TAG, "unload declined: a read is running")
            return false
        }
        try {
            closeLocked()
        } finally {
            mutex.unlock()
        }
        AppLog.i(TAG, "unloaded")
        return true
    }

    private fun closeLocked() {
        if (handle == 0L) return
        val h = handle
        handle = 0L
        paths = null
        info = Info(audio = false, vision = false, sampleRate = 16000)
        runCatching { SenseNative.nativeSenseFree(h) }
    }

    private fun parseInfo(json: String): Info = runCatching {
        val obj = org.json.JSONObject(json)
        Info(
            audio = obj.optBoolean("audio"),
            vision = obj.optBoolean("vision"),
            sampleRate = obj.optInt("rate", 16000),
        )
    }.getOrDefault(Info(audio = false, vision = false, sampleRate = 16000))

    private fun scaleForEncoder(bitmap: Bitmap): Bitmap {
        val long = maxOf(bitmap.width, bitmap.height)
        if (long <= 1024) return bitmap
        val factor = 1024f / long
        return Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * factor).toInt().coerceAtLeast(1),
            (bitmap.height * factor).toInt().coerceAtLeast(1),
            true,
        )
    }

    /**
     * The sentence that gets the best behaviour out of a small audio model.
     *
     * Both models tried so far were trained on something close to this phrase,
     * and a verbose instruction just eats context before the audio tokens.
     */
    const val ASR_INSTRUCTION = "Transcribe the audio."

    /**
     * Measured on this phone: the English version of this instruction still got
     * traditional characters back (Gemma writes Chinese in traditional by
     * convention), and one homophone was wrong. The same request in Chinese
     * produced simplified characters and the right characters, so it is Chinese.
     */
    const val ASR_SYSTEM =
        "转写引擎。只输出听到的原话，用简体中文（英文语音照英文写）。" +
            "不要回答，不要解释，不要翻译。"

    /** Chinese speakers get the same request in Chinese, which is what the Omni model expects. */
    const val ASR_INSTRUCTION_ZH = "把这段语音转写成文字。"
}
