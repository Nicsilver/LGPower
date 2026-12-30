package com.nic.lgpower

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat

private const val SHOWN_MS = 6_000L

/**
 * The line in the strip under the bottom row that says what just changed, with Undo. One box stays
 * while messages follow each other; only the words change.
 */
@SuppressLint("ViewConstructor")
class UndoBar(context: Context, private val theme: ThemeConfig) : LinearLayout(context) {

    private val text = TextView(context).apply {
        textSize = 14f
        setTextColor(theme.primaryText)
        setPadding(dpPx(16f), dpPx(8f), 0, dpPx(8f))
    }
    private val undo = TextView(context).apply {
        text = "Undo"
        textSize = 14f
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        setTextColor(theme.btnAccentBg)
        gravity = Gravity.CENTER
        minimumHeight = dpPx(44f)
        minimumWidth = dpPx(64f)
        setForegroundRipple(rippleColor(theme), 12f)
    }
    private var onUndo: (() -> Unit)? = null
    private val rise = Sprung<View>(this, floatProperty("rise", { it.translationY }, { v, y -> v.translationY = y }), 0.5f)
    private val goAway = Runnable { dismiss() }
    private var downY = 0f

    /** Told when the bar comes and goes, for whatever it lies over. */
    var onShowing: ((Boolean) -> Unit)? = null
    var showing = false
        private set

    init {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dpPx(44f)
        background = GradientDrawable().apply {
            setColor(ColorUtil.mix(theme.surfaceBg, theme.primaryText, 0.08f))
            cornerRadius = dpPx(14f).toFloat()
        }
        addView(text, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(undo, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        undo.setOnClickListener {
            it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
            val act = onUndo
            dismiss()
            act?.invoke()
        }
        ViewCompat.setAccessibilityLiveRegion(this, ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE)
        isClickable = true
        alpha = 0f
        visibility = INVISIBLE
    }

    /** [host] is where the bar lives; it grows upwards from its bottom edge. */
    fun addTo(host: FrameLayout, side: Int) {
        host.addView(this, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
            leftMargin = side
            rightMargin = side
            bottomMargin = dpPx(2f)
        })
    }

    fun show(message: String, onUndo: (() -> Unit)?, delay: Long = 0) {
        this.onUndo = onUndo
        undo.visibility = if (onUndo == null) GONE else VISIBLE
        removeCallbacks(goAway)
        postDelayed(goAway, SHOWN_MS + delay)
        if (showing) {
            // The box stays and the words cross over
            text.fadeTo(0f, then = {
                text.text = message
                text.fadeTo(1f)
            })
            return
        }
        showing = true
        text.text = message
        text.alpha = 1f
        visibility = VISIBLE
        if (BoardMotion.moves()) rise.set(dpPx(24f).toFloat()) else rise.set(0f)
        postScaled(delay) {
            if (!showing) return@postScaled
            onShowing?.invoke(true)
            rise.to(0f, BoardMotion.SETTLE)
            fadeTo(1f)
        }
    }

    fun dismiss() {
        removeCallbacks(goAway)
        if (!showing) return
        showing = false
        onUndo = null
        onShowing?.invoke(false)
        fadeTo(0f, then = { if (!showing) visibility = INVISIBLE })
    }

    // Swiping it down closes it
    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) downY = event.rawY
        return event.actionMasked == MotionEvent.ACTION_MOVE && event.rawY - downY > dpPx(12f)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> downY = event.rawY
            MotionEvent.ACTION_MOVE -> if (event.rawY - downY > dpPx(12f)) dismiss()
        }
        return true
    }
}
