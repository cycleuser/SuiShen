package com.cycleuser.suishen.util

import android.content.Context
import com.cycleuser.suishen.service.NarrationService

/**
 * The book being read out loud, as seen from outside the reading screen.
 *
 * One book speaks at a time, so the state a notification, a lock screen and a
 * headset all need lives here instead of being threaded through constructors: the
 * reading screen attaches itself when it starts speaking, and anything that wants
 * to press a transport button calls through [control].
 *
 * It stays deliberately small. Nothing in here knows what a notification looks
 * like and nothing knows about the reading screen's views - the reader answers
 * for both sides, so a pause pressed in the notification tray and a tap on the
 * pill end in exactly the same place, with the highlight and the progress line
 * moving along with them.
 *
 * This exists because a book that stops the moment you leave the screen is not
 * really being read to you: you are being made to hold the phone.
 */
object Narration {

    /** The reading screen, for as long as it has something to say. */
    interface Control {
        /** Reading is in progress: playing, or paused with a place to come back to. */
        val open: Boolean
        val playing: Boolean

        /** What is being read, for the line a notification shows first. */
        val title: String

        /** Where in it, in words: the sentence being spoken. */
        val line: String

        fun toggle()

        /** Move the needle by whole sentences; negative goes back. */
        fun skip(delta: Int)

        /** Stop for good, forgetting the place. */
        fun close()
    }

    @Volatile
    var control: Control? = null
        private set

    /** Set by the service while it is alive: something above just changed. */
    @Volatile
    var onChanged: (() -> Unit)? = null

    fun attach(what: Control) {
        control = what
        onChanged?.invoke()
    }

    /** Say again, without attaching: the state moved on its own. */
    fun update() {
        onChanged?.invoke()
    }

    /** The reader is finished with it, and the notification goes with it. */
    fun detach(context: Context) {
        control = null
        onChanged = null
        NarrationService.stop(context)
    }
}
