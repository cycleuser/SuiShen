package com.cycleuser.suishen.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import com.cycleuser.suishen.R
import com.cycleuser.suishen.SuiShenApp
import com.cycleuser.suishen.ui.ReaderActivity
import com.cycleuser.suishen.util.AppLog
import com.cycleuser.suishen.util.Narration

/**
 * The transport buttons for a book being read out loud.
 *
 * Reading aloud used to stop with the screen it started on: leaving the reader -
 * to answer a message, to put the phone in a pocket - silenced the book, and the
 * only way back was to unlock, find the app and press the pill again. This service
 * keeps the reading visible where Android already puts playback: one ongoing
 * notification with previous, play/pause, next and stop, and a media session so a
 * headset button and the lock screen do the same thing.
 *
 * It holds no state of its own. [Narration] is the book being spoken, owned by the
 * reading screen; this is the remote control plugged into it, and it goes away
 * when the reader lets go.
 *
 * The foreground service is also what makes the reading survive being backgrounded
 * at all: without one, the process is frozen seconds after the screen goes off and
 * a chapter stops halfway through for no reason a reader can see.
 */
class NarrationService : Service() {

    private var session: MediaSession? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        session = MediaSession(this, "suishen-narration").apply {
            setFlags(
                MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                    MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS,
            )
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = transport(ACTION_PLAY)
                override fun onPause() = transport(ACTION_PLAY)
                override fun onSkipToNext() = transport(ACTION_NEXT)
                override fun onSkipToPrevious() = transport(ACTION_PREVIOUS)
                override fun onStop() = transport(ACTION_STOP)
            })
            isActive = true
        }
        Narration.onChanged = { publish() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY, ACTION_NEXT, ACTION_PREVIOUS, ACTION_STOP -> transport(intent.action!!)
            else -> publish()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (Narration.onChanged != null) Narration.onChanged = null
        session?.runCatching { isActive = false }
        session?.release()
        session = null
        super.onDestroy()
    }

    /** One transport command, from a button on the notification or a headset. */
    private fun transport(action: String) {
        val control = Narration.control
        if (control == null || !control.open) {
            stopSelf()
            return
        }
        when (action) {
            ACTION_PLAY -> control.toggle()
            ACTION_NEXT -> control.skip(1)
            ACTION_PREVIOUS -> control.skip(-1)
            ACTION_STOP -> {
                control.close()
                stopSelf()
                return
            }
        }
        publish()
    }

    /** Redraw the notification and the media session from what is being spoken. */
    private fun publish() {
        val control = Narration.control
        if (control == null || !control.open) {
            stopForegroundCompat()
            stopSelf()
            return
        }
        val notification = build(control)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
        runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
        }.onFailure { AppLog.w(TAG, "could not enter the foreground: ${it.message}") }
        publishSession(control)
    }

    private fun publishSession(control: Narration.Control) {
        val session = session ?: return
        session.setMetadata(
            android.media.MediaMetadata.Builder()
                .putString(android.media.MediaMetadata.METADATA_KEY_TITLE, control.line)
                .putString(android.media.MediaMetadata.METADATA_KEY_ARTIST, control.title)
                .build(),
        )
        val actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_STOP
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(actions)
                .setState(
                    if (control.playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                    0L,
                    1f,
                )
                .build(),
        )
    }

    private fun build(control: Narration.Control): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, ReaderActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        fun action(action: String, id: Int) = PendingIntent.getService(
            this,
            id,
            Intent(this, NarrationService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val playLabel = if (control.playing) R.string.narration_pause else R.string.narration_play
        val playIcon = if (control.playing) R.drawable.ic_narration_pause else R.drawable.ic_narration_play
        return Notification.Builder(this, SuiShenApp.CHANNEL_NARRATION)
            .setContentTitle(control.title)
            .setContentText(control.line)
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(session?.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2),
            )
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(Notification.PRIORITY_LOW)
            .addAction(
                R.drawable.ic_skip_previous,
                getString(R.string.narration_previous),
                action(ACTION_PREVIOUS, 3),
            )
            .addAction(playIcon, getString(playLabel), action(ACTION_PLAY, 4))
            .addAction(
                R.drawable.ic_skip_next,
                getString(R.string.narration_next),
                action(ACTION_NEXT, 5),
            )
            .addAction(
                R.drawable.ic_close,
                getString(R.string.narration_stop),
                action(ACTION_STOP, 6),
            )
            .build()
    }

    private fun stopForegroundCompat() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    companion object {
        private const val TAG = "narration"
        private const val NOTIFICATION_ID = 4712
        const val ACTION_PLAY = "com.cycleuser.suishen.NARRATE_PLAY"
        const val ACTION_PREVIOUS = "com.cycleuser.suishen.NARRATE_PREVIOUS"
        const val ACTION_NEXT = "com.cycleuser.suishen.NARRATE_NEXT"
        const val ACTION_STOP = "com.cycleuser.suishen.NARRATE_STOP"

        fun start(context: Context) {
            val intent = Intent(context, NarrationService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, NarrationService::class.java))
        }
    }
}
