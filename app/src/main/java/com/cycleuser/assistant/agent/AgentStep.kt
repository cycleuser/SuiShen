package com.cycleuser.assistant.agent

import org.json.JSONObject

/**
 * Reads the agent protocol back out of whatever the model produced.
 *
 * With the JSON grammar enabled the output is always well formed, but the
 * grammar also lets the model keep talking after the closing brace, and with the
 * grammar switched off anything at all can come back. So: find the first
 * balanced object, ignore the rest, and repair the common near misses.
 */
object JsonScanner {

    /** The first complete top-level `{...}` in [text], or null if there is none yet. */
    fun firstCompleteObject(text: String): String? {
        val start = text.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return text.substring(start, i + 1)
                }
            }
        }
        return null
    }

    /** Strips markdown fences and any chatter around the JSON. */
    fun clean(text: String): String {
        var out = text.trim()
        if (out.startsWith("```")) {
            out = out.removePrefix("```json").removePrefix("```").trim()
            val end = out.lastIndexOf("```")
            if (end > 0) out = out.substring(0, end).trim()
        }
        return firstCompleteObject(out) ?: out
    }
}

/** One decision the model made. */
data class AgentStep(
    val thought: String,
    val tool: String?,
    val args: Args,
    val final: String?,
) {
    val isFinal: Boolean get() = final != null

    companion object {
        /**
         * Returns null when nothing usable is present, which the caller treats as
         * a nudge to reformat rather than a fatal error.
         */
        fun parse(raw: String): AgentStep? {
            val json = JsonScanner.firstCompleteObject(raw) ?: return null
            val obj = try {
                JSONObject(json)
            } catch (t: Throwable) {
                return null
            }

            val thought = obj.optString("thought").take(400)
            val final = pickFinal(obj)
            val tool = pickTool(obj)
            val args = obj.optJSONObject("args")
                ?: obj.optJSONObject("arguments")
                ?: obj.optJSONObject("parameters")
                ?: JSONObject()

            if (final == null && tool == null) {
                // Measured on LFM2.5-350M: told to greet the user it answers
                // {"thought":"Hello! What can I get for you?","final":""}. The
                // words are there, in the wrong key. Saying what it actually
                // wrote beats an empty bubble, and beats a retry that gets the
                // same thing twice.
                if (thought.isNotBlank()) {
                    return AgentStep(thought, null, Args(JSONObject()), thought)
                }
                return null
            }
            return AgentStep(thought, tool, Args(args), final)
        }

        private fun pickFinal(obj: JSONObject): String? {
            for (key in listOf("final", "answer", "response", "reply", "result")) {
                if (obj.has(key)) {
                    // Only a real JSON string counts. A model that answers
                    // {"final":true} or {"final":null} has not answered, and
                    // optString() would happily hand back "true" as a reply.
                    val value = obj.opt(key) as? String ?: continue
                    if (value.isNotBlank() && !value.equals("null", true) &&
                        !value.equals("none", true) && !value.equals("undefined", true)
                    ) {
                        return value
                    }
                }
            }
            return null
        }

        private fun pickTool(obj: JSONObject): String? {
            for (key in listOf("tool", "tool_name", "action", "function", "name")) {
                if (obj.has(key)) {
                    val raw = obj.optString(key).trim()
                    if (raw.isBlank() || raw.equals("null", true)) continue
                    if (raw.equals("finish", true) || raw.equals("none", true) ||
                        raw.equals("final", true)
                    ) {
                        return null
                    }
                    // tolerate {"tool":"tap(index=3)"} style answers
                    val name = raw.substringBefore('(').substringBefore(' ').trim()
                    if (name.isNotEmpty()) return name
                }
            }
            return null
        }
    }
}
