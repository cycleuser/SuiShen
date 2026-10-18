package com.cycleuser.assistant.llm

import android.util.Log

/**
 * Thin wrapper over the llama.cpp bridge in `app/src/main/cpp/cycleuser_llm.cpp`.
 *
 * Every function maps 1:1 onto an exported `Java_...` symbol; keep the two in
 * sync. Handles are opaque pointers into native memory.
 */
object LlamaNative {

    const val TAG = "CycleUserNative"

    /** Thrown message prefix used by the native layer to signal a full context. */
    const val CONTEXT_OVERFLOW = "context_overflow"

    val loaded: Boolean
        get() = libraryLoaded

    private var libraryLoaded = false

    init {
        libraryLoaded = try {
            System.loadLibrary("cycleuser_llm")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "could not load libcycleuser_llm.so", t)
            false
        }
    }

    @JvmStatic
    external fun nativeBackendInit()

    @JvmStatic
    external fun nativeSystemInfo(): String

    @JvmStatic
    external fun nativeLoadModel(
        path: String,
        nCtx: Int,
        nThreads: Int,
        nBatch: Int,
        nGpuLayers: Int,
    ): Long

    @JvmStatic
    external fun nativeModelInfo(handle: Long): String

    @JvmStatic
    external fun nativeApplyTemplate(
        handle: Long,
        roles: Array<String>,
        contents: Array<String>,
        addAssistant: Boolean,
    ): String

    @JvmStatic
    external fun nativeGenerate(
        handle: Long,
        prompt: String,
        maxTokens: Int,
        temperature: Float,
        topK: Int,
        minP: Float,
        topP: Float,
        repeatPenalty: Float,
        seed: Int,
        useGrammar: Boolean,
        ignoreEog: Boolean,
        statsOut: IntArray,
        sink: TokenSink?,
    ): String

    @JvmStatic
    external fun nativeResetContext(handle: Long)

    @JvmStatic
    external fun nativeCancel(handle: Long)

    @JvmStatic
    external fun nativeFreeModel(handle: Long)
}
