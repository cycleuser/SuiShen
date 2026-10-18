package com.cycleuser.assistant.agent.tools

import android.content.Intent
import android.graphics.Bitmap
import com.cycleuser.assistant.agent.ToolCategory
import com.cycleuser.assistant.agent.ToolSpec
import com.cycleuser.assistant.control.AppContextHolder
import com.cycleuser.assistant.control.CycleUserAccessibilityService
import com.cycleuser.assistant.control.DeviceController
import com.cycleuser.assistant.control.SystemController
import com.cycleuser.assistant.util.AppLog
import java.io.File
import java.io.FileOutputStream

/** Finding and opening apps, plus the two ways out to the web. */
object AppTools {

    fun all(): List<ToolSpec> = listOf(
        ToolSpec(
            name = "launch_app",
            signature = "name",
            description = "Open an app by its name (for example WeChat, Settings, Chrome) or by package name.",
            category = ToolCategory.APPS,
        ) { args ->
            val name = args.str("name", "app", "package", "package_name", "target")
                ?: return@ToolSpec "error: launch_app needs name"
            if (!DeviceController.available) {
                return@ToolSpec "error: the accessibility service is off, so CycleUser cannot start apps. Ask the user to enable it."
            }
            val resolved = DeviceController.resolveApp(name)
                ?: return@ToolSpec "error: no installed app matches \"$name\". Use app_list to see what is installed."
            DeviceController.launch(resolved.first)
        },

        ToolSpec(
            name = "app_list",
            signature = "query",
            description = "List installed apps (name and package). query filters by name.",
            category = ToolCategory.APPS,
        ) { args ->
            val query = args.str("query", "filter", "name", "q")?.lowercase()
            val apps = DeviceController.launchableApps()
            if (apps.isEmpty()) return@ToolSpec "error: could not read the app list"
            val filtered = if (query.isNullOrBlank()) {
                apps
            } else {
                apps.filter {
                    it.second.lowercase().contains(query) || it.first.lowercase().contains(query)
                }
            }
            if (filtered.isEmpty()) return@ToolSpec "error: no app matches \"$query\""
            filtered.take(40).joinToString("\n") { "${it.second} (${it.first})" }
        },

        ToolSpec(
            name = "current_app",
            signature = "",
            description = "Which app and screen is in the foreground.",
            category = ToolCategory.APPS,
        ) {
            val pkg = DeviceController.foregroundPackage
            when {
                pkg.isNotEmpty() -> "foreground: $pkg"
                !CycleUserAccessibilityService.isRunning ->
                    "error: the accessibility service is off"
                else -> "error: no window has been seen yet (is the screen locked?)"
            }
        },

        ToolSpec(
            name = "screen_size",
            signature = "",
            description = "The screen resolution in pixels.",
            category = ToolCategory.APPS,
        ) {
            val (w, h) = DeviceController.screenSize()
            "screen: ${w}x$h"
        },

        ToolSpec(
            name = "open_url",
            signature = "url",
            description = "Open a link in the browser.",
            category = ToolCategory.APPS,
        ) { args ->
            val url = args.str("url", "link", "uri")
                ?: return@ToolSpec "error: open_url needs url"
            SystemController.openUrl(url)
        },

        ToolSpec(
            name = "search_web",
            signature = "query",
            description = "Search the web in the browser and leave the results on screen.",
            category = ToolCategory.APPS,
        ) { args ->
            val query = args.str("query", "q", "text", "search")
                ?: return@ToolSpec "error: search_web needs query"
            SystemController.webSearch(query)
        },

        ToolSpec(
            name = "screenshot",
            signature = "",
            description = "Save a screenshot of the current screen to the app's files and return the path.",
            category = ToolCategory.APPS,
        ) {
            val context = AppContextHolder.context ?: return@ToolSpec "error: no application context"
            val bitmap = DeviceController.screenshot(context)
                ?: return@ToolSpec "error: screenshot failed (needs Android 11+ and the accessibility service)"
            val dir = File(context.filesDir, "screenshots").apply { mkdirs() }
            val file = File(dir, "shot-${System.currentTimeMillis()}.png")
            try {
                FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 90, it) }
                "ok: saved ${file.absolutePath} (${file.length() / 1024} KB)"
            } catch (t: Throwable) {
                AppLog.e("apps", "could not save screenshot", t)
                "error: could not save the screenshot"
            } finally {
                bitmap.recycle()
            }
        },

        ToolSpec(
            name = "open_settings_panel",
            signature = "panel",
            description = "Open a system settings screen. panel is one of: wifi, bluetooth, data, airplane, sound, display, battery, apps, location, accessibility, storage, nfc, hotspot, keyboard, date, language, developer.",
            category = ToolCategory.APPS,
        ) { args ->
            val panel = args.str("panel", "name", "which", "settings")
                ?: return@ToolSpec "error: open_settings_panel needs panel"
            SystemController.openPanel(panel)
        },

        ToolSpec(
            name = "open_intent",
            signature = "action",
            description = "Fire a raw Android intent action for anything not covered by the other tools.",
            category = ToolCategory.APPS,
        ) { args ->
            val action = args.str("action", "intent") ?: return@ToolSpec "error: open_intent needs action"
            if (!action.contains('.')) return@ToolSpec "error: that does not look like an intent action"
            DeviceController.openIntent(Intent(action))
        },
    )
}
