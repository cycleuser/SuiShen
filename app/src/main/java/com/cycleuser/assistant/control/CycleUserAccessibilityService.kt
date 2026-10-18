package com.cycleuser.assistant.control

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import com.cycleuser.assistant.util.AppLog

/**
 * The agent's hands and eyes.
 *
 * This is the only component with access to the accessibility tree; everything
 * else talks to it through [DeviceController]. The service itself stays dumb on
 * purpose, it just registers itself and keeps note of which app is in front.
 */
class CycleUserAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        AppLog.i("a11y", "accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val e = event ?: return
        when (e.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                DeviceController.updateForeground(
                    e.packageName?.toString(),
                    e.className?.toString(),
                )
                DeviceController.onScreenChanged()
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> DeviceController.onScreenChanged()
            else -> Unit
        }
    }

    override fun onInterrupt() {
        AppLog.w("a11y", "accessibility service interrupted")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        AppLog.w("a11y", "accessibility service unbound")
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        AppLog.w("a11y", "accessibility service destroyed")
        super.onDestroy()
    }

    companion object {
        @Volatile
        var instance: CycleUserAccessibilityService? = null
            private set

        val isRunning: Boolean
            get() = instance != null
    }
}
