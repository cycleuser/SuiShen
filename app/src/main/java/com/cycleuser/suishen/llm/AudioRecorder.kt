package com.cycleuser.suishen.llm

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.cycleuser.suishen.util.AppLog
import kotlin.math.abs

/**
 * Records mono PCM straight into floats for the sensory model.
 *
 * This exists so the microphone button does not go through
 * `RecognizerIntent`: that hands the audio to whichever speech app the phone
 * has, which may well send it to a server. Here the samples end up in memory,
 * go to the encoder, and stop there.
 *
 * 16 kHz mono is what every audio encoder in llama.cpp expects and it is also
 * what a phone microphone can resample to without artefacts. Nothing is written
 * to disk: one utterance, kept in RAM, dropped when the transcription returns.
 */
class AudioRecorder(private val sampleRate: Int = 16000) {

    private companion object {
        const val TAG = "audio"
        /** Long enough for a paragraph, short enough to not eat the context. */
        const val MAX_SECONDS = 60
    }

    private var record: AudioRecord? = null
    private var thread: Thread? = null

    @Volatile
    private var running = false

    @Volatile
    private var level = 0f

    /** Invoked from the audio thread when [MAX_SECONDS] was reached; the engine
     *  thread has stopped reading, so the recording really is over and the UI
     *  should hand it to the transcription instead of showing a stuck timer. */
    var capReached: (() -> Unit)? = null

    private var samples = ShortArray(sampleRate * 4)
    private var count = 0

    val isRecording: Boolean get() = running

    /** 0..1, for the little pulse on the button. Cheap enough to poll per frame. */
    fun amplitude(): Float = level

    val recordedSeconds: Float get() = count.toFloat() / sampleRate

    /** Total samples captured so far, for live-chunk asks. */
    val totalSamples: Int get() = count

    /**
     * Copy of the samples appended after [sinceSamples], as floats in [-1, 1].
     *
     * This is how the listening card shows what is being heard while the
     * recording is still going: the UI asks for the tail every few seconds and
     * transcribes just that slice. Guarded by the same monitor as [append], so
     * a growing array cannot be copied mid-flip.
     */
    @Synchronized
    fun samplesSince(sinceSamples: Int): FloatArray {
        val from = sinceSamples.coerceIn(0, count)
        val n = count - from
        if (n <= 0) return FloatArray(0)
        val out = FloatArray(n)
        for (i in 0 until n) out[i] = samples[from + i] / 32768f
        return out
    }

    /** True when the phone lets us record at all. */
    fun canRecord(): Boolean = runCatching {
        AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ) > 0
    }.getOrDefault(false)

    /**
     * Starts capturing. Returns false when the microphone is unavailable or the
     * caller lacks the permission, which the UI turns into a hint.
     */
    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (running) return true
        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) {
            AppLog.w(TAG, "no usable buffer size for $sampleRate Hz")
            return false
        }
        val recorder = runCatching {
            AudioRecord(
                // VOICE_RECOGNITION turns off the Android noise suppressor that
                // otherwise eats the first syllable of every sentence.
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuffer * 2,
            )
        }.getOrNull()
        if (recorder == null || recorder.state != AudioRecord.STATE_INITIALIZED) {
            AppLog.w(TAG, "AudioRecord did not initialise")
            recorder?.release()
            return false
        }

        samples = ShortArray(sampleRate * 4)
        count = 0
        level = 0f
        running = true
        record = recorder

        recorder.startRecording()
        thread = Thread({ pump(recorder, minBuffer) }, "cycleuser-audio").apply {
            isDaemon = true
            start()
        }
        AppLog.i(TAG, "recording at $sampleRate Hz")
        return true
    }

    private fun pump(recorder: AudioRecord, minBuffer: Int) {
        val chunk = ShortArray((sampleRate / 20).coerceAtLeast(minBuffer / 2))
        while (running) {
            val read = recorder.read(chunk, 0, chunk.size)
            if (read <= 0) {
                if (read < 0) {
                    AppLog.w(TAG, "read failed: $read")
                    break
                }
                continue
            }
            append(chunk, read)
            // Peak of this chunk, eased so the meter does not flicker.
            var peak = 0
            for (i in 0 until read) {
                val v = abs(chunk[i].toInt())
                if (v > peak) peak = v
            }
            val normalised = (peak / 32768f).coerceIn(0f, 1f)
            level = level * 0.6f + normalised * 0.4f
            if (count >= sampleRate * MAX_SECONDS) {
                AppLog.i(TAG, "hit the $MAX_SECONDS s limit")
                capReached?.invoke()
                break
            }
        }
    }

    @Synchronized
    private fun append(chunk: ShortArray, read: Int) {
        if (count + read > samples.size) {
            var size = samples.size
            while (size < count + read) size *= 2
            samples = samples.copyOf(size)
        }
        System.arraycopy(chunk, 0, samples, count, read)
        count += read
    }

    /**
     * Stops and returns everything as floats in [-1, 1].
     *
     * Empty when the user said nothing: the caller treats that as "nothing to
     * transcribe" rather than sending silence to a 3 B model.
     */
    fun stop(): FloatArray {
        running = false
        thread?.join(500)
        thread = null
        record?.let { recorder ->
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
        }
        record = null
        level = 0f

        val n = count
        count = 0
        if (n <= 0) return FloatArray(0)

        // Drop the near-silent recording before it reaches the encoder. A peak
        // under -46 dBFS is room noise, not speech.
        var peak = 0
        for (i in 0 until n) {
            val v = abs(samples[i].toInt())
            if (v > peak) peak = v
        }
        if (peak < 160) {
            AppLog.i(TAG, "recording is silence (peak $peak)")
            return FloatArray(0)
        }

        val out = FloatArray(n)
        for (i in 0 until n) {
            out[i] = samples[i] / 32768f
        }
        AppLog.i(TAG, "captured ${n / sampleRate.toFloat()}s, peak $peak")
        return out
    }

    fun cancel() {
        running = false
        thread?.join(300)
        thread = null
        record?.let { recorder ->
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
        }
        record = null
        count = 0
        level = 0f
    }
}
