package com.cycleuser.assistant.util

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * In-memory log with a small ring buffer, mirrored to logcat.
 *
 * The Control tab shows this verbatim: when a big model does something odd on a
 * phone, the only practical debugging channel is a log the user can copy out.
 */
object AppLog {

    private const val TAG = "CycleUser"
    private const val CAPACITY = 400

    private val lines = ArrayDeque<String>()
    private val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Volatile
    private var verbose: Boolean = true

    fun setVerbose(value: Boolean) {
        verbose = value
    }

    fun i(tag: String, message: String) {
        Log.i("$TAG/$tag", message)
        push("I", tag, message)
    }

    fun w(tag: String, message: String) {
        Log.w("$TAG/$tag", message)
        push("W", tag, message)
    }

    fun e(tag: String, message: String, error: Throwable? = null) {
        Log.e("$TAG/$tag", message, error)
        push("E", tag, if (error == null) message else "$message :: ${error.javaClass.simpleName}: ${error.message}")
    }

    fun d(tag: String, message: String) {
        if (!verbose) return
        Log.d("$TAG/$tag", message)
        push("D", tag, message)
    }

    private fun push(level: String, tag: String, message: String) {
        synchronized(lines) {
            lines.addLast("${stamp.format(Date())} $level/$tag $message")
            while (lines.size > CAPACITY) {
                lines.removeFirst()
            }
        }
    }

    fun snapshot(): List<String> = synchronized(lines) { lines.toList() }

    fun asText(): String = synchronized(lines) { lines.joinToString("\n") }

    fun clear() = synchronized(lines) { lines.clear() }

    /** Writes the current buffer next to the app's files, for `adb pull`. */
    fun dumpTo(context: Context, name: String = "cycleuser-log.txt"): File {
        val file = File(context.filesDir, name)
        file.writeText(asText())
        return file
    }
}
