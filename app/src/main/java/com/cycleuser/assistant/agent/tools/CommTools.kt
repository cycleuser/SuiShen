package com.cycleuser.assistant.agent.tools

import android.Manifest
import android.content.pm.PackageManager
import com.cycleuser.assistant.agent.ToolCategory
import com.cycleuser.assistant.agent.ToolSpec
import com.cycleuser.assistant.control.AppContextHolder
import com.cycleuser.assistant.control.SystemController

/**
 * Calls, SMS and the share sheet.
 *
 * These are marked risky on purpose: they leave the app and touch other people.
 * With the default settings the user gets a confirmation dialog before any of
 * them runs, which is the difference between a useful assistant and a phone that
 * texts your boss on its own.
 */
object CommTools {

    fun all(): List<ToolSpec> = listOf(
        ToolSpec(
            name = "call",
            signature = "target",
            description = "Call a phone number or a contact name.",
            category = ToolCategory.COMMS,
            risky = true,
        ) { args ->
            val target = args.str("target", "number", "to", "name", "contact", "phone")
                ?: return@ToolSpec "error: call needs target (a number or a contact name)"
            SystemController.call(target) { true }
        },

        ToolSpec(
            name = "send_sms",
            signature = "to, text",
            description = "Open the SMS composer with a recipient and text ready to send.",
            category = ToolCategory.COMMS,
            risky = true,
        ) { args ->
            val to = args.str("to", "target", "number", "contact", "name")
                ?: return@ToolSpec "error: send_sms needs to"
            val text = args.str("text", "message", "body", "content") ?: ""
            SystemController.sendSms(to, text)
        },

        ToolSpec(
            name = "share_text",
            signature = "text",
            description = "Open the share sheet with text, for apps with no direct API.",
            category = ToolCategory.COMMS,
            risky = true,
        ) { args ->
            val text = args.str("text", "value", "content")
                ?: return@ToolSpec "error: share_text needs text"
            SystemController.shareText(text)
        },

        ToolSpec(
            name = "contacts_search",
            signature = "query",
            description = "Look up contacts by name and get their phone numbers.",
            category = ToolCategory.COMMS,
        ) { args ->
            val query = args.str("query", "name", "q", "text")
                ?: return@ToolSpec "error: contacts_search needs query"
            val context = AppContextHolder.context ?: return@ToolSpec "error: no application context"
            if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return@ToolSpec "error: the contacts permission is not granted"
            }
            val found = SystemController.searchContacts(context, query)
            if (found.isEmpty()) {
                "no contact matches \"$query\""
            } else {
                found.joinToString("\n") { "${it.first} (${it.second}): ${it.third}" }
            }
        },
    )
}
