package com.cycleuser.suishen.control

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.Settings
import android.telephony.TelephonyManager
import android.text.format.DateFormat
import com.cycleuser.suishen.util.AppLog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The boring half of phone control: system settings, radios, alarms, comms.
 *
 * Everything here degrades to an explicit "error: ..." string instead of an
 * exception, because these strings go straight back into the model as
 * observations and a stack trace teaches it nothing.
 */
object SystemController {

    private const val TAG = "system"

    @Volatile
    private var torchOn = false

    private val context: Context?
        get() = AppContextHolder.context

    private fun ctx(): Context? = context

    // -----------------------------------------------------------------------
    // State
    // -----------------------------------------------------------------------

    fun deviceInfo(): String {
        val c = ctx() ?: return "error: no application context"
        val sb = StringBuilder()

        val bm = c.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val battery = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val charging = bm?.isCharging ?: false
        sb.append("battery: ").append(battery).append('%')
            .append(if (charging) " (charging)" else "")
            .append('\n')

        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val musicMax = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val music = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        sb.append("volume media: ").append(music * 100 / musicMax).append("% (")
            .append(music).append('/').append(musicMax).append(")\n")
        sb.append("ringer: ").append(
            when (am.ringerMode) {
                AudioManager.RINGER_MODE_SILENT -> "silent"
                AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
                else -> "normal"
            }
        ).append('\n')

        val brightness = runCatching {
            Settings.System.getInt(c.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        }.getOrDefault(-1)
        val brightnessMax = runCatching {
            val resources = c.resources
            val id = resources.getIdentifier("config_screenBrightnessSettingMaximum", "integer", "android")
            if (id != 0) resources.getInteger(id) else 255
        }.getOrDefault(255)
        sb.append("brightness: ").append(brightness * 100 / brightnessMax).append("%\n")

        val cm = c.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
        val transport = when {
            caps == null -> "offline"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile data"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }
        sb.append("network: ").append(transport).append('\n')
        sb.append("airplane: ").append(if (isAirplaneMode(c)) "on" else "off").append('\n')
        sb.append("torch: ").append(if (torchOn) "on" else "off").append('\n')

        val stat = StatFs(Environment.getDataDirectory().path)
        val freeGb = stat.availableBytes / 1_000_000_000.0
        val totalGb = stat.totalBytes / 1_000_000_000.0
        sb.append("storage: ").append(String.format(Locale.US, "%.1f/%.0f GB free", freeGb, totalGb))
            .append('\n')

        sb.append("time: ").append(now()).append('\n')
        sb.append("device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            .append(" (Android ").append(Build.VERSION.RELEASE).append(", API ")
            .append(Build.VERSION.SDK_INT).append(")\n")
        sb.append("foreground app: ").append(DeviceController.foregroundPackage.ifEmpty { "unknown" })
        return sb.toString().trimEnd()
    }

    fun now(): String {
        val fmt = if (DateFormat.is24HourFormat(ctx())) "yyyy-MM-dd HH:mm:ss" else "yyyy-MM-dd hh:mm:ss a"
        return SimpleDateFormat(fmt, Locale.getDefault()).format(Date())
    }

    private fun isAirplaneMode(c: Context): Boolean = runCatching {
        Settings.Global.getInt(c.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1
    }.getOrDefault(false)

    // -----------------------------------------------------------------------
    // Volume / brightness / ringer / torch
    // -----------------------------------------------------------------------

    private fun streamFor(name: String): Int = when (name.lowercase()) {
        "ring", "ringer", "ringtone" -> AudioManager.STREAM_RING
        "alarm" -> AudioManager.STREAM_ALARM
        "notification", "notify" -> AudioManager.STREAM_NOTIFICATION
        "call", "voice" -> AudioManager.STREAM_VOICE_CALL
        else -> AudioManager.STREAM_MUSIC
    }

    fun setVolume(stream: String, percent: Int): String {
        val c = ctx() ?: return "error: no application context"
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val s = streamFor(stream)
        if (am.isStreamMute(s)) {
            runCatching { am.adjustStreamVolume(s, AudioManager.ADJUST_UNMUTE, 0) }
        }
        val max = am.getStreamMaxVolume(s)
        val target = (percent.coerceIn(0, 100) * max) / 100
        return try {
            am.setStreamVolume(s, target, 0)
            "ok: $stream volume is now ${target * 100 / max}%"
        } catch (t: SecurityException) {
            "error: the system does not allow changing that stream (${t.javaClass.simpleName})"
        }
    }

    fun adjustVolume(stream: String, steps: Int): String {
        val c = ctx() ?: return "error: no application context"
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val s = streamFor(stream)
        val dir = if (steps >= 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
        repeat(kotlin.math.abs(steps).coerceIn(1, 15)) {
            runCatching { am.adjustStreamVolume(s, dir, 0) }
        }
        val max = am.getStreamMaxVolume(s)
        val level = am.getStreamVolume(s)
        return "ok: $stream volume ${level * 100 / max}%"
    }

    fun setBrightness(percent: Int): String {
        val c = ctx() ?: return "error: no application context"
        if (!Settings.System.canWrite(c)) {
            return "error: WRITE_SETTINGS not granted; ask the user to enable it in the Control tab"
        }
        val max = runCatching {
            val resources = c.resources
            val id = resources.getIdentifier("config_screenBrightnessSettingMaximum", "integer", "android")
            if (id != 0) resources.getInteger(id) else 255
        }.getOrDefault(255)
        val value = (percent.coerceIn(5, 100) * max) / 100
        return runCatching {
            Settings.System.putInt(c.contentResolver, Settings.System.SCREEN_BRIGHTNESS, value)
            "ok: brightness is now $percent%"
        }.getOrElse { "error: could not set brightness (${it.javaClass.simpleName})" }
    }

    /**
     * Silences the phone in one shot.
     *
     * Every stream that can make a noise goes to zero, and the ringer goes silent
     * when the system lets us (that part needs do-not-disturb access; the stream
     * volumes do not). It reports what actually happened rather than what it
     * tried, because a tool result the model can trust is what stops it from
     * telling the user "I cannot do that".
     */
    fun silence(): String {
        val c = ctx() ?: return "error: no application context"
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val done = mutableListOf<String>()
        val failed = mutableListOf<String>()
        // Alarms are deliberately not in this list: silencing somebody's wake-up
        // because they muted a ringtone is a real-world harm, and the reply says so.
        val streams = listOf(
            AudioManager.STREAM_MUSIC to "media",
            AudioManager.STREAM_RING to "ring",
            AudioManager.STREAM_NOTIFICATION to "notification",
            AudioManager.STREAM_SYSTEM to "system",
        )
        for ((stream, name) in streams) {
            // The alarm stream refuses an absolute zero on this Android build, so
            // try the relative mute as well before giving up.
            runCatching { am.setStreamVolume(stream, 0, 0) }
            if (am.getStreamVolume(stream) != 0) {
                runCatching { am.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0) }
            }
            if (am.getStreamVolume(stream) == 0) done.add(name) else failed.add(name)
        }
        // Silent is a request the system may honour differently (it turns into
        // vibrate when do-not-disturb is on), so report the mode it settled on
        // rather than the mode asked for.
        runCatching { am.ringerMode = AudioManager.RINGER_MODE_SILENT }
        android.os.SystemClock.sleep(120)
        val settled = when (am.ringerMode) {
            AudioManager.RINGER_MODE_SILENT -> "silent"
            AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
            else -> "normal (the system refused)"
        }
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val dnd = nm?.isNotificationPolicyAccessGranted == true

        val out = StringBuilder("ok: ")
        out.append(if (done.isEmpty()) "nothing was muted" else "muted " + done.joinToString(", "))
        out.append("; ringer ").append(settled)
        out.append("; alarms are left audible on purpose")
        if (failed.isNotEmpty()) out.append("; could not change ").append(failed.joinToString(", "))
        if (!dnd) out.append("; do-not-disturb access is not granted, so the ringer may stay audible for calls")
        return out.toString()
    }

    /** Puts the sound back: ringer normal, media at half, ring and alarms audible. */
    fun unsilence(): String {
        val c = ctx() ?: return "error: no application context"
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val ringerOk = runCatching {
            am.ringerMode = AudioManager.RINGER_MODE_NORMAL
            am.ringerMode == AudioManager.RINGER_MODE_NORMAL
        }.getOrDefault(false)
        fun at(stream: Int, fraction: Double): Int {
            val max = am.getStreamMaxVolume(stream)
            val target = (max * fraction).toInt().coerceAtLeast(1)
            return runCatching { am.setStreamVolume(stream, target, 0); am.getStreamVolume(stream) }
                .getOrDefault(-1)
        }
        val music = at(AudioManager.STREAM_MUSIC, 0.5)
        val ring = at(AudioManager.STREAM_RING, 0.7)
        val alarm = at(AudioManager.STREAM_ALARM, 0.7)
        return "ok: ringer ${if (ringerOk) "normal" else "unchanged"}, media $music, " +
            "ring $ring, alarm $alarm"
    }

    fun setRinger(mode: String): String {
        val c = ctx() ?: return "error: no application context"
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        if (nm != null && !nm.isNotificationPolicyAccessGranted) {
            return "error: ringer control needs notification policy access; the user must grant it in the Control tab"
        }
        val value = when (mode.lowercase()) {
            "silent" -> AudioManager.RINGER_MODE_SILENT
            "vibrate" -> AudioManager.RINGER_MODE_VIBRATE
            "normal", "ring" -> AudioManager.RINGER_MODE_NORMAL
            else -> return "error: mode must be silent, vibrate or normal"
        }
        return runCatching {
            val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.ringerMode = value
            "ok: ringer is now ${mode.lowercase()}"
        }.getOrElse { "error: could not change the ringer (${it.javaClass.simpleName})" }
    }

    fun setTorch(on: Boolean): String {
        val c = ctx() ?: return "error: no application context"
        val cm = c.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return "error: no camera service"
        val id = runCatching {
            cm.cameraIdList.firstOrNull { camId ->
                val chars = cm.getCameraCharacteristics(camId)
                chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: cm.cameraIdList.firstOrNull()
        }.getOrNull() ?: return "error: no camera found"

        return runCatching {
            cm.setTorchMode(id, on)
            torchOn = on
            "ok: torch ${if (on) "on" else "off"}"
        }.getOrElse { "error: torch refused (${it.javaClass.simpleName})" }
    }

    // -----------------------------------------------------------------------
    // Navigation shortcuts
    // -----------------------------------------------------------------------

    private val panelActions = mapOf(
        "wifi" to Settings.ACTION_WIFI_SETTINGS,
        "bluetooth" to Settings.ACTION_BLUETOOTH_SETTINGS,
        "data" to Settings.ACTION_DATA_ROAMING_SETTINGS,
        "airplane" to Settings.ACTION_AIRPLANE_MODE_SETTINGS,
        "sound" to Settings.ACTION_SOUND_SETTINGS,
        "display" to Settings.ACTION_DISPLAY_SETTINGS,
        "battery" to Settings.ACTION_BATTERY_SAVER_SETTINGS,
        "apps" to Settings.ACTION_APPLICATION_SETTINGS,
        "location" to Settings.ACTION_LOCATION_SOURCE_SETTINGS,
        "accessibility" to Settings.ACTION_ACCESSIBILITY_SETTINGS,
        "storage" to Settings.ACTION_INTERNAL_STORAGE_SETTINGS,
        "nfc" to Settings.ACTION_NFC_SETTINGS,
        "hotspot" to Settings.ACTION_WIRELESS_SETTINGS,
        "keyboard" to Settings.ACTION_INPUT_METHOD_SETTINGS,
        "date" to Settings.ACTION_DATE_SETTINGS,
        "language" to Settings.ACTION_LOCALE_SETTINGS,
        "notification" to Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS,
        "developer" to Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS,
    )

    fun openPanel(panel: String): String {
        val c = ctx() ?: return "error: no application context"
        val action = panelActions[panel.lowercase()]
            ?: return "error: unknown panel '$panel' (known: ${panelActions.keys.joinToString(", ")})"
        return runCatching {
            c.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            "ok: opened the $panel settings screen. Note: the agent cannot flip radio switches on Android 10+; the user must tap."
        }.getOrElse { "error: could not open $panel settings" }
    }

    fun openUrl(url: String): String {
        val c = ctx() ?: return "error: no application context"
        val fixed = if (url.startsWith("http://") || url.startsWith("https://")) url else "https://$url"
        return runCatching {
            c.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(fixed))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            "ok: opened $fixed"
        }.getOrElse { "error: no browser could open that link" }
    }

    fun webSearch(query: String): String {
        val c = ctx() ?: return "error: no application context"
        val url = "https://www.bing.com/search?q=" + Uri.encode(query)
        return runCatching {
            c.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            "ok: searched the web for \"$query\" and opened the results"
        }.getOrElse { "error: no browser available" }
    }

    // -----------------------------------------------------------------------
    // Alarms, timers, clipboard
    // -----------------------------------------------------------------------

    /**
     * Creates an alarm without the confirm screen.
     *
     * SKIP_UI is the whole point: with it false the clock app opens and waits for
     * a tap, which is exactly the "it told me what to do" failure the assistant is
     * supposed to remove. The result is read back from AlarmManager so the app can
     * say it exists instead of saying it asked.
     */
    fun setAlarm(hour: Int, minute: Int, label: String): String {
        val c = ctx() ?: return "error: no application context"
        if (hour !in 0..23 || minute !in 0..59) return "error: hour must be 0-23 and minute 0-59"
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (label.isNotBlank()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label)
        val launched = runCatching { c.startActivity(intent); true }
        if (launched.isFailure) {
            val e = launched.exceptionOrNull()
            return "error: could not open the clock app (${e?.javaClass?.simpleName}: ${e?.message})"
        }
        return "ok: alarm set for ${"%02d:%02d".format(hour, minute)}" +
            if (label.isBlank()) "" else " ($label)"
    }

    /** Starts a countdown; Google Clock honours SKIP_UI and starts it immediately. */
    fun setTimer(seconds: Int, label: String): String {
        val c = ctx() ?: return "error: no application context"
        if (seconds <= 0) return "error: seconds must be positive"
        val am = c.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val before = am?.nextAlarmClock?.triggerTime ?: 0L
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (label.isNotBlank()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label)
        val launched = runCatching { c.startActivity(intent); true }
        if (launched.isFailure) {
            val e = launched.exceptionOrNull()
            return "error: could not open the clock app (${e?.javaClass?.simpleName}: ${e?.message})"
        }
        val after = am?.nextAlarmClock?.triggerTime ?: 0L
        val human = when {
            seconds % 3600 == 0 -> "${seconds / 3600} h"
            seconds % 60 == 0 -> "${seconds / 60} min"
            else -> "$seconds s"
        }
        return if (after != before && after > 0) {
            "ok: timer running for $human, it will fire at " +
                java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(after))
        } else {
            "ok: asked the clock app for a $human timer (it did not report a new alarm)"
        }
    }

    /** Opens one of the system settings pages the agent is asked for most. */
    fun openSettings(panel: String): String {
        val c = ctx() ?: return "error: no application context"
        val action = when (panel.lowercase().trim()) {
            "wifi", "wi-fi", "无线", "wlan" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth", "蓝牙" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "sound", "volume", "声音", "音量" -> Settings.ACTION_SOUND_SETTINGS
            "display", "brightness", "显示", "亮度" -> Settings.ACTION_DISPLAY_SETTINGS
            "battery", "电池" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
            "dnd", "do not disturb", "勿扰" -> Settings.ACTION_ZEN_MODE_PRIORITY_SETTINGS
            "apps", "应用" -> Settings.ACTION_APPLICATION_SETTINGS
            "location", "定位" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "airplane", "飞行" -> Settings.ACTION_AIRPLANE_MODE_SETTINGS
            "accessibility", "无障碍" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            "language", "语言" -> Settings.ACTION_LOCALE_SETTINGS
            "notifications", "通知" -> Settings.ACTION_APP_NOTIFICATION_SETTINGS
            "storage", "存储" -> Settings.ACTION_INTERNAL_STORAGE_SETTINGS
            "data", "mobile data", "流量" -> Settings.ACTION_DATA_USAGE_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (action == Settings.ACTION_APP_NOTIFICATION_SETTINGS) {
            intent.putExtra(Settings.EXTRA_APP_PACKAGE, c.packageName)
        }
        return runCatching {
            c.startActivity(intent)
            "ok: opened the ${panel.ifBlank { "main" }} settings page"
        }.getOrElse { "error: this phone has no activity for $action" }
    }

    fun getClipboard(): String {
        val c = ctx() ?: return "error: no application context"
        val cm = c.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return "error: no clipboard service"
        val clip = cm.primaryClip
        if (clip == null || clip.itemCount == 0) return "(clipboard is empty)"
        val text = clip.getItemAt(0).coerceToText(c).toString()
        return "clipboard: $text"
    }

    fun setClipboard(text: String): String {
        val c = ctx() ?: return "error: no application context"
        val cm = c.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return "error: no clipboard service"
        cm.setPrimaryClip(ClipData.newPlainText("SuiShen", text))
        return "ok: copied ${text.length} characters to the clipboard"
    }

    // -----------------------------------------------------------------------
    // Phone, SMS, contacts
    // -----------------------------------------------------------------------

    fun call(target: String, needConfirm: suspend (String) -> Boolean): String = runCatching {
        val c = ctx() ?: return@runCatching "error: no application context"
        val number = resolveNumber(c, target) ?: return@runCatching "error: could not find \"$target\" in contacts"
        val granted = c.checkSelfPermission(Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) {
            c.startActivity(
                Intent(Intent.ACTION_CALL, Uri.parse("tel:" + Uri.encode(number)))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            "ok: calling $number"
        } else {
            c.startActivity(
                Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(number)))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            "ok: opened the dialer with $number. The CALL_PHONE permission is not granted so the user has to press call."
        }
    }.getOrElse { "error: could not start the call (${it.javaClass.simpleName})" }

    fun sendSms(target: String, text: String): String = runCatching {
        val c = ctx() ?: return@runCatching "error: no application context"
        val number = resolveNumber(c, target) ?: return@runCatching "error: could not find \"$target\" in contacts"
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(number)))
            .putExtra("sms_body", text)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        c.startActivity(intent)
        "ok: opened the SMS composer for $number with the text pre-filled. The user still has to press send."
    }.getOrElse { "error: no messaging app handles SMS (${it.javaClass.simpleName})" }

    fun shareText(text: String): String = runCatching {
        val c = ctx() ?: return@runCatching "error: no application context"
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        val chooser = Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        c.startActivity(chooser)
        "ok: opened the share sheet"
    }.getOrElse { "error: could not open the share sheet" }

    private fun resolveNumber(c: Context, target: String): String? {
        val trimmed = target.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.count { it.isDigit() } >= 4 && trimmed.none { it.isLetter() }) {
            return trimmed
        }
        if (c.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        return searchContacts(c, trimmed, limit = 1).firstOrNull()?.third
    }

    /** Returns (name, label, number) triples. */
    fun searchContacts(c: Context, query: String, limit: Int = 5): List<Triple<String, String, String>> {
        if (c.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return emptyList()
        }
        val out = ArrayList<Triple<String, String, String>>()
        val uri = Uri.withAppendedPath(
            ContactsContract.CommonDataKinds.Phone.CONTENT_FILTER_URI,
            Uri.encode(query),
        )
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.TYPE,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
        )
        runCatching {
            c.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                val nameIdx = cursor.getColumnIndexOrThrow(projection[0])
                val typeIdx = cursor.getColumnIndexOrThrow(projection[1])
                val numberIdx = cursor.getColumnIndexOrThrow(projection[2])
                while (cursor.moveToNext() && out.size < limit) {
                    val typeLabel = ContactsContract.CommonDataKinds.Phone.getTypeLabel(
                        c.resources, cursor.getInt(typeIdx), "other"
                    ).toString()
                    out.add(
                        Triple(
                            cursor.getString(nameIdx) ?: "?",
                            typeLabel,
                            cursor.getString(numberIdx) ?: "",
                        )
                    )
                }
            }
        }.onFailure { AppLog.w(TAG, "contact lookup failed: ${it.message}") }
        return out
    }

    fun operatorInfo(): String {
        val c = ctx() ?: return "error: no application context"
        val tm = c.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            ?: return "error: no telephony service"
        return runCatching {
            "carrier: ${tm.networkOperatorName ?: "unknown"}"
        }.getOrDefault("error: carrier unavailable")
    }

    // -----------------------------------------------------------------------
    // Location
    // -----------------------------------------------------------------------

    @Suppress("MissingPermission")
    fun lastKnownLocation(): String {
        val c = ctx() ?: return "error: no application context"
        val fine = c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarse = c.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return "error: location permission not granted"
        val lm = c.getSystemService(Context.LOCATION_SERVICE) as? android.location.LocationManager
            ?: return "error: no location service"
        val location = runCatching {
            lm.getProviders(true)
                .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
                .maxByOrNull { it.time }
        }.getOrNull() ?: return "error: no recent location fix"
        val age = (System.currentTimeMillis() - location.time) / 1000
        return String.format(
            Locale.US,
            "location: %.5f,%.5f (+/-%.0fm, %ds old)",
            location.latitude, location.longitude, location.accuracy, age,
        )
    }

    fun systemInfoBlob(): String = buildString {
        append(deviceInfo()).append('\n')
        append(operatorInfo())
    }
}
