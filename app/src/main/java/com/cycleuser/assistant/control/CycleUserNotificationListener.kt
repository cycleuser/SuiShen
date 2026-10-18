package com.cycleuser.assistant.control

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.cycleuser.assistant.util.AppLog
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/** One notification, flattened. */
data class NotificationEntry(
    val packageName: String,
    val appLabel: String,
    val title: String,
    val text: String,
    val postedAt: Long,
    val ongoing: Boolean,
    val key: String,
) {
    fun render(): String {
        val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(postedAt))
        return "[$time] $appLabel: $title" + if (text.isNotBlank()) " - $text" else ""
    }
}

/**
 * The agent's ears.
 *
 * Keeps a bounded history of what was posted recently so the model can answer
 * "what did I miss" without the user having to open anything.
 */
class CycleUserNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        activeKeys.clear()
        AppLog.i("notif", "notification listener connected")
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        AppLog.w("notif", "notification listener disconnected")
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val n = sbn ?: return
        if (n.packageName == packageName) return
        val entry = flatten(n) ?: return
        synchronized(recent) {
            recent.addFirst(entry)
            while (recent.size > 60) recent.removeLast()
        }
        activeKeys.add(n.key)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val n = sbn ?: return
        activeKeys.remove(n.key)
    }

    private fun flatten(sbn: StatusBarNotification): NotificationEntry? {
        val extras = sbn.notification?.extras ?: return null
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = (extras.getCharSequence(Notification.EXTRA_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT))?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return null
        val label = runCatching {
            val pm = packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(sbn.packageName, 0)).toString()
        }.getOrDefault(sbn.packageName)
        return NotificationEntry(
            packageName = sbn.packageName,
            appLabel = label,
            title = title,
            text = text,
            postedAt = sbn.postTime,
            ongoing = sbn.isOngoing,
            key = sbn.key,
        )
    }

    /** Dismisses everything dismissable. */
    fun dismissAll(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return 0
        var dismissed = 0
        val active = runCatching { activeNotifications }.getOrNull().orEmpty()
        for (n in active) {
            if (n.isOngoing) continue
            if (runCatching { cancelNotification(n.key) }.isSuccess) dismissed++
        }
        return dismissed
    }

    companion object {
        @Volatile
        var instance: CycleUserNotificationListener? = null
            private set

        private val recent = ArrayDeque<NotificationEntry>()
        private val activeKeys = HashSet<String>()

        val isRunning: Boolean
            get() = instance != null

        fun recentNotifications(limit: Int = 10): List<NotificationEntry> =
            synchronized(recent) { recent.take(limit) }

        fun clear() = synchronized(recent) { recent.clear() }

        fun hasAccess(context: Context): Boolean {
            val enabled = NotificationManagerCompatSafe.enabledPackages(context)
            return enabled.contains(context.packageName)
        }

        fun openAccessSettings(context: Context) {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(intent) }
        }

        fun component(): ComponentName =
            ComponentName("com.cycleuser.assistant", CycleUserNotificationListener::class.java.name)
    }
}

/** Avoids pulling in the whole androidx.core notification compat surface. */
private object NotificationManagerCompatSafe {
    fun enabledPackages(context: Context): Set<String> {
        val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
            ?: return emptySet()
        return flat.split(':')
            .mapNotNull { ComponentName.unflattenFromString(it)?.packageName }
            .toSet()
    }
}
