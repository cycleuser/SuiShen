package com.cycleuser.assistant.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.cycleuser.assistant.CycleUserApp
import com.cycleuser.assistant.R
import com.cycleuser.assistant.selftest.SelfTest
import com.cycleuser.assistant.ui.MainActivity
import com.cycleuser.assistant.util.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps the process (and therefore the loaded model) alive while a task runs.
 *
 * Without it Android freezes the app a few seconds after the screen turns off,
 * which is exactly when a long local generation is most likely to be running.
 *
 * It also hosts the headless self-test, so `adb shell am start-foreground-service
 * -n <pkg>/.service.AgentService --es action selftest` can verify a build on a
 * locked device with no UI at all.
 */
class AgentService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AppLog.i(TAG, "service created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: intent?.getStringExtra(EXTRA_ACTION)
        if (action == ACTION_STOP) {
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }
        startInForeground()

        if (action == ACTION_SELFTEST) {
            val prefs = (application as? CycleUserApp)?.prefs
            if (prefs == null) {
                AppLog.w(TAG, "self-test requested but the app object is not ready")
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            scope.launch {
                AppLog.i(TAG, "headless self-test starting")
                val report = runCatching { SelfTest.run(applicationContext, prefs) }
                report.onSuccess { AppLog.i(TAG, "headless self-test finished") }
                    .onFailure { AppLog.e(TAG, "headless self-test crashed", it) }
                stopForegroundCompat()
                stopSelf()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        AppLog.i(TAG, "service destroyed")
        scope.cancel()
        super.onDestroy()
    }

    private fun startInForeground() {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getBroadcast(
            this,
            1,
            Intent(this, StopReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )

        val notification: Notification = NotificationCompat.Builder(this, CycleUserApp.CHANNEL_AGENT)
            .setContentTitle(getString(R.string.service_title))
            .setContentText(getString(R.string.service_text))
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, getString(R.string.service_stop), stop)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
        }.onFailure { AppLog.w(TAG, "could not enter the foreground: ${it.message}") }
    }

    private fun stopForegroundCompat() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    /** The "Stop" button on the notification. */
    class StopReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            context.stopService(Intent(context, AgentService::class.java))
        }
    }

    companion object {
        private const val TAG = "service"
        private const val NOTIFICATION_ID = 4711
        const val EXTRA_ACTION = "action"
        const val ACTION_STOP = "com.cycleuser.assistant.STOP"
        const val ACTION_SELFTEST = "selftest"

        fun start(context: Context) {
            val intent = Intent(context, AgentService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /** Headless self-test, used by `scripts/selftest.sh` and CI. */
        fun runSelfTest(context: Context) {
            val intent = Intent(context, AgentService::class.java).setAction(ACTION_SELFTEST)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, AgentService::class.java))
        }
    }
}
