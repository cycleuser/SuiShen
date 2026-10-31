package com.cycleuser.suishen

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.cycleuser.suishen.agent.AgentRuntime
import com.cycleuser.suishen.control.AppContextHolder
import com.cycleuser.suishen.util.AppLog
import com.cycleuser.suishen.util.MemoryStore
import com.cycleuser.suishen.util.Prefs
import com.cycleuser.suishen.util.Speaker

class SuiShenApp : Application() {

    lateinit var prefs: Prefs
        private set

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        AppContextHolder.context = this
        AppLog.setVerbose(prefs.verboseLog)
        MemoryStore.init(this)
        AgentRuntime.init(this, prefs)
        applyNightMode()
        if (prefs.speakReplies) Speaker.init(this)
        createChannels()
        AppLog.i("app", "SuiShen started, native library: ${com.cycleuser.suishen.llm.LlamaNative.loaded}")
    }

    /** The app theme: follow the system by default, or set light/dark by hand. */
    fun applyNightMode() {
        androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(
            when (prefs.appNightMode) {
                1 -> androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_NO
                2 -> androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES
                else -> androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            },
        )
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_AGENT,
            getString(R.string.service_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.service_title)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
        // A book being read aloud is the second ongoing notification, and it is
        // the one a user actually taps: low so it never chimes on every sentence,
        // never badged because a chapter is not a message.
        val narration = NotificationChannel(
            CHANNEL_NARRATION,
            getString(R.string.narration_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.narration_channel_description)
            setShowBadge(false)
        }
        manager.createNotificationChannel(narration)
    }

    companion object {
        const val CHANNEL_AGENT = "agent"
        const val CHANNEL_NARRATION = "narration"
    }
}
