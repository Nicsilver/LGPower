package com.nic.lgpower

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Paint
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout

/**
 * A layout's volume slider, lying down or standing. Lying down, the number rides above the
 * thumb during a drag, where the thumb cannot cover it.
 */
@SuppressLint("ViewConstructor")
class LevelSlider(
    private val ui: LayoutUi,
    private val vertical: Boolean,
    radiusDp: Float,
    iconDp: Int,
    private val actions: LevelActions = ui.actions.volume,
    endPaddingDp: Int = 28
) : FrameLayout(ui.context), SliderTouch.Listener {

    private var level: Int? = null
    private var muted = false
    private var dragLevel: Int? = null
    private var pressedHalf: Boolean? = null
    private var pressedAtStart = false

    private val number = ui.text("", 22f, bold = true).apply { maxLines = 1 }
    private val muteIcon = ui.icon(R.drawable.ic_mute, ui.theme.primaryText).apply { visibility = GONE }
    private val readout = LinearLayout(ui.context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        addView(muteIcon, LinearLayout.LayoutParams(ui.dp(if (vertical) 24 else 28), ui.dp(if (vertical) 24 else 28))
            .also { it.marginEnd = ui.dp(if (vertical) 4 else 10) })
        addView(number)
    }

    private val bubble = ui.text("", 34f, ui.theme.btnAccentText, bold = true).apply {
        background = ui.rounded(ui.theme.btnAccentBg, 24f)
        visibility = GONE
    }

    private val track = object : FrameLayout(ui.context) {
        private val paint = Paint()

        override fun onInterceptTouchEvent(ev: MotionEvent) = true

        override fun onDraw(canvas: Canvas) {
            val shown = dragLevel ?: level ?: 0
            paint.color = if (muted) MUTED_FILL else FILL
            if (vertical) canvas.drawRect(0f, height * (1 - shown / 100f), width.toFloat(), height.toFloat(), paint)
            else canvas.drawRect(0f, 0f, width * shown / 100f, height.toFloat(), paint)
            val start = pressedHalf ?: return
            paint.color = highlightColor(ui.theme)
            val w = if (vertical) width.toFloat() else width / 2f
            val h = if (vertical) height / 2f else height.toFloat()
            val x = if (vertical || start) 0f else w
            val y = if (!vertical || start) 0f else h
            canvas.drawRect(x, y, x + w, y + h, paint)
        }
    }

    init {
        clipChildren = false
        track.setWillNotDraw(false)
        track.background = ui.rounded(ui.theme.pillBg, radiusDp)
        track.clipToOutline = true
        @Suppress("ClickableViewAccessibility")
        track.setOnTouchListener(SliderTouch(vertical, { actions.swipeEnabled() }, this))

        val down = ui.icon(R.drawable.ic_volume_down).apply {
            contentDescription = "Volume down"
            setOnClickListener { actions.step(false) }
        }
        val up = ui.icon(R.drawable.ic_volume_up).apply {
            contentDescription = "Volume up"
            setOnClickListener { actions.step(true) }
        }
        val size = ui.dp(iconDp)
        val pad = ui.dp(endPaddingDp)
        fun end(gravity: Int) = LayoutParams(size, size, gravity).also {
            if (vertical) { it.topMargin = pad; it.bottomMargin = pad } else { it.leftMargin = pad; it.rightMargin = pad }
        }
        track.addView(down, end(if (vertical) Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL else Gravity.LEFT or Gravity.CENTER_VERTICAL))
        track.addView(up, end(if (vertical) Gravity.TOP or Gravity.CENTER_HORIZONTAL else Gravity.RIGHT or Gravity.CENTER_VERTICAL))
        track.addView(readout, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        readout.setOnClickListener { if (muted) ui.actions.toggleMute() }

        addView(track, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        if (!vertical) addView(bubble, LayoutParams(ui.dp(92), ui.dp(72), Gravity.TOP or Gravity.LEFT))
        show()
    }

    fun render(level: Int?, muted: Boolean) {
        this.level = level
        this.muted = muted
        show()
    }

    // What the TV reports meanwhile is stored by render, but the finger's level stays on screen
    private fun show() {
        val shown = dragLevel ?: level
        number.text = shown?.toString() ?: ""
        muteIcon.visibility = if (muted) VISIBLE else GONE
        val lifted = dragLevel != null && !vertical
        readout.visibility = if (lifted) INVISIBLE else VISIBLE
        bubble.visibility = if (lifted) VISIBLE else GONE
        if (lifted && shown != null) {
            bubble.text = shown.toString()
            val w = ui.dp(92)
            bubble.translationX = (width * shown / 100f - w / 2f).coerceIn(0f, (width - w).coerceAtLeast(0).toFloat())
            bubble.translationY = -ui.px(84f)
        }
        readout.contentDescription = "Volume ${shown ?: "unknown"}" + if (muted) ", muted. Tap to unmute" else ""
        track.invalidate()
    }

    override fun onPressed(pos: Float?, length: Float) {
        pressedHalf = pos?.let { it < length / 2 }
        track.invalidate()
    }

    override fun onTap(pos: Float, length: Float) {
        when (levelTap(pos, length, vertical, muted, ui.px(48f))) {
            LevelTap.UNMUTE -> ui.actions.toggleMute()
            LevelTap.UP -> actions.step(true)
            LevelTap.DOWN -> actions.step(false)
        }
    }

    override fun onDrag(level: Int) {
        dragLevel = level
        show()
        actions.dragTo(level)
    }

    override fun onDragEnd(level: Int) {
        letGo(level)
        actions.dragEnd(level)
    }

    override fun onCancel(draggedTo: Int?) {
        if (draggedTo == null) return
        letGo(draggedTo)
        actions.dragCancel(draggedTo)
    }

    private fun letGo(level: Int) {
        dragLevel = null
        this.level = level
        show()
    }

    private companion object {
        const val FILL = 0x334FC3F7
        const val MUTED_FILL = 0x66888888
    }
}
