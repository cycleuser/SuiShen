package com.cycleuser.assistant.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.text.TextUtils
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.cycleuser.assistant.control.CycleUserAccessibilityService
import com.cycleuser.assistant.control.CycleUserNotificationListener
import com.cycleuser.assistant.util.AppLog

/**
 * Whether the agent is actually able to touch the phone, and how to fix it.
 *
 * Android gives no way to ask for most of these, so each one is checked against
 * the same source the system uses and the user is then deep-linked to the right
 * settings page.
 */
object Permissions {

    private const val TAG = "perms"

    /** Runtime permissions the phone-control tools want. */
    val RUNTIME: List<String> = buildList {
        add(Manifest.permission.CALL_PHONE)
        add(Manifest.permission.SEND_SMS)
        add(Manifest.permission.READ_CONTACTS)
        add(Manifest.permission.RECORD_AUDIO)
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    fun accessibilityEnabled(context: Context): Boolean {
        if (CycleUserAccessibilityService.isRunning) return true
        return serviceEnabled(context, CycleUserAccessibilityService::class.java.name)
    }

    fun notificationListenerEnabled(context: Context): Boolean {
        if (CycleUserNotificationListener.isRunning) return true
        return serviceEnabled(context, CycleUserNotificationListener::class.java.name, "notification")
    }

    private fun serviceEnabled(context: Context, className: String, key: String = "accessibility"): Boolean {
        val setting = if (key == "notification") {
            "enabled_notification_listeners"
        } else {
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        }
        val flat = runCatching {
            Settings.Secure.getString(context.contentResolver, setting)
        }.getOrNull() ?: return false
        val short = className.substringAfterLast('.')
        return TextUtils.SimpleStringSplitter(':').let { splitter ->
            splitter.setString(flat)
            var found = false
            while (splitter.hasNext()) {
                val component = splitter.next()
                if (component.contains(context.packageName) &&
                    (component.contains(className) || component.contains(short))
                ) {
                    found = true
                }
            }
            found
        }
    }

    fun canDrawOverlays(context: Context): Boolean =
        runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)

    fun canWriteSettings(context: Context): Boolean =
        runCatching { Settings.System.canWrite(context) }.getOrDefault(false)

    fun ignoresBatteryOptimisation(context: Context): Boolean = runCatching {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        pm.isIgnoringBatteryOptimizations(context.packageName)
    }.getOrDefault(false)

    fun missingRuntime(context: Context): List<String> = RUNTIME.filter {
        ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
    }

    fun requestRuntime(activity: Activity) {
        val missing = missingRuntime(activity)
        if (missing.isEmpty()) return
        runCatching { ActivityCompat.requestPermissions(activity, missing.toTypedArray(), 77) }
            .onFailure { AppLog.w(TAG, "runtime request failed: ${it.message}") }
    }

    fun openAccessibility(activity: Activity) = launch(
        activity,
        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
    )

    fun openNotificationAccess(activity: Activity) = launch(
        activity,
        Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"),
    )

    fun openOverlay(activity: Activity) = launch(
        activity,
        Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${activity.packageName}"),
        ),
    )

    fun openWriteSettings(activity: Activity) = launch(
        activity,
        Intent(
            Settings.ACTION_MANAGE_WRITE_SETTINGS,
            Uri.parse("package:${activity.packageName}"),
        ),
    )

    fun openBattery(activity: Activity) = launch(
        activity,
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
    )

    fun openAppDetails(activity: Activity) = launch(
        activity,
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${activity.packageName}"),
        ),
    )

    private fun launch(activity: Activity, intent: Intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { activity.startActivity(intent) }
            .onFailure { AppLog.w(TAG, "could not open settings: ${it.message}") }
    }
}
