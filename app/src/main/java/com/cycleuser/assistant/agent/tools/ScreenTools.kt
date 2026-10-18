package com.cycleuser.assistant.agent.tools

import com.cycleuser.assistant.agent.ToolCategory
import com.cycleuser.assistant.agent.ToolSpec
import com.cycleuser.assistant.control.DeviceController
import kotlinx.coroutines.delay

/**
 * Everything that reads or touches the current screen.
 *
 * These are the tools that make CycleUser an assistant rather than a chatbot,
 * and they are the ones a small model gets wrong most often, so the failure
 * messages deliberately tell it what to do next.
 */
object ScreenTools {

    fun all(): List<ToolSpec> = listOf(
        ToolSpec(
            name = "ui_dump",
            signature = "",
            description = "Read the current screen: every tappable or labelled element with its index and centre coordinates. Always call this first, and again after every action.",
            category = ToolCategory.SCREEN,
        ) { _ ->
            if (!DeviceController.available) {
                "error: the accessibility service is off. Tell the user to enable CycleUser in Settings > Accessibility."
            } else {
                DeviceController.dump()
            }
        },

        ToolSpec(
            name = "tap",
            signature = "index, x, y",
            description = "Tap an element from the last ui_dump by its index, or tap raw coordinates with x and y.",
            category = ToolCategory.SCREEN,
        ) { args ->
            if (!DeviceController.available) return@ToolSpec "error: the accessibility service is off"
            val index = args.index()
            if (index != null && index >= 0) {
                return@ToolSpec DeviceController.clickNode(index)
            }
            val x = args.int("x", "cx", "left")
            val y = args.int("y", "cy", "top")
            if (x == null || y == null) {
                return@ToolSpec "error: give either index, or both x and y (call ui_dump to see indices)"
            }
            DeviceController.tapXY(x, y)
        },

        ToolSpec(
            name = "long_press",
            signature = "index",
            description = "Press and hold an element from the last ui_dump.",
            category = ToolCategory.SCREEN,
        ) { args ->
            val index = args.index() ?: return@ToolSpec "error: long_press needs index"
            DeviceController.longPress(index)
        },

        ToolSpec(
            name = "swipe",
            signature = "direction, amount",
            description = "Scroll or swipe: direction is up, down, left or right (up scrolls the content down). amount is 0.1-0.9 of the screen, default 0.6.",
            category = ToolCategory.SCREEN,
        ) { args ->
            val direction = args.str("direction", "dir", "to", "gesture")
                ?: return@ToolSpec "error: swipe needs a direction: up, down, left or right"
            DeviceController.swipe(direction, args.float("amount", "fraction", "distance") ?: 0.6f)
        },

        ToolSpec(
            name = "type_text",
            signature = "text, index",
            description = "Write text into a text field. index comes from ui_dump; omit it to use the field that is already focused.",
            category = ToolCategory.SCREEN,
        ) { args ->
            val text = args.str("text", "value", "content", "message", "input", "query")
                ?: return@ToolSpec "error: type_text needs text"
            val index = args.index()
            if (index != null && index >= 0) {
                DeviceController.setText(index, text)
            } else {
                "error: type_text needs index (call ui_dump and pick the EditText)"
            }
        },

        ToolSpec(
            name = "press",
            signature = "key",
            description = "Press a system key: back, home, recents, notifications, quicksettings, lock, screenshot.",
            category = ToolCategory.SCREEN,
        ) { args ->
            val key = args.str("key", "button", "name")
                ?: return@ToolSpec "error: press needs a key name"
            DeviceController.press(key)
        },

        ToolSpec(
            name = "wait",
            signature = "seconds",
            description = "Wait for the screen to settle after something slow (0.2-10 seconds).",
            category = ToolCategory.SCREEN,
        ) { args ->
            val seconds = (args.float("seconds", "s", "delay", "time") ?: 1f).coerceIn(0.2f, 10f)
            delay((seconds * 1000).toLong())
            "ok: waited ${seconds}s"
        },
    )
}
