package com.nic.lgpower

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Paint
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout

/** The standing channel pill: its upper half is channel up, its lower half channel down. */
@SuppressLint("ViewConstructor")
class ChannelRocker(private val ui: LayoutUi, iconDp: Int) : FrameLayout(ui.context), SliderTouch.Listener {

    private var pressedUp: Boolean? = null
    private val paint = Paint().apply { color = highlightColor(ui.theme) }

    init {
        setWillNotDraw(false)
        background = ui.rounded(ui.theme.pillBg, 999f)
        clipToOutline = true
        @Suppress("ClickableViewAccessibility")
        setOnTouchListener(SliderTouch(true, { false }, this))
        end(R.drawable.ic_channel_up, iconDp, Gravity.TOP, "Channel up", true)
        end(R.drawable.ic_channel_down, iconDp, Gravity.BOTTOM, "Channel down", false)
        addView(ui.text("CH", 22f, bold = true), LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
    }

    private fun end(icon: Int, iconDp: Int, edge: Int, label: String, up: Boolean) {
        val view = ui.icon(icon).apply {
            contentDescription = label
            // Touches go to the pill; this is the screen reader's way in
            setOnClickListener { ui.actions.channel(up) }
        }
        addView(view, LayoutParams(ui.dp(iconDp), ui.dp(iconDp), edge or Gravity.CENTER_HORIZONTAL)
            .also { it.topMargin = ui.dp(18); it.bottomMargin = ui.dp(18) })
    }

    override fun onInterceptTouchEvent(ev: MotionEvent) = true

    override fun onDraw(canvas: Canvas) {
        val up = pressedUp ?: return
        val half = height / 2f
        canvas.drawRect(0f, if (up) 0f else half, width.toFloat(), if (up) half else height.toFloat(), paint)
    }

    override fun onPressed(pos: Float?, length: Float) {
        pressedUp = pos?.let { it < length / 2 }
        invalidate()
    }

    override fun onTap(pos: Float, length: Float) = ui.actions.channel(pos < length / 2)
    override fun onDrag(level: Int) {}
    override fun onDragEnd(level: Int) {}
}
