package com.cycleuser.assistant.util

import android.annotation.SuppressLint
import android.content.Context
import android.os.PowerManager
import java.io.File

/**
 * The two things a phone does to an app that is quietly running a model: it lets
 * the cpu fall asleep, and it moves the process onto the little cores.
 *
 * The second one is invisible unless you go looking for it, and it is the more
 * expensive of the two. Android keeps a background app out of the fastest cores,
 * and an inference loop sized for the whole chip then spends its time fighting
 * itself for four slow ones. [/proc/&lt;pid&gt;/status] says which cores this
 * process may use, and that list is what the native engine sizes its thread pool
 * from.
 */
object Power {

    /**
     * Core list as the kernel reports it, e.g. "0-3" or "0-7".
     *
     * Read through the process id rather than /proc/self: `self` resolves to the
     * calling *thread*, and a thread that has just been pinned to three cores by
     * the engine would report three usable cores.
     */
    fun allowedCoreList(): String = runCatching {
        val pid = android.os.Process.myPid()
        File("/proc/$pid/status").useLines { lines ->
            lines.firstOrNull { it.startsWith("Cpus_allowed_list:") }
                ?.substringAfter(':')
                ?.trim()
        }.orEmpty()
    }.getOrDefault("")

    fun allowedCoreCount(): Int = allowedCores().size

    /** The cores this process may actually run on. */
    private fun allowedCores(): Set<Int> {
        val list = allowedCoreList()
        if (list.isBlank()) {
            return emptySet()
        }
        val out = sortedSetOf<Int>()
        for (part in list.split(',')) {
            val bounds = part.trim().split('-')
            when (bounds.size) {
                1 -> bounds[0].toIntOrNull()?.let { out.add(it) }
                2 -> {
                    val lo = bounds[0].toIntOrNull() ?: return out
                    val hi = bounds[1].toIntOrNull() ?: return out
                    for (cpu in lo..hi) out.add(cpu)
                }
            }
        }
        return out
    }

    /** "4-7" for the cores Android took away, or "" when nothing is missing. */
    private fun withheldCores(): String {
        val allowed = allowedCores()
        val missing = (0 until Runtime.getRuntime().availableProcessors())
            .filter { it !in allowed }
        if (missing.isEmpty()) return ""
        val ranges = mutableListOf<Pair<Int, Int>>()
        var start = missing.first()
        var previous = start
        for (cpu in missing.drop(1)) {
            if (cpu == previous + 1) {
                previous = cpu
            } else {
                ranges += start to previous
                start = cpu
                previous = cpu
            }
        }
        ranges += start to previous
        return ranges.joinToString(",") { (lo, hi) ->
            if (lo == hi) "$lo" else "$lo-$hi"
        }
    }

    /** True when Android is keeping this process off most of the cpu. */
    fun confined(): Boolean {
        val online = Runtime.getRuntime().availableProcessors()
        val allowed = allowedCoreCount()
        return allowed in 1 until online
    }

    fun describe(): String {
        val online = Runtime.getRuntime().availableProcessors()
        val allowed = allowedCoreList().ifBlank { "?" }
        return buildString {
            append("cpus=$online allowed=$allowed (")
            append(allowedCoreCount())
            append(" usable)")
            if (confined()) {
                // Not an error, and not always for the reason you would guess:
                // the cpuset follows visibility, power state and the vendor's own
                // ideas, and a withheld fast core costs several times the token
                // rate. So the wording stays descriptive, and the engine plans
                // again on every generation instead of trusting this line.
                val withheld = withheldCores()
                append("  <- cpu ")
                append(withheld.ifBlank { "?" })
                append(" is not available to this process right now; the cpuset")
                append(" moves with visibility and power state, so every")
                append(" generation is planned against what the kernel allows.")
            }
        }
    }

    /**
     * Holds a partial wake lock for the duration of [block].
     *
     * A bound of ten minutes: a phone-sized model generating a long answer on a
     * slow device can take a while, but nothing here should ever hold the cpu
     * forever if something goes wrong.
     */
    @SuppressLint("WakelockTimeout")
    suspend fun <T> withAwakeCpu(context: Context, tag: String, block: suspend () -> T): T {
        val lock = runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag).apply {
                setReferenceCounted(false)
                acquire(10 * 60 * 1000L)
            }
        }.getOrNull()

        return try {
            block()
        } finally {
            runCatching { if (lock?.isHeld == true) lock.release() }
        }
    }
}
