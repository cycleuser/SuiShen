package com.cycleuser.assistant.control

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.Toast
import com.cycleuser.assistant.R
import com.cycleuser.assistant.agent.AgentRuntime
import com.cycleuser.assistant.ui.MainActivity
import com.cycleuser.assistant.util.AppLog
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The floating bubble: a way to reach the agent without leaving the app you are in.
 *
 * Tapping opens the chat (pre-focused) rather than a second input box, so there is
 * exactly one conversation and no chance of the two views disagreeing. Dragging
 * moves it, and it snaps to whichever edge it was dropped nearest.
 */
object OverlayBubble {

    private const val TAG = "bubble"
    private const val SIZE_DP = 52

    private var view: View? = null
    private var params: WindowManager.LayoutParams? = null

    val isShowing: Boolean get() = view != null

    @SuppressLint("ClickableViewAccessibility")
    fun show(context: Context) {
        if (view != null) return
        val manager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (manager == null) {
            AppLog.w(TAG, "no window manager")
            return
        }

        val density = context.resources.displayMetrics.density
        val size = (SIZE_DP * density).roundToInt()

        val bubble = ImageView(context).apply {
            setImageResource(R.drawable.ic_bubble)
            setBackgroundResource(R.drawable.bg_bubble)
            val pad = (14 * density).roundToInt()
            setPadding(pad, pad, pad, pad)
            contentDescription = context.getString(R.string.bubble_hint)
            alpha = 0.92f
        }

        val layoutParams = WindowManager.LayoutParams(
            size,
            size,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = (context.resources.displayMetrics.heightPixels * 0.42f).roundToInt()
        }

        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var dragged = false
        val slop = (8 * density)

        bubble.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = layoutParams.x
                    startY = layoutParams.y
                    touchX = event.rawX
                    touchY = event.rawY
                    dragged = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - touchX
                    val dy = event.rawY - touchY
                    if (abs(dx) > slop || abs(dy) > slop) dragged = true
                    layoutParams.x = startX + dx.roundToInt()
                    layoutParams.y = startY + dy.roundToInt()
                    runCatching { manager.updateViewLayout(bubble, layoutParams) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragged) {
                        onTap(context)
                    } else {
                        snapToEdge(context, manager, bubble, layoutParams, size)
                    }
                    true
                }
                else -> false
            }
        }

        val added = runCatching { manager.addView(bubble, layoutParams) }
        added.onFailure {
            AppLog.w(TAG, "could not add the bubble: ${it.message}")
            Toast.makeText(
                context,
                "Floating bubble permission is missing.",
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        view = bubble
        params = layoutParams
        AppLog.i(TAG, "bubble shown")
    }

    private fun snapToEdge(
        context: Context,
        manager: WindowManager,
        bubble: View,
        layoutParams: WindowManager.LayoutParams,
        size: Int,
    ) {
        val width = context.resources.displayMetrics.widthPixels
        layoutParams.x = if (layoutParams.x + size / 2 < width / 2) 0 else width - size
        runCatching { manager.updateViewLayout(bubble, layoutParams) }
    }

    private fun onTap(context: Context) {
        if (AgentRuntime.busy) {
            AgentRuntime.cancel()
            Toast.makeText(context, "stopped", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        runCatching { context.startActivity(intent) }
            .onFailure { AppLog.w(TAG, "could not open the app: ${it.message}") }
    }

    fun hide(context: Context) {
        val bubble = view ?: return
        val manager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        runCatching { manager?.removeView(bubble) }
            .onFailure { AppLog.w(TAG, "could not remove the bubble: ${it.message}") }
        view = null
        params = null
        AppLog.i(TAG, "bubble hidden")
    }
}
