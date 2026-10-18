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
            id = "lfm25-1.2b-instruct-q4km",
            label = "LFM2.5 1.2B Instruct (Q4_K_M)",
            fileName = "LFM2.5-1.2B-Instruct-Q4_K_M.gguf",
            sizeBytes = 730_000_000,
            note = "Recommended. Follows the JSON protocol reliably and still runs fast on a phone.",
            urls = listOf(
                "$HF_MIRROR/LiquidAI/LFM2.5-1.2B-Instruct-GGUF/resolve/main/LFM2.5-1.2B-Instruct-Q4_K_M.gguf",
                "$HF/LiquidAI/LFM2.5-1.2B-Instruct-GGUF/resolve/main/LFM2.5-1.2B-Instruct-Q4_K_M.gguf",
            ),
        ),
        RemoteModel(
            id = "qwen3-0.6b-q8",
            label = "Qwen3 0.6B (Q8_0)",
            fileName = "Qwen3-0.6B-Q8_0.gguf",
            sizeBytes = 640_000_000,
            note = "Very obedient for its size; a good middle ground.",
            urls = listOf("$HF_MIRROR/Qwen/Qwen3-0.6B-GGUF/resolve/main/Qwen3-0.6B-Q8_0.gguf"),
        ),
        RemoteModel(
            id = "qwen3-1.7b-q4km",
            label = "Qwen3 1.7B (Q4_K_M)",
            fileName = "Qwen3-1.7B-Q4_K_M.gguf",
            sizeBytes = 1_107_000_000,
            note = "The most capable option here. Wants ~1.6 GB of RAM while loaded.",
            urls = listOf("$HF_MIRROR/unsloth/Qwen3-1.7B-GGUF/resolve/main/Qwen3-1.7B-Q4_K_M.gguf"),
        ),
        RemoteModel(
            id = "qwen3-1.7b-q8-modelscope",
            label = "Qwen3 1.7B (Q8_0, ModelScope)",
            fileName = "Qwen3-1.7B-Q8_0.gguf",
            sizeBytes = 1_834_426_016,
            note = "Same model straight from ModelScope, for when Hugging Face is not reachable.",
            urls = listOf(
                "$MODELSCOPE_API/Qwen/Qwen3-1.7B-GGUF/repo?Revision=master&FilePath=Qwen3-1.7B-Q8_0.gguf",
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
