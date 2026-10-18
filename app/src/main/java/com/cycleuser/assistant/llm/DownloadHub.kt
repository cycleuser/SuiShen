package com.cycleuser.assistant.llm

import android.content.Context
import com.cycleuser.assistant.util.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

/** Progress of the one download that may be running. */
data class DownloadState(
    val fileName: String,
    val bytesDone: Long,
    val bytesTotal: Long,
    val urlIndex: Int = 0,
) {
    val percent: Int
        get() = if (bytesTotal <= 0) 0 else ((bytesDone * 100) / bytesTotal).toInt().coerceIn(0, 100)
}

/**
 * Downloads a GGUF, resumably, with mirror fallback.
 *
 * Runs in its own scope so a download survives the user switching tabs, and
 * resumes from a `.part` file so a dropped connection on mobile data does not
 * cost the user a gigabyte.
 */
object DownloadHub {

    private const val TAG = "download"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val _state = MutableStateFlow<DownloadState?>(null)
    val state: StateFlow<DownloadState?> = _state.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private var job: Job? = null

    val running: Boolean
        get() = job?.isActive == true

    /** [urls] are tried in order; the first that works wins. */
    fun start(context: Context, urls: List<String>, fileName: String, onDone: (File?) -> Unit = {}) {
        if (running) {
            _message.value = "a download is already running"
            return
        }
        val dir = ModelManager.modelsDir(context)
        val target = File(dir, fileName)
        val partial = File(dir, "$fileName.part")

        job = scope.launch {
            _message.value = null
            var lastError: String? = null

            for ((index, url) in urls.withIndex()) {
                val result = attempt(url, partial, target, fileName, index)
                if (result != null) {
                    _state.value = null
                    _message.value = "downloaded ${target.name}"
                    onDone(result)
                    return@launch
                } else {
                    lastError = "download failed: $url"
                }
            }

            _state.value = null
            _message.value = lastError ?: "download failed"
            onDone(null)
        }
    }

    fun cancel() {
        job?.cancel()
        job = null
        _state.value = null
    }

    private fun attempt(
        url: String,
        partial: File,
        target: File,
        fileName: String,
        urlIndex: Int,
    ): File? {
        val already = if (partial.exists()) partial.length() else 0L
        val request = Request.Builder()
            .url(url)
            .apply { if (already > 0) header("Range", "bytes=$already-") }
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    AppLog.w(TAG, "HTTP ${response.code} for $url")
                    return null
                }
                val body = response.body ?: return null
                val isResume = response.code == 206
                val remaining = body.contentLength()
                val total = if (isResume) already + remaining else remaining
                if (!isResume && partial.exists()) partial.delete()

                body.byteStream().use { input ->
                    RandomAccessFile(partial, "rw").use { out ->
                        if (isResume) out.seek(already)
                        val buffer = ByteArray(1 shl 20)
                        var written = if (isResume) already else 0L
                        var lastEmit = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            out.write(buffer, 0, read)
                            written += read
                            val now = System.currentTimeMillis()
                            if (now - lastEmit > 250) {
                                lastEmit = now
                                _state.value = DownloadState(fileName, written, total, urlIndex)
                            }
                        }
                        _state.value = DownloadState(fileName, written, total, urlIndex)
                    }
                }

                if (target.exists()) target.delete()
                if (!partial.renameTo(target)) {
                    partial.copyTo(target, overwrite = true)
                    partial.delete()
                }
                AppLog.i(TAG, "saved ${target.absolutePath} (${humanSize(target.length())})")
                target
            }
        } catch (t: Throwable) {
            AppLog.w(TAG, "attempt on $url failed: ${t.message}")
            null
        }
    }
}
