package com.cycleuser.suishen.util

import android.content.Context

/**
 * All persisted settings, in one flat place.
 *
 * Deliberately plain getters instead of a preference delegate: the agent reads
 * several of these per step, and a data store round trip there would be silly.
 */
class Prefs(context: Context) {

    private val sp = context.applicationContext
        .getSharedPreferences("cycleuser", Context.MODE_PRIVATE)

    var modelPath: String?
        get() = sp.getString(KEY_MODEL, null)
        set(value) = sp.edit().putString(KEY_MODEL, value).apply()

    /*
     * Two pairs, not one: hearing and seeing are different models with different
     * encoders, and a phone-sized model that does both well does not exist yet.
     *
     * Each pair is (weights, encoder) because neither file is usable alone: the
     * GGUF holds the language model, the mmproj holds the audio or vision tower.
     */

    var earsModelPath: String?
        get() = sp.getString(KEY_EARS_MODEL, null)
        set(value) = sp.edit().putString(KEY_EARS_MODEL, value).apply()

    var earsMmprojPath: String?
        get() = sp.getString(KEY_EARS_MMPROJ, null)
        set(value) = sp.edit().putString(KEY_EARS_MMPROJ, value).apply()

    var eyesModelPath: String?
        get() = sp.getString(KEY_EYES_MODEL, null)
        set(value) = sp.edit().putString(KEY_EYES_MODEL, value).apply()

    var eyesMmprojPath: String?
        get() = sp.getString(KEY_EYES_MMPROJ, null)
        set(value) = sp.edit().putString(KEY_EYES_MMPROJ, value).apply()

    /** True when a pair can really be loaded: paths set AND both files on disk.
     *  Checking paths alone let a deleted or never-finished encoder through the
     *  gate, and the camera tap died three screens later with a raw exception. */
    val hasEars: Boolean
        get() = pairPresent(earsModelPath, earsMmprojPath)

    /** True when some model on this phone can be asked to look. */
    val hasEyes: Boolean
        get() = pairPresent(eyesModelPath, eyesMmprojPath)

    private fun pairPresent(model: String?, mmproj: String?): Boolean =
        model != null && mmproj != null &&
            java.io.File(model).isFile && java.io.File(mmproj).isFile

    /** Context window handed to llama.cpp. */
    var nCtx: Int
        get() = sp.getInt(KEY_CTX, 32768)
        set(value) = sp.edit().putInt(KEY_CTX, value).apply()

    /** The app's own night mode: 0 follow the system, 1 light, 2 dark. */
    var appNightMode: Int
        get() = sp.getInt(KEY_APP_NIGHT, 0)
        set(value) = sp.edit().putInt(KEY_APP_NIGHT, value).apply()

    /**
     * Inference threads. 0 means "decide from the cpus this process may use".
     *
     * The picking has to happen in native code, because the number of usable
     * cores changes with the app's cpu set: Android confines an app that is not
     * on screen to the little cluster, and asking for more threads than that
     * cpuset has cores makes ggml's workers fight each other for the cpu.
     */
    var nThreads: Int
        get() = sp.getInt(KEY_THREADS, 0)
        set(value) = sp.edit().putInt(KEY_THREADS, value).apply()

    var nBatch: Int
        get() = sp.getInt(KEY_BATCH, 256)
        set(value) = sp.edit().putInt(KEY_BATCH, value).apply()

    var temperature: Float
        get() = sp.getFloat(KEY_TEMP, 0.7f)
        set(value) = sp.edit().putFloat(KEY_TEMP, value).apply()

    var topK: Int
        get() = sp.getInt(KEY_TOP_K, 40)
        set(value) = sp.edit().putInt(KEY_TOP_K, value).apply()

    var minP: Float
        get() = sp.getFloat(KEY_MIN_P, 0.05f)
        set(value) = sp.edit().putFloat(KEY_MIN_P, value).apply()

    var topP: Float
        get() = sp.getFloat(KEY_TOP_P, 0.95f)
        set(value) = sp.edit().putFloat(KEY_TOP_P, value).apply()

    var repeatPenalty: Float
        get() = sp.getFloat(KEY_REPEAT, 1.05f)
        set(value) = sp.edit().putFloat(KEY_REPEAT, value).apply()

    var maxSteps: Int
        get() = sp.getInt(KEY_MAX_STEPS, 8)
        set(value) = sp.edit().putInt(KEY_MAX_STEPS, value).apply()

    var maxTokensPerStep: Int
        get() = sp.getInt(KEY_MAX_TOKENS, 320)
        set(value) = sp.edit().putInt(KEY_MAX_TOKENS, value).apply()

    var useGrammar: Boolean
        get() = sp.getBoolean(KEY_GRAMMAR, true)
        set(value) = sp.edit().putBoolean(KEY_GRAMMAR, value).apply()

    var systemPromptExtra: String
        get() = sp.getString(KEY_SYSTEM_PROMPT, "") ?: ""
        set(value) = sp.edit().putString(KEY_SYSTEM_PROMPT, value).apply()

    var speakReplies: Boolean
        get() = sp.getBoolean(KEY_TTS, false)
        set(value) = sp.edit().putBoolean(KEY_TTS, value).apply()

    /** Ask before the agent places a call or sends an SMS. */
    var confirmRisky: Boolean
        get() = sp.getBoolean(KEY_CONFIRM, true)
        set(value) = sp.edit().putBoolean(KEY_CONFIRM, value).apply()

    var allowCommTools: Boolean
        get() = sp.getBoolean(KEY_COMM, true)
        set(value) = sp.edit().putBoolean(KEY_COMM, value).apply()

    var overlayEnabled: Boolean
        get() = sp.getBoolean(KEY_OVERLAY, false)
        set(value) = sp.edit().putBoolean(KEY_OVERLAY, value).apply()

    /**
     * Keep the assistant service (and the loaded model) alive after the screen
     * goes off. On by default: without it Android moves the process into the
     * little-cluster cpu set as soon as the app is not on screen, which is both
     * a factor of ten in tokens per second and a chance of the model being
     * evicted mid-answer.
     */
    var keepServiceRunning: Boolean
        get() = sp.getBoolean(KEY_SERVICE, true)
        set(value) = sp.edit().putBoolean(KEY_SERVICE, value).apply()

    var showToolCalls: Boolean
        get() = sp.getBoolean(KEY_SHOW_TOOLS, true)
        set(value) = sp.edit().putBoolean(KEY_SHOW_TOOLS, value).apply()

    var verboseLog: Boolean
        get() = sp.getBoolean(KEY_VERBOSE, false)
        set(value) {
            sp.edit().putBoolean(KEY_VERBOSE, value).apply()
            AppLog.setVerbose(value)
        }

    fun resetModelDefaults() {
        sp.edit()
            .remove(KEY_CTX).remove(KEY_THREADS).remove(KEY_BATCH)
            .remove(KEY_TEMP).remove(KEY_TOP_K).remove(KEY_MIN_P).remove(KEY_TOP_P)
            .remove(KEY_REPEAT).remove(KEY_MAX_STEPS).remove(KEY_MAX_TOKENS)
            .remove(KEY_GRAMMAR).remove(KEY_SYSTEM_PROMPT)
            .apply()
    }

    companion object {
        private const val KEY_MODEL = "model_path"
        private const val KEY_EARS_MODEL = "ears_model_path"
        private const val KEY_EARS_MMPROJ = "ears_mmproj_path"
        private const val KEY_EYES_MODEL = "eyes_model_path"
        private const val KEY_EYES_MMPROJ = "eyes_mmproj_path"
        private const val KEY_CTX = "n_ctx"
        private const val KEY_THREADS = "n_threads"
        private const val KEY_BATCH = "n_batch"
        private const val KEY_TEMP = "temperature"
        private const val KEY_TOP_K = "top_k"
        private const val KEY_MIN_P = "min_p"
        private const val KEY_TOP_P = "top_p"
        private const val KEY_REPEAT = "repeat_penalty"
        private const val KEY_MAX_STEPS = "max_steps"
        private const val KEY_MAX_TOKENS = "max_tokens_per_step"
        private const val KEY_GRAMMAR = "use_grammar"
        private const val KEY_SYSTEM_PROMPT = "system_prompt"
        private const val KEY_TTS = "tts"
        private const val KEY_CONFIRM = "confirm_risky"
        private const val KEY_COMM = "allow_comm"
        private const val KEY_OVERLAY = "overlay"
        private const val KEY_SERVICE = "keep_service"
        private const val KEY_SHOW_TOOLS = "show_tools"
        private const val KEY_VERBOSE = "verbose_log"
        private const val KEY_APP_NIGHT = "app_night"

        /**
         * Kept for the settings screen ("cores - 2, clamped") but no longer the
         * default: the engine works out the count from the cpus it may use.
         */
        fun defaultThreads(): Int =
            (Runtime.getRuntime().availableProcessors() - 2).coerceIn(2, 6)
    }
}
