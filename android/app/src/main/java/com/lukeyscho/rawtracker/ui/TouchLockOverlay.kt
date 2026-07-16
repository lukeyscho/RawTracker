package com.lukeyscho.rawtracker.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.util.AttributeSet
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * Full-screen overlay that sits on top of the metrics UI while a run is
 * active. Consumes EVERY touch event so sweat, rain, or a thumb grab
 * cannot press anything underneath.
 *
 * (Volume-key controls are unaffected — they bypass the touch system
 * entirely and are handled in MainActivity.dispatchKeyEvent.)
 */
class TouchLockOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    init {
        // Transparent scrim; metrics remain fully readable through it.
        setBackgroundColor(Color.TRANSPARENT)
        isClickable = true   // ensure we claim the touch stream
        isFocusable = true
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        return true // ALWAYS consume everything — nothing reaches the UI below
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = true
}
