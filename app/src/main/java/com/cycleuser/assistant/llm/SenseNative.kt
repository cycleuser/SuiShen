package com.cycleuser.assistant.llm

/**
 * JNI surface for the sensory model: the one that hears audio and looks at
 * pictures.
 *
 * Separate from [LlamaNative] on purpose. The agent's model is loaded for a whole
 * session and keeps its KV cache; this one is loaded when the user presses the
 * microphone or attaches a picture, does one turn, and goes away. Two handles,
 * two lifecycles, no shared state.
 */
object SenseNative {

    init {
        System.loadLibrary("cycleuser_llm")
    }

    /**
     * Loads [modelPath] plus the encoder in [mmprojPath].
     *
     * Both files are required: the GGUF holds the language model, the mmproj
     * holds the audio or vision tower that turns samples into tokens. Returns 0
     * on failure, after throwing.
     */
    @JvmStatic
    external fun nativeSenseLoad(
        modelPath: String,
        mmprojPath: String,
        ctxSize: Int,
        nBatch: Int,
        threads: Int,
    ): Long

    /** `{"audio":true,"vision":false,"rate":16000,"marker":"<__media__>"}` */
    @JvmStatic
    external fun nativeSenseInfo(handle: Long): String

    /**
     * One turn through the encoder.
     *
     * Pass either [pcm] (float samples, [-1, 1], resampled to the encoder's rate
     * inside) or [rgb] (width * height * 3 bytes). [instruction] is what the
     * model is asked to do with the media. [statsOut] receives
     * `{promptTokens, generatedTokens, encodeMs, decodeMs}`.
     */
    @JvmStatic
    external fun nativeSenseRun(
        handle: Long,
        pcm: FloatArray?,
        pcmRate: Int,
        rgb: ByteArray?,
        rgbWidth: Int,
        rgbHeight: Int,
        system: String?,
        instruction: String,
        assistantPrefix: String?,
        promptFormat: Int,
        maxTokens: Int,
        statsOut: IntArray?,
    ): String

    @JvmStatic
    external fun nativeSenseCancel(handle: Long)

    @JvmStatic
    external fun nativeSenseFree(handle: Long)
}
