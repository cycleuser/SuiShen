package com.cycleuser.assistant.agent.tools

import com.cycleuser.assistant.agent.ToolCategory
import com.cycleuser.assistant.agent.ToolSpec
import com.cycleuser.assistant.util.MemoryStore

/** Things the agent wants to remember between conversations. */
object MemoryTools {

    fun all(): List<ToolSpec> = listOf(
        ToolSpec(
            name = "remember",
            signature = "key, value",
            description = "Store a fact for later conversations (a preference, a number, whose birthday it is).",
            category = ToolCategory.MEMORY,
        ) { args ->
            val key = args.str("key", "name", "what")
                ?: return@ToolSpec "error: remember needs key and value"
            val value = args.str("value", "text", "content", "data")
                ?: return@ToolSpec "error: remember needs value"
            MemoryStore.put(key, value)
        },

        ToolSpec(
            name = "recall",
            signature = "key",
            description = "Read a fact stored earlier. With no key, list everything remembered.",
            category = ToolCategory.MEMORY,
        ) { args ->
            val key = args.str("key", "name", "what")
            if (key == null) {
                val all = MemoryStore.all()
                if (all.isEmpty()) {
                    "nothing is remembered yet"
                } else {
                    all.entries.joinToString("\n") { "${it.key}: ${it.value}" }
                }
            } else {
                MemoryStore.get(key) ?: "nothing stored under \"$key\""
            }
        },

        ToolSpec(
            name = "forget",
            signature = "key",
            description = "Delete a stored fact.",
            category = ToolCategory.MEMORY,
        ) { args ->
            val key = args.str("key", "name", "what")
                ?: return@ToolSpec "error: forget needs key"
            MemoryStore.forget(key)
        },
    )
}
