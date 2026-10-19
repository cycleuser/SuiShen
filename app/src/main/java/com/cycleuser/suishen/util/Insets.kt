package com.cycleuser.suishen.util

import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * Keeps content out from under the system bars.
 *
 * Android 15 draws every app edge to edge when it targets API 35, and an app that
 * ignores that ends up with its toolbar behind the status bar - where taps are
 * swallowed by the bar and nothing responds. Measured on this phone: the reader's
 * play button was unreachable until this padding was added.
 */
object Insets {
    fun apply(view: View) {
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(view)
    }
}
