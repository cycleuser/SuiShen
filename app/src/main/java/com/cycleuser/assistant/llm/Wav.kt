package com.cycleuser.assistant.llm

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The smallest possible WAV reader.
 *
 * The self-test needs a way to get real audio into the encoder without a
 * microphone, and a 16-bit PCM WAV is what every tool on a desktop can write.
 * Compressed formats are deliberately not supported: decoding those belongs to
 * MediaCodec, and this file exists for verification, not for importing music.
 */
object Wav {

    data class Clip(val samples: FloatArray, val sampleRate: Int, val channels: Int) {
        val seconds: Float get() = samples.size.toFloat() / (sampleRate * channels)
    }

    fun read(file: File): Clip {
        val bytes = file.readBytes()
        require(bytes.size > 44) { "file is too short to be a wav" }
        require(String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF") { "not a RIFF file" }
        require(String(bytes, 8, 4, Charsets.US_ASCII) == "WAVE") { "not a WAVE file" }

        var at = 12
        var channels = 1
        var rate = 16000
        var bits = 16
        var dataAt = -1
        var dataSize = 0

        while (at + 8 <= bytes.size) {
            val id = String(bytes, at, 4, Charsets.US_ASCII)
            val size = ByteBuffer.wrap(bytes, at + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            val body = at + 8
            when (id) {
                "fmt " -> {
                    // format(2) channels(2) rate(4) byteRate(4) blockAlign(2) bits(2)
                    val fmt = ByteBuffer.wrap(bytes, body, 16).order(ByteOrder.LITTLE_ENDIAN)
                    val format = fmt.short.toInt()
                    require(format == 1) { "wav is not uncompressed PCM (format tag $format)" }
                    channels = fmt.short.toInt().coerceAtLeast(1)
                    rate = fmt.int
                    fmt.int    // byte rate, derived from the three fields above
                    fmt.short  // block align
                    bits = fmt.short.toInt()
                }
                "data" -> {
                    dataAt = body
                    dataSize = size.coerceAtMost(bytes.size - body)
                }
            }
            if (dataAt >= 0) break
            at = body + size + (size and 1)  // chunks are padded to an even size
        }
        require(dataAt >= 0) { "wav has no data chunk" }
        require(bits == 16) { "only 16-bit PCM is supported, this file is $bits-bit" }

        val frames = dataSize / 2 / channels
        val buffer = ByteBuffer.wrap(bytes, dataAt, dataSize).order(ByteOrder.LITTLE_ENDIAN)
        val out = FloatArray(frames)
        for (i in 0 until frames) {
            var sum = 0f
            for (c in 0 until channels) {
                sum += buffer.short / 32768f
            }
            out[i] = sum / channels
        }
        return Clip(out, rate, 1)
    }
}
