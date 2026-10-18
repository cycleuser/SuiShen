package com.cycleuser.assistant.llm

import android.content.Context
import com.cycleuser.assistant.util.AppLog
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

/** A GGUF sitting in the app's private storage. */
data class LocalModel(
    val file: File,
    val displayName: String,
    val sizeBytes: Long,
    val bundled: Boolean,
) {
    val prettySize: String get() = humanSize(sizeBytes)
    val path: String get() = file.absolutePath
}

/** A model the user can pull down with one tap. */
data class RemoteModel(
    val id: String,
    val label: String,
    val fileName: String,
    val sizeBytes: Long,
    val note: String,
    val urls: List<String>,
) {
    val prettySize: String get() = humanSize(sizeBytes)
}

/**
 * A model that hears or sees, which always travels as a pair.
 *
 * The GGUF alone cannot process audio or pixels: the encoder in the mmproj turns
 * them into tokens first. Sizes are real byte counts, and [installed] compares
 * lengths so a half-finished download is not mistaken for a usable model.
 */
data class SenseModel(
    val id: String,
    /** Whether this pair is for the microphone or for the camera. */
    val slot: SenseEngine.Slot,
    val label: String,
    val note: String,
    val modelFileName: String,
    val mmprojFileName: String,
    val modelBytes: Long,
    val mmprojBytes: Long,
    val modelUrls: List<String>,
    val mmprojUrls: List<String>,
    /** Forced start of the assistant turn, empty when the model transcribes unprompted. */
    val assistantPrefix: String = "",
    /**
     * 0 = apply the GGUF's template through llama.cpp's C API.
     * 1 = write Gemma 4's turn format by hand, without the thinking tag.
     */
    val promptFormat: Int = 0,
) {
    val neededBytes: Long get() = modelBytes + mmprojBytes
    val prettySize: String get() = humanSize(neededBytes)

    fun modelFile(context: android.content.Context): java.io.File =
        java.io.File(ModelManager.modelsDir(context), modelFileName)

    fun mmprojFile(context: android.content.Context): java.io.File =
        java.io.File(ModelManager.modelsDir(context), mmprojFileName)

    fun installed(context: android.content.Context): Boolean {
        val model = modelFile(context)
        val mmproj = mmprojFile(context)
        return model.isFile && model.length() == modelBytes &&
            mmproj.isFile && mmproj.length() == mmprojBytes
    }
}

fun humanSize(bytes: Long): String = when {
    bytes >= 1_000_000_000 -> String.format(Locale.US, "%.2f GB", bytes / 1_000_000_000.0)
    bytes >= 1_000_000 -> String.format(Locale.US, "%.0f MB", bytes / 1_000_000.0)
    bytes >= 1000 -> String.format(Locale.US, "%.0f KB", bytes / 1000.0)
    else -> "$bytes B"
}

/**
 * Where models come from and where they live.
 *
 * Two entry points: the curated catalogue (all URLs checked, so a one-tap
 * download cannot 404), and free-form links so any GGUF the user finds on
 * Hugging Face or ModelScope works too.
 */
object ModelManager {

    private const val TAG = "models"
    private const val BUNDLED_DIR = "models"
    private const val HF_MIRROR = "https://hf-mirror.com"
    private const val HF = "https://huggingface.co"
    private const val MODELSCOPE_API = "https://modelscope.cn/api/v1/models"

    /** The model that ships inside the APK, if the build bundled one. */
    const val BUNDLED_ASSET = "models/LFM2.5-350M-Q4_K_M.gguf"
    const val BUNDLED_FILE_NAME = "LFM2.5-350M-Q4_K_M.gguf"

    fun modelsDir(context: Context): File =
        File(context.filesDir, BUNDLED_DIR).apply { mkdirs() }

    fun listLocal(context: Context): List<LocalModel> {
        val dir = modelsDir(context)
        return (dir.listFiles { f -> f.isFile && f.name.endsWith(".gguf", true) } ?: emptyArray())
            // Encoders and vocoders live next to the model they belong to, but
            // they are not chat models: loading one as the agent's brain fails.
            .filterNot { it.name.startsWith("mmproj", true) }
            .filterNot { it.name.startsWith("tokenizer", true) }
            .filterNot { it.name.startsWith("vocoder", true) }
            .filterNot { it.name.startsWith("audiodecoder", true) }
            .filterNot { it.name.startsWith("mtp", true) }
            .map { file ->
                LocalModel(
                    file = file,
                    displayName = file.name.removeSuffix(".gguf"),
                    sizeBytes = file.length(),
                    bundled = file.name.equals(BUNDLED_FILE_NAME, true),
                )
            }
            .sortedByDescending { it.sizeBytes }
    }

    fun delete(model: LocalModel): Boolean = runCatching {
        model.file.delete()
    }.getOrDefault(false)

    /** Copies the GGUF out of the APK on first launch; returns its path. */
    fun hasBundledAsset(context: Context): Boolean = runCatching {
        context.assets.open(BUNDLED_ASSET).close()
        true
    }.getOrDefault(false)

    suspend fun provisionBundled(
        context: Context,
        onProgress: (Long, Long) -> Unit,
    ): String? {
        val target = File(modelsDir(context), BUNDLED_FILE_NAME)
        if (target.exists() && target.length() > 0) {
            return target.absolutePath
        }
        if (!hasBundledAsset(context)) return null

        val temp = File(modelsDir(context), "$BUNDLED_FILE_NAME.part")
        return try {
            context.assets.open(BUNDLED_ASSET).use { input ->
                val total = runCatching { input.available().toLong() }.getOrDefault(0L)
                FileOutputStream(temp).use { output ->
                    val buffer = ByteArray(1 shl 20)
                    var copied = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        copied += read
                        if (copied % (8L * 1024 * 1024) < buffer.size) {
                            onProgress(copied, total)
                        }
                    }
                }
            }
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            AppLog.i(TAG, "bundled model unpacked to ${target.absolutePath}")
            target.absolutePath
        } catch (t: Throwable) {
            AppLog.e(TAG, "could not unpack the bundled model", t)
            temp.delete()
            null
        }
    }

    /**
     * The catalogue. Every entry was verified to resolve to a real file; sizes are
     * the real byte counts so the progress bar is honest.
     */
    fun catalog(): List<RemoteModel> = listOf(
        RemoteModel(
            id = "lfm25-350m-q4km",
            label = "LFM2.5 350M (Q4_K_M)",
            fileName = BUNDLED_FILE_NAME,
            sizeBytes = 229_312_224,
            note = "Tiny and quick. Good for simple commands, forgets long instructions.",
            urls = listOf("$HF_MIRROR/LiquidAI/LFM2.5-350M-GGUF/resolve/main/$BUNDLED_FILE_NAME"),
        ),
        RemoteModel(
            id = "qwen35-0.8b-q4km",
            label = "Qwen3.5 0.8B (Q4_K_M)",
            fileName = "Qwen3.5-0.8B-Q4_K_M.gguf",
            sizeBytes = 532_517_120,
            note = "Recommended. Newest small model here, still under a gigabyte of RAM.",
            urls = listOf(
                "$MODELSCOPE_API/unsloth/Qwen3.5-0.8B-GGUF/repo?Revision=master" +
                    "&FilePath=Qwen3.5-0.8B-Q4_K_M.gguf",
                "$HF_MIRROR/unsloth/Qwen3.5-0.8B-GGUF/resolve/main/Qwen3.5-0.8B-Q4_K_M.gguf",
            ),
        ),
        RemoteModel(
            id = "lfm25-1.2b-instruct-q4km",
            label = "LFM2.5 1.2B Instruct (Q4_K_M)",
            fileName = "LFM2.5-1.2B-Instruct-Q4_K_M.gguf",
            sizeBytes = 730_895_584,
            note = "Alternative. Fast decoder architecture; short instructions suit it best.",
            urls = listOf(
                "$MODELSCOPE_API/unsloth/LFM2.5-1.2B-Instruct-GGUF/repo?Revision=master" +
                    "&FilePath=LFM2.5-1.2B-Instruct-Q4_K_M.gguf",
                "$HF_MIRROR/LiquidAI/LFM2.5-1.2B-Instruct-GGUF/resolve/main/LFM2.5-1.2B-Instruct-Q4_K_M.gguf",
            ),
        ),
        RemoteModel(
            id = "qwen35-2b-iq4xs",
            label = "Qwen3.5 2B (IQ4_XS)",
            fileName = "Qwen3.5-2B-IQ4_XS.gguf",
            sizeBytes = 1_172_996_352,
            note = "Smarter, slower. Wants ~2 GB free RAM and a patient finger.",
            urls = listOf(
                "$MODELSCOPE_API/unsloth/Qwen3.5-2B-GGUF/repo?Revision=master" +
                    "&FilePath=Qwen3.5-2B-IQ4_XS.gguf",
                "$HF_MIRROR/unsloth/Qwen3.5-2B-GGUF/resolve/main/Qwen3.5-2B-IQ4_XS.gguf",
            ),
        ),
        RemoteModel(
            id = "qwen35-4b-iq4xs",
            label = "Qwen3.5 4B (IQ4_XS)",
            fileName = "Qwen3.5-4B-IQ4_XS.gguf",
            sizeBytes = 2_477_053_088,
            note = "Only for phones with 8 GB RAM or more. Slow per token, best answers.",
            urls = listOf(
                "$MODELSCOPE_API/unsloth/Qwen3.5-4B-GGUF/repo?Revision=master" +
                    "&FilePath=Qwen3.5-4B-IQ4_XS.gguf",
                "$HF_MIRROR/unsloth/Qwen3.5-4B-GGUF/resolve/main/Qwen3.5-4B-IQ4_XS.gguf",
            ),
        ),
    )

    /**
     * Models that hear or see.
     *
     * Each one is a pair: the GGUF with the language model and the mmproj with the
     * encoder that turns samples or pixels into tokens. Neither file is usable on
     * its own, which is why they are downloaded together and selected together.
     *
     * These are deliberately not in [catalog]: they cannot hold a conversation, so
     * offering them as the agent's brain would be a trap.
     */
    fun senseCatalog(): List<SenseModel> = listOf(
        SenseModel(
            id = "gemma4-e2b-ears",
            slot = SenseEngine.Slot.EARS,
            label = "Gemma 4 E2B — ears (Chinese and English)",
            note = "Released April 2026. Hears Chinese and writes a correct " +
                "transcript; measured 4 s to encode a 5 s sentence on a laptop. Its " +
                "chat template is not one llama.cpp's C API knows, so the app writes " +
                "Gemma's turn format itself and leaves out the thinking tag.",
            modelFileName = "gemma-4-E2B-it-Q4_0.gguf",
            mmprojFileName = "mmproj-gemma-4-E2B-it-Q8_0.gguf",
            modelBytes = 2_841_481_184,
            mmprojBytes = 557_368_064,
            modelUrls = listOf(
                "$MODELSCOPE_API/ggml-org/gemma-4-e2b-it-GGUF/repo?Revision=master" +
                    "&FilePath=gemma-4-E2B-it-Q4_0.gguf",
                "$HF_MIRROR/ggml-org/gemma-4-e2b-it-GGUF/resolve/main/gemma-4-E2B-it-Q4_0.gguf",
            ),
            mmprojUrls = listOf(
                "$MODELSCOPE_API/ggml-org/gemma-4-e2b-it-GGUF/repo?Revision=master" +
                    "&FilePath=mmproj-gemma-4-E2B-it-Q8_0.gguf",
                "$HF_MIRROR/ggml-org/gemma-4-e2b-it-GGUF/resolve/main/mmproj-gemma-4-E2B-it-Q8_0.gguf",
            ),
            promptFormat = 1,
            assistantPrefix = "转写：",
        ),
        SenseModel(
            id = "lfm25-audio-1.5b-ears",
            slot = SenseEngine.Slot.EARS,
            label = "LFM2.5-Audio 1.5B — ears (English only)",
            note = "Under a gigabyte and very quick: 2.4 s for a whole sentence on a " +
                "laptop. English comes out word for word; Chinese audio is written as " +
                "pinyin, so this is the English-only choice.",
            modelFileName = "LFM2.5-Audio-1.5B-Q4_0.gguf",
            mmprojFileName = "mmproj-LFM2.5-Audio-1.5B-Q4_0.gguf",
            modelBytes = 695_750_880,
            mmprojBytes = 219_511_136,
            modelUrls = listOf(
                "$MODELSCOPE_API/LiquidAI/LFM2.5-Audio-1.5B-GGUF/repo?Revision=master" +
                    "&FilePath=LFM2.5-Audio-1.5B-Q4_0.gguf",
                "$HF_MIRROR/LiquidAI/LFM2.5-Audio-1.5B-GGUF/resolve/main/LFM2.5-Audio-1.5B-Q4_0.gguf",
            ),
            mmprojUrls = listOf(
                "$MODELSCOPE_API/LiquidAI/LFM2.5-Audio-1.5B-GGUF/repo?Revision=master" +
                    "&FilePath=mmproj-LFM2.5-Audio-1.5B-Q4_0.gguf",
                "$HF_MIRROR/LiquidAI/LFM2.5-Audio-1.5B-GGUF/resolve/main/mmproj-LFM2.5-Audio-1.5B-Q4_0.gguf",
            ),
        ),
        SenseModel(
            id = "qwen35-08b-eyes",
            slot = SenseEngine.Slot.EYES,
            label = "Qwen3.5 0.8B — eyes (vision)",
            note = "The model you already run, plus a 205 MB vision encoder. Reads " +
                "Chinese screenshots correctly. Measured on this phone: 42 s to encode " +
                "one screenshot, so it is for occasional looks, not for watching.",
            modelFileName = "Qwen3.5-0.8B-Q4_K_M.gguf",
            mmprojFileName = "mmproj-Qwen3.5-0.8B-F16.gguf",
            modelBytes = 532_517_120,
            mmprojBytes = 204_987_232,
            modelUrls = listOf(
                "$MODELSCOPE_API/unsloth/Qwen3.5-0.8B-GGUF/repo?Revision=master" +
                    "&FilePath=Qwen3.5-0.8B-Q4_K_M.gguf",
                "$HF_MIRROR/unsloth/Qwen3.5-0.8B-GGUF/resolve/main/Qwen3.5-0.8B-Q4_K_M.gguf",
            ),
            mmprojUrls = listOf(
                "$MODELSCOPE_API/unsloth/Qwen3.5-0.8B-GGUF/repo?Revision=master" +
                    "&FilePath=mmproj-F16.gguf",
                "$HF_MIRROR/unsloth/Qwen3.5-0.8B-GGUF/resolve/main/mmproj-F16.gguf",
            ),
        ),
    )

    /**
     * Turns what a user is likely to paste into direct download URLs.
     *
     * Handles: a plain .gguf link, a Hugging Face blob page, a ModelScope file
     * page, and the `owner/repo/file.gguf` shorthand. Returns null when the input
     * cannot be understood, which the UI turns into a hint instead of a failure.
     */
    fun resolveDownloadUrls(input: String): List<String>? {
        val text = input.trim()
        if (text.isEmpty()) return null

        if (text.endsWith(".gguf", true) && text.startsWith("http")) {
            return listOf(text)
        }

        if (text.contains("huggingface.co") || text.contains("hf-mirror.com")) {
            val parts = text.substringAfter("://").split('/').filter { it.isNotBlank() }
            // host / owner / repo / blob|resolve / rev / ...path
            val owner = parts.getOrNull(1) ?: return null
            val repo = parts.getOrNull(2) ?: return null
            val marker = parts.indexOfFirst { it == "blob" || it == "resolve" || it == "raw" }
            if (marker < 0) {
                return listOf("$HF_MIRROR/$owner/$repo", "$HF/$owner/$repo")
            }
            val rev = parts.getOrNull(marker + 1) ?: "main"
            val file = parts.drop(marker + 2).joinToString("/")
            if (file.isEmpty()) return null
            return listOf(
                "$HF_MIRROR/$owner/$repo/resolve/$rev/$file",
                "$HF/$owner/$repo/resolve/$rev/$file",
            )
        }

        if (text.contains("modelscope.cn")) {
            val parts = text.substringAfter("://").split('/').filter { it.isNotBlank() }
            val owner = parts.getOrNull(1) ?: return null
            val repo = parts.getOrNull(2) ?: return null
            val file = parts.drop(4).joinToString("/")  // after .../models/<owner>/<repo>
            if (file.isEmpty()) return null
            return listOf("$MODELSCOPE_API/$owner/$repo/repo?Revision=master&FilePath=$file")
        }

        // shorthand: owner/repo/file.gguf
        val parts = text.split('/').filter { it.isNotBlank() }
        if (parts.size >= 3 && parts.last().endsWith(".gguf", true)) {
            val owner = parts[0]
            val repo = parts[1]
            val file = parts.drop(2).joinToString("/")
            return listOf(
                "$HF_MIRROR/$owner/$repo/resolve/main/$file",
                "$MODELSCOPE_API/$owner/$repo/repo?Revision=master&FilePath=$file",
            )
        }
        return null
    }

    fun fileNameFor(url: String, fallback: String? = null): String {
        val cleaned = url.substringBefore('?').trimEnd('/')
        val name = cleaned.substringAfterLast('/')
        return if (name.endsWith(".gguf", true)) name else (fallback ?: "model-${System.currentTimeMillis()}.gguf")
    }
}
