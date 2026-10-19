package com.cycleuser.suishen.agent

import org.json.JSONObject

/** Rough grouping, used only to build a readable tool list for the model. */
enum class ToolCategory(val heading: String) {
    SCREEN("Screen (read and touch the current screen)"),
    APPS("Apps and the web"),
    SYSTEM("System settings and status"),
    COMMS("People (calls, SMS, contacts)"),
    NOTIFY("Notifications"),
    MEMORY("Memory"),
    LIBRARY("Offline shelf (books on this phone)"),
    META("Meta"),
}

/**
 * One callable capability.
 *
 * [signature] is what the model sees, so it stays short and uses plain names;
 * the executor is tolerant about what it actually receives via [Args].
 */
class ToolSpec(
    val name: String,
    val signature: String,
    val description: String,
    val category: ToolCategory,
    val risky: Boolean = false,
    val execute: suspend (Args) -> String,
) {
    fun renderForPrompt(): String = "- $name($signature): $description"

    fun renderAsJson(): JSONObject = JSONObject()
        .put("name", name)
        .put("signature", signature)
        .put("description", description)
}

/** Asks the human before an irreversible action. */
fun interface Confirmer {
    suspend fun confirm(action: String, detail: String): Boolean
}
