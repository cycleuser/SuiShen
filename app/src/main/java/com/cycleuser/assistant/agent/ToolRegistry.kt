package com.cycleuser.assistant.agent

import com.cycleuser.assistant.agent.tools.AppTools
import com.cycleuser.assistant.agent.tools.CommTools
import com.cycleuser.assistant.agent.tools.MemoryTools
import com.cycleuser.assistant.agent.tools.NotifyTools
import com.cycleuser.assistant.agent.tools.ScreenTools
import com.cycleuser.assistant.agent.tools.SystemTools
import com.cycleuser.assistant.util.Prefs

/**
 * Holds the tool catalogue and resolves the names the model actually writes.
 *
 * Small models abbreviate, re-case and invent synonyms ("read_screen" for
 * ui_dump, "click" for tap). Failing those calls teaches the model nothing and
 * burns a step each time, so names are matched loosely and the common synonyms
 * are aliased.
 */
class ToolRegistry(prefs: Prefs) {

    val tools: List<ToolSpec> = buildList {
        addAll(ScreenTools.all())
        addAll(AppTools.all())
        addAll(SystemTools.all())
        if (prefs.allowCommTools) addAll(CommTools.all())
        addAll(NotifyTools.all())
        addAll(MemoryTools.all())
    }

    private val byNormalisedName: Map<String, ToolSpec> =
        tools.associateBy { normalise(it.name) }

    fun find(name: String): ToolSpec? {
        val direct = byNormalisedName[normalise(name)]
        if (direct != null) return direct
        val alias = ALIASES[normalise(name)] ?: return null
        return byNormalisedName[normalise(alias)]
    }

    /** The tool list as the model sees it, grouped by category. */
    fun promptSection(): String = buildString {
        tools.groupBy { it.category }.forEach { (category, specs) ->
            append(category.heading).append(":\n")
            specs.forEach { append(it.renderForPrompt()).append('\n') }
        }
    }

    private fun normalise(name: String): String =
        name.lowercase().filter { it.isLetterOrDigit() }

    companion object {
        /** name the model wrote -> name we have */
        private val ALIASES = mapOf(
            "readscreen" to "ui_dump",
            "screendump" to "ui_dump",
            "dumpui" to "ui_dump",
            "dump" to "ui_dump",
            "getscreen" to "ui_dump",
            "screenshottext" to "ui_dump",
            "click" to "tap",
            "clickelement" to "tap",
            "tapnode" to "tap",
            "tapelement" to "tap",
            "pressnode" to "tap",
            "input" to "type_text",
            "inputtext" to "type_text",
            "typ" to "type_text",
            "settext" to "type_text",
            "write" to "type_text",
            "entertext" to "type_text",
            "scroll" to "swipe",
            "scrolldown" to "swipe",
            "scrollup" to "swipe",
            "fling" to "swipe",
            "key" to "press",
            "presskey" to "press",
            "back" to "press",
            "home" to "press",
            "openapp" to "launch_app",
            "startapp" to "launch_app",
            "launch" to "launch_app",
            "appsearch" to "app_list",
            "listapps" to "app_list",
            "apps" to "app_list",
            "foregroundapp" to "current_app",
            "currentscreen" to "current_app",
            "battery" to "device_info",
            "status" to "device_info",
            "sysinfo" to "device_info",
            "phoneinfo" to "device_info",
            "volumeup" to "volume",
            "volumedown" to "volume",
            "mute" to "volume",
            "brightness" to "set_brightness",
            "flashlight" to "set_torch",
            "torch" to "set_torch",
            "settings" to "open_settings_panel",
            "opensettings" to "open_settings_panel",
            "urlopen" to "open_url",
            "browse" to "open_url",
            "search" to "search_web",
            "googlesearch" to "search_web",
            "sms" to "send_sms",
            "sendmessage" to "send_sms",
            "textmessage" to "send_sms",
            "dial" to "call",
            "phonecall" to "call",
            "findcontact" to "contacts_search",
            "lookupcontact" to "contacts_search",
            "notifications" to "notifications_list",
            "readnotifications" to "notifications_list",
            "clear_notifications" to "notifications_dismiss_all",
            "dismissnotifications" to "notifications_dismiss_all",
            "save" to "remember",
            "store" to "remember",
            "getmemory" to "recall",
            "lookup" to "recall",
            "delt" to "forget",
            "sleep" to "wait",
            "clock" to "time_now",
            "gettime" to "time_now",
            "gps" to "location",
            "whereami" to "location",
            "copy" to "clipboard_set",
            "paste" to "clipboard_get",
            "timer" to "set_timer",
            "alarm" to "set_alarm",
        )
    }
}
