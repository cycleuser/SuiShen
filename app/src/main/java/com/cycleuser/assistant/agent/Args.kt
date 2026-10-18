package com.cycleuser.assistant.agent

import org.json.JSONArray
import org.json.JSONObject

/**
 * Argument access that forgives the way small models actually answer.
 *
 * A 350M model will happily send `{"node": "[3]"}` or `{"index": "3"}` or
 * `{"Index": 3}` for the same thing, and it will use `null` (as a string) when
 * it means "not set". Rejecting those turns into an endless correction loop that
 * a phone-sized model never escapes, so every lookup tries several key names and
 * coerces types.
 */
class Args(private val raw: JSONObject) {

    val json: JSONObject get() = raw

    fun keys(): Set<String> = raw.keys().asSequence().toSet()

    private fun locate(vararg keys: String): Any? {
        for (key in keys) {
            if (raw.has(key) && !raw.isNull(key)) {
                val value = raw.opt(key)
                if (value != null && value != JSONObject.NULL) return value
            }
        }
        // case-insensitive second pass: models are inconsistent about casing
        val lowered = keys.map { it.lowercase() }
        for (key in raw.keys()) {
            if (lowered.contains(key.lowercase())) {
                val value = raw.opt(key)
                if (value != null && value != JSONObject.NULL) return value
            }
        }
        return null
    }

    fun str(vararg keys: String): String? {
        val value = locate(*keys) ?: return null
        val text = when (value) {
            is String -> value
            is JSONArray -> value.toString()
            is JSONObject -> value.toString()
            else -> value.toString()
        }.trim()
        if (text.isEmpty() || text.equals("null", true) || text.equals("none", true)) return null
        return text
    }

    fun int(vararg keys: String): Int? {
        val value = locate(*keys) ?: return null
        return when (value) {
            is Number -> value.toInt()
            is String -> value.trim().toIntOrNull() ?: value.trim().toDoubleOrNull()?.toInt()
            else -> null
        }
    }

    fun float(vararg keys: String): Float? {
        val value = locate(*keys) ?: return null
        return when (value) {
            is Number -> value.toFloat()
            is String -> value.trim().toFloatOrNull()
                ?: value.trim().toDoubleOrNull()?.toFloat()
            else -> null
        }
    }

    fun bool(vararg keys: String): Boolean? {
        val value = locate(*keys) ?: return null
        return when (value) {
            is Boolean -> value
            is Number -> value.toInt() != 0
            is String -> when (value.trim().lowercase()) {
                "true", "yes", "on", "1", "enable", "enabled" -> true
                "false", "no", "off", "0", "disable", "disabled" -> false
                else -> null
            }
            else -> null
        }
    }

    /**
     * Pulls a node reference out of whatever key the model used, including
     * bracketed forms such as "[3]" or "node 3".
     */
    fun index(): Int? {
        int("index", "node", "node_index", "id", "i", "target", "element", "element_index")
            ?.let { return it }
        val text = str("index", "node", "node_index", "id", "i", "target", "element", "element_index")
            ?: return null
        val digits = text.filter { it.isDigit() }
        return digits.toIntOrNull()
    }

    override fun toString(): String = raw.toString()
}
