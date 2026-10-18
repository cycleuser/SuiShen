package com.cycleuser.assistant.agent.tools

import com.cycleuser.assistant.agent.ToolCategory
import com.cycleuser.assistant.agent.ToolSpec
import com.cycleuser.assistant.control.CycleUserNotificationListener

/** Reading and clearing the notification shade. */
object NotifyTools {

    fun all(): List<ToolSpec> = listOf(
        ToolSpec(
            name = "notifications_list",
            signature = "limit",
            description = "The most recent notifications: time, app, title and text.",
            category = ToolCategory.NOTIFY,
        ) { args ->
            if (!CycleUserNotificationListener.isRunning) {
                return@ToolSpec "error: notification access is not granted. Tell the user to enable it in the Control tab."
            }
            val limit = (args.int("limit", "count", "n") ?: 10).coerceIn(1, 40)
            val items = CycleUserNotificationListener.recentNotifications(limit)
            if (items.isEmpty()) {
                "no notifications seen since the app started"
            } else {
                items.joinToString("\n") { it.render() }
            }
        },

        ToolSpec(
            name = "notifications_dismiss_all",
            signature = "",
            description = "Clear dismissable notifications from the shade.",
            category = ToolCategory.NOTIFY,
        ) {
            val listener = CycleUserNotificationListener.instance
                ?: return@ToolSpec "error: notification access is not granted"
            val count = listener.dismissAll()
            "ok: dismissed $count notifications"
        },
    )
}
