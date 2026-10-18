package com.cycleuser.assistant.agent.tools

import com.cycleuser.assistant.agent.ToolCategory
import com.cycleuser.assistant.agent.ToolSpec
import com.cycleuser.assistant.control.SystemController

/** Volume, brightness, ringer, torch, alarms and the clipboard. */
object SystemTools {

    fun all(): List<ToolSpec> = listOf(
        ToolSpec(
            name = "device_info",
            signature = "",
            description = "Battery, charging, volume, ringer, brightness, network, airplane, torch, storage, time and the foreground app.",
            category = ToolCategory.SYSTEM,
        ) {
            SystemController.deviceInfo()
        },

        ToolSpec(
            name = "set_volume",
            signature = "level, stream",
            description = "Set volume as a percentage 0-100. stream is media (default), ring, alarm or notification.",
            category = ToolCategory.SYSTEM,
        ) { args ->
            val level = args.int("level", "volume", "value", "percent", "pct")
                ?: return@ToolSpec "error: set_volume needs level 0-100"
            SystemController.setVolume(args.str("stream", "channel", "type") ?: "media", level)
        },

        ToolSpec(
            name = "volume",
            signature = "action, stream",
            description = "Turn the volume up, down or mute. action is up, down or mute.",
            category = ToolCategory.SYSTEM,
        ) { args ->
            val action = args.str("action", "direction", "do", "cmd")?.lowercase()
                ?: return@ToolSpec "error: volume needs action: up, down or mute"
            val stream = args.str("stream", "channel", "type") ?: "media"
            when {
                action.startsWith("up") || action.startsWith("raise") || action.startsWith("+") ->
                    SystemController.adjustVolume(stream, args.int("steps", "amount") ?: 1)
                action.startsWith("down") || action.startsWith("lower") || action.startsWith("-") ->
                    SystemController.adjustVolume(stream, -(args.int("steps", "amount") ?: 1))
                action.startsWith("mute") || action.startsWith("silent") ->
                    SystemController.setVolume(stream, 0)
                else -> "error: action must be up, down or mute"
            }
        },

        ToolSpec(
            name = "set_brightness",
            signature = "level",
            description = "Set screen brightness as a percentage 5-100.",
            category = ToolCategory.SYSTEM,
        ) { args ->
            val level = args.int("level", "brightness", "value", "percent", "pct")
                ?: return@ToolSpec "error: set_brightness needs level 5-100"
            SystemController.setBrightness(level)
        },

        ToolSpec(
            name = "set_ringer",
            signature = "mode",
            description = "Set the ringer to normal, vibrate or silent.",
            category = ToolCategory.SYSTEM,
        ) { args ->
            val mode = args.str("mode", "value", "state")
                ?: return@ToolSpec "error: set_ringer needs mode: normal, vibrate or silent"
            SystemController.setRinger(mode)
        },

        ToolSpec(
            name = "set_torch",
            signature = "on",
            description = "Turn the camera flash on or off.",
            category = ToolCategory.SYSTEM,
        ) { args ->
            val on = args.bool("on", "enabled", "state", "value", "torch")
                ?: return@ToolSpec "error: set_torch needs on: true or false"
            SystemController.setTorch(on)
        },

        ToolSpec(
            name = "set_alarm",
            signature = "hour, minute, label",
            description = "Create an alarm in the clock app (24 hour time).",
            category = ToolCategory.SYSTEM,
        ) { args ->
            val hour = args.int("hour", "h")
                ?: return@ToolSpec "error: set_alarm needs hour (0-23)"
            val minute = args.int("minute", "min", "m", "minutes") ?: 0
            SystemController.setAlarm(hour, minute, args.str("label", "message", "text") ?: "")
        },

        ToolSpec(
            name = "set_timer",
            signature = "seconds, label",
            description = "Start a countdown timer in the clock app.",
            category = ToolCategory.SYSTEM,
        ) { args ->
            val seconds = args.int("seconds", "duration", "time", "length", "s")
                ?: return@ToolSpec "error: set_timer needs seconds"
            SystemController.setTimer(seconds, args.str("label", "message", "text") ?: "")
        },

        ToolSpec(
            name = "clipboard_get",
            signature = "",
            description = "Read the current clipboard text.",
            category = ToolCategory.SYSTEM,
        ) {
            SystemController.getClipboard()
        },

        ToolSpec(
            name = "clipboard_set",
            signature = "text",
            description = "Copy text to the clipboard.",
            category = ToolCategory.SYSTEM,
        ) { args ->
            val text = args.str("text", "value", "content")
                ?: return@ToolSpec "error: clipboard_set needs text"
            SystemController.setClipboard(text)
        },

        ToolSpec(
            name = "location",
            signature = "",
            description = "The last known location of the phone.",
            category = ToolCategory.SYSTEM,
        ) {
            SystemController.lastKnownLocation()
        },

        ToolSpec(
            name = "time_now",
            signature = "",
            description = "The current date and time on the phone.",
            category = ToolCategory.SYSTEM,
        ) {
            SystemController.now()
        },
    )
}
