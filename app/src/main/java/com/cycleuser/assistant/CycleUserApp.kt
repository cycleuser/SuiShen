package com.cycleuser.assistant

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.cycleuser.assistant.agent.AgentRuntime
import com.cycleuser.assistant.control.AppContextHolder
import com.cycleuser.assistant.util.AppLog
import com.cycleuser.assistant.util.MemoryStore
import com.cycleuser.assistant.util.Prefs
import com.cycleuser.assistant.util.Speaker

class CycleUserApp : Application() {

    lateinit var prefs: Prefs
        private set

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        AppContextHolder.context = this
        AppLog.setVerbose(prefs.verboseLog)
        MemoryStore.init(this)
        AgentRuntime.init(this, prefs)
        if (prefs.speakReplies) Speaker.init(this)
        createChannels()
        AppLog.i("app", "CycleUser started, native library: ${com.cycleuser.assistant.llm.LlamaNative.loaded}")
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
    }

    companion object {
        const val CHANNEL_AGENT = "agent"
    }
}
