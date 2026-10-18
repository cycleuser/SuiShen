package com.cycleuser.assistant.util

import android.content.Context
import org.json.JSONObject

/**
 * A tiny key/value store the model can write to across sessions.
 *
 * Without it every conversation starts from zero: "my home wifi password" gets
 * re-derived, guessed, or asked for again. Values are capped so a confused model
 * cannot stuff the prompt full of its own scribbles.
 */
object MemoryStore {

    private const val MAX_ENTRIES = 60
    private const val MAX_VALUE_CHARS = 400

    private var prefs: android.content.SharedPreferences? = null

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext.getSharedPreferences("cycleuser_memory", Context.MODE_PRIVATE)
        }
    }

    private fun read(): JSONObject {
        val raw = prefs?.getString("store", null) ?: return JSONObject()
        return runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
    }

    private fun write(obj: JSONObject) {
        prefs?.edit()?.putString("store", obj.toString())?.apply()
    }

    fun put(key: String, value: String): String {
        val obj = read()
        if (obj.length() >= MAX_ENTRIES && !obj.has(key)) {
            return "error: memory is full ($MAX_ENTRIES entries). Forget something first."
        }
        obj.put(key.take(60), value.take(MAX_VALUE_CHARS))
        write(obj)
        return "ok: remembered \"$key\""
    }

    fun get(key: String): String? = if (read().has(key)) read().optString(key) else null

    fun forget(key: String): String {
        val obj = read()
        if (!obj.has(key)) return "error: nothing stored under \"$key\""
        obj.remove(key)
        write(obj)
        return "ok: forgot \"$key\""
    }

    fun all(): Map<String, String> {
        val obj = read()
        return obj.keys().asSequence().associateWith { obj.optString(it) }
    }

    fun clear() = write(JSONObject())

    /** Rendered into the system prompt so the model sees what it already knows. */
    fun asPromptBlock(): String {
        val entries = all()
        if (entries.isEmpty()) return ""
        return entries.entries.take(20).joinToString("\n") { "- ${it.key}: ${it.value.take(120)}" }
    }
}
