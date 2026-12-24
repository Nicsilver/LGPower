package com.nic.lgpower

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.View
import android.view.View.MeasureSpec.EXACTLY
import android.view.ViewGroup
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The round d-pad of a layout: the whole ring answers, a quarter per arrow, with OK in the
 * middle. It draws itself as the largest circle its bounds hold.
 */
@SuppressLint("ViewConstructor")
class DialView(
    private val ui: LayoutUi,
    private val okDp: Int,
    private val arrowDp: Int,
    private val okShare: Float = 0.45f
) : ViewGroup(ui.context) {

    private val highlight = DpadHighlightView(ui.context, highlightColor(ui.theme))
    private val holds = Arrow.values().map { ui.actions.arrow(it) }
    private val icons = intArrayOf(R.drawable.ic_arrow_up, R.drawable.ic_arrow_right,
        R.drawable.ic_arrow_down, R.drawable.ic_arrow_left)
    private val labels = arrayOf("Up", "Right", "Down", "Left")
    private val arrows = Arrow.values().map { a ->
        ui.icon(icons[a.ordinal]).apply {
            contentDescription = labels[a.ordinal]
            // Touches go to the ring; this is the screen reader's way in
            setOnClickListener { holds[a.ordinal].down(); holds[a.ordinal].up() }
        }
    }
    private val ok = ui.text("OK", 17f, bold = true).apply {
        background = ui.oval(ui.theme.dpadOkBg)
        ui.tap(this, null, 0.82f) { ui.actions.ok() }
    }
    private var held: Arrow? = null
    private var finger = -1

    init {
        background = ui.oval(ui.theme.dpadRingBg)
        addView(highlight)
        arrows.forEach { addView(it) }
        addView(ok)
    }

    private fun exactly(px: Int) = MeasureSpec.makeMeasureSpec(px, EXACTLY)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = min(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
        setMeasuredDimension(size, size)
        highlight.measure(exactly(size), exactly(size))
        val arrow = exactly(ui.dp(arrowDp))
        arrows.forEach { it.measure(arrow, arrow) }
        val okSize = min(ui.dp(okDp), (size * okShare).roundToInt())
        ok.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, okSize * 0.2f)
        ok.measure(exactly(okSize), exactly(okSize))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val size = r - l
        val c = size / 2
        highlight.layout(0, 0, size, size)
        // Halfway between the edge of OK and the edge of the circle
        val out = (size / 2 + ok.measuredWidth / 2) / 2
        arrows.forEachIndexed { i, v ->
            val dx = intArrayOf(0, out, 0, -out)[i]
            val dy = intArrayOf(-out, 0, out, 0)[i]
            place(v, c + dx, c + dy)
        }
        place(ok, c, c)
    }

    private fun place(v: View, x: Int, y: Int) {
        val left = x - v.measuredWidth / 2
        val top = y - v.measuredHeight / 2
        v.layout(left, top, left + v.measuredWidth, top + v.measuredHeight)
    }

    private fun onRing(e: MotionEvent): Boolean {
        val d = hypot(e.x - width / 2f, e.y - height / 2f)
        return d <= width / 2f && d > ok.width / 2f
    }

    override fun onInterceptTouchEvent(ev: MotionEvent) = ev.actionMasked == MotionEvent.ACTION_DOWN && onRing(ev)

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!onRing(event)) return false
                val a = dialArrow(event.x - width / 2f, event.y - height / 2f)
                held = a
                finger = event.getPointerId(0)
                highlight.sector = a.ordinal; highlight.invalidate()
                arrows[a.ordinal].animatePress(true)
                holds[a.ordinal].down()
            }
            // Another finger lying on the ring must not keep the arrow repeating
            MotionEvent.ACTION_POINTER_UP -> if (event.getPointerId(event.actionIndex) == finger) release()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> release()
        }
        return true
    }

    private fun release() {
        val a = held ?: return
        held = null
        highlight.sector = -1; highlight.invalidate()
        arrows[a.ordinal].animatePress(false)
        holds[a.ordinal].up()
    }
}
