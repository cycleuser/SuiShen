package com.cycleuser.suishen.llm

import com.cycleuser.suishen.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** A single chat turn handed to the model's own template. */
data class ChatMessage(val role: String, val content: String)

/** Sampling knobs, mapped onto the native sampler chain. */
data class SamplingParams(
    val maxTokens: Int = 256,
    val temperature: Float = 0.7f,
    val topK: Int = 40,
    val minP: Float = 0.05f,
    val topP: Float = 0.95f,
    val repeatPenalty: Float = 1.05f,
    val seed: Int = -1,
    val useGrammar: Boolean = true,

    /**
     * Keep generating after the model tries to stop. Only useful for measuring
     * throughput over a fixed number of tokens.
     */
    val ignoreEndOfText: Boolean = false,
)

/** What one native generation call produced. */
data class Generation(
    val text: String,
    val tokensGenerated: Int,
    val promptTokens: Int,
    val cancelled: Boolean,
    val elapsedMs: Long,
    /** Time spent putting the new prompt into the KV cache. */
    val prefillMs: Long = 0,
    /** Time in llama_process() for the one-token steps, i.e. raw decode. */
    val decodeMs: Long = 0,
    /** Time in sampling, including the grammar check per candidate. */
    val sampleMs: Long = 0,
) {
    val tokensPerSecond: Double
        get() = if (elapsedMs <= 0) 0.0 else tokensGenerated * 1000.0 / elapsedMs

    /** Throughput of the decode loop alone, with prefill and sampling removed. */
    val decodeTokensPerSecond: Double
        get() = if (decodeMs <= 0) 0.0 else tokensGenerated * 1000.0 / decodeMs
}

/** Facts about the loaded GGUF, decoded from the JSON the native layer returns. */
data class ModelFacts(
    val desc: String = "",
    val name: String = "",
    val nParams: Long = 0,
    val nCtxTrain: Int = 0,
    val nCtx: Int = 0,
    /** Bytes of key/value cache the context holds at [nCtx]. */
    val kvBytes: Long = 0,
    val nVocab: Int = 0,
    val hasChatTemplate: Boolean = true,
    val nThreads: Int = 0,
    val pinned: Boolean = false,
    val threadPlan: String = "",
) {
    companion object {
        fun parse(json: String): ModelFacts = try {
            val o = JSONObject(json)
            ModelFacts(
                desc = o.optString("desc"),
                name = o.optString("name"),
                nParams = o.optLong("nParams"),
                nCtxTrain = o.optInt("nCtxTrain"),
                nCtx = o.optInt("nCtx"),
                kvBytes = o.optLong("kvBytes"),
                nVocab = o.optInt("nVocab"),
                hasChatTemplate = o.optBoolean("hasChatTemplate", true),
                nThreads = o.optInt("nThreads"),
                pinned = o.optBoolean("pinned", false),
                threadPlan = o.optString("threadPlan"),
            )
        } catch (t: Throwable) {
            ModelFacts()
        }
    }
}

/** Raised when the conversation no longer fits in the context window. */
class ContextOverflowException(message: String) : RuntimeException(message)

/**
 * Owns one loaded GGUF and speaks the agent protocol on top of it.
 *
 * All public entry points are safe to call from any coroutine: a mutex makes
 * sure only one generation runs at a time, and [cancel] is deliberately lock
 * free so the stop button works while the model is busy.
 */
class LlamaEngine {

    private var handle: Long = 0L
    private val lock = Mutex()

    @Volatile
    var facts: ModelFacts = ModelFacts()
        private set

    @Volatile
    var modelPath: String? = null
        private set

    val isLoaded: Boolean
        get() = handle != 0L

    /** Loads a GGUF. Blocking work happens on [Dispatchers.IO]. */
    suspend fun load(
        path: String,
        nCtx: Int,
        nThreads: Int,
        nBatch: Int,
        nGpuLayers: Int = 0,
    ): ModelFacts = withContext(Dispatchers.IO) {
        lock.withLock {
            unloadLocked()
            if (!LlamaNative.loaded) {
                throw IllegalStateException(
                    "native library libsuishen_llm.so is missing for this ABI"
                )
            }
            LlamaNative.nativeBackendInit()
            val started = System.currentTimeMillis()
            val h = LlamaNative.nativeLoadModel(
                path,
                // The native side clamps against the model's trained ceiling; this
                // is only a sanity bound for a number typed in by hand.
                nCtx.coerceIn(512, 262144),
                nThreads.coerceIn(0, 16),
                nBatch.coerceIn(32, 4096),
                nGpuLayers,
            )
            require(h != 0L) { "nativeLoadModel returned a null handle" }
            handle = h
            modelPath = path
            facts = ModelFacts.parse(LlamaNative.nativeModelInfo(h))
            AppLog.i(
                "engine",
                "loaded ${path.substringAfterLast('/')} in ${System.currentTimeMillis() - started} ms" +
                    " (n_ctx=${facts.nCtx}, params=${facts.nParams})"
            )
            facts
        }
    }

    /**
     * Gives the memory back, or declines.
     *
     * This is the one entry point that does not simply wait: the callers are the
     * Models tab ("use this one instead", "delete this") and Settings, and freeing
     * the handle under a running decode is a native crash rather than a restart.
     * So when a generation holds the engine, nothing is freed and the caller is
     * told, and the swap happens at the next load instead - which is also the
     * honest moment for it, since the answer in flight belongs to the model that
     * started writing it.
     */
    fun unload(): Boolean {
        if (!lock.tryLock()) {
            AppLog.i("engine", "unload declined: a generation holds the engine")
            return false
        }
        try {
            val h = handle
            handle = 0L
            modelPath = null
            facts = ModelFacts()
            if (h != 0L) {
                LlamaNative.nativeCancel(h)
                LlamaNative.nativeFreeModel(h)
            }
        } finally {
            lock.unlock()
        }
        return true
    }

    /** As [unload] but waits its turn; for a caller that is about to load another. */
    suspend fun unloadNow(): Unit = lock.withLock {
        val h = handle
        handle = 0L
        modelPath = null
        facts = ModelFacts()
        if (h != 0L) {
            LlamaNative.nativeCancel(h)
            LlamaNative.nativeFreeModel(h)
        }
    }

    private fun unloadLocked() {
        val h = handle
        handle = 0L
        if (h != 0L) {
            LlamaNative.nativeFreeModel(h)
        }
    }

    /** Clears the KV cache and the cached prompt text. */
    fun resetContext() {
        val h = handle
        if (h != 0L) LlamaNative.nativeResetContext(h)
    }

    /** Asks the running generation to stop at the next token. */
    fun cancel() {
        val h = handle
        if (h != 0L) LlamaNative.nativeCancel(h)
    }

    /** Renders [messages] with the template the GGUF ships with. */
    fun render(messages: List<ChatMessage>, addAssistant: Boolean): String {
        val h = handle
        check(h != 0L) { "no model loaded" }
        return LlamaNative.nativeApplyTemplate(
            h,
            messages.map { it.role }.toTypedArray(),
            messages.map { it.content }.toTypedArray(),
            addAssistant,
        )
    }

    /**
     * One generation pass over [messages].
     *
     * The native layer reuses the KV cache when the rendered prompt extends the
     * previous one, so follow-up steps only pay for the new tokens.
     */
    suspend fun chat(
        messages: List<ChatMessage>,
        params: SamplingParams,
        onToken: (String) -> Unit = {},
    ): Generation = withContext(Dispatchers.Default) {
        lock.withLock {
            val h = handle
            check(h != 0L) { "no model loaded" }

            val prompt = render(messages, addAssistant = true)
            val stats = IntArray(6)
            val sink = TokenSink { piece -> onToken(piece) }
            val started = System.currentTimeMillis()
            val text = try {
                LlamaNative.nativeGenerate(
                    h, prompt, params.maxTokens, params.temperature, params.topK,
                    params.minP, params.topP, params.repeatPenalty, params.seed,
                    params.useGrammar, params.ignoreEndOfText, stats, sink,
                )
            } catch (e: IllegalStateException) {
                val message = e.message.orEmpty()
                if (message.startsWith(LlamaNative.CONTEXT_OVERFLOW)) {
                    throw ContextOverflowException(message)
                }
                throw e
            }
            Generation(
                text = text ?: "",
                tokensGenerated = stats[0],
                promptTokens = stats[1],
                cancelled = stats[2] == 1,
                elapsedMs = System.currentTimeMillis() - started,
                decodeMs = stats[3].toLong(),
                sampleMs = stats[4].toLong(),
                prefillMs = stats[5].toLong(),
            )
        }
    }
}
