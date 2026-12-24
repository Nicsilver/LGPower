package com.nic.lgpower

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import kotlin.math.min

/**
 * The whole surface is one control: a quick tap anywhere is OK, a swipe is an arrow that repeats
 * while the finger stays down, and a finger left lying on it sends nothing until it swipes.
 */
@SuppressLint("ViewConstructor")
class TouchPadView(private val ui: LayoutUi) : View(ui.context) {

    private val holds = Arrow.values().map { ui.actions.arrow(it) }
    private val arrows = intArrayOf(R.drawable.ic_arrow_up, R.drawable.ic_arrow_right,
        R.drawable.ic_arrow_down, R.drawable.ic_arrow_left)
        .map { ContextCompat.getDrawable(ui.context, it)!!.mutate() }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val slop = ui.px(20f)

    private var finger = -1
    private var startX = 0f
    private var startY = 0f
    private var downAt = 0L
    private var gesture: TouchGesture = TouchGesture.Waiting
    private var held: HoldKey? = null

    // What is drawn outlives the finger for a moment, or a flick would not be seen
    private var shown: TouchGesture = TouchGesture.Waiting
    private var shownX = 0f
    private var shownY = 0f
    private val clearShown = Runnable { show(TouchGesture.Waiting) }
    private val rest = Runnable { decide(touchGesture(0f, 0f, TAP_MS, false, slop)) }

    init {
        background = ui.rounded(ui.theme.dpadRingBg, 36f)
        contentDescription = "Touch pad. Tap for OK, swipe to move"
        // Only a screen reader or a keyboard reaches these: touches are read in onTouchEvent
        setOnClickListener { ui.actions.ok() }
        listOf("Up", "Right", "Down", "Left").forEachIndexed { i, label ->
            ViewCompat.addAccessibilityAction(this, label) { _, _ -> holds[i].down(); holds[i].up(); true }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // The layout sits in a scroll view that would otherwise take a vertical swipe
                parent.requestDisallowInterceptTouchEvent(true)
                finger = event.getPointerId(0)
                startX = event.x
                startY = event.y
                downAt = event.eventTime
                gesture = TouchGesture.Waiting
                shownX = event.x
                shownY = event.y
                show(TouchGesture.Waiting)
                postDelayed(rest, TAP_MS)
            }
            MotionEvent.ACTION_MOVE -> {
                val i = event.findPointerIndex(finger)
                if (i < 0) return true
                read(event, i, lifted = false)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                if (event.getPointerId(event.actionIndex) != finger) return true
                read(event, event.actionIndex, lifted = true)
                release()
            }
            MotionEvent.ACTION_CANCEL -> {
                release()
                show(TouchGesture.Waiting)
            }
        }
        return true
    }

    private fun read(event: MotionEvent, i: Int, lifted: Boolean) {
        if (decided()) return
        val x = event.getX(i)
        val y = event.getY(i)
        shownX = x
        shownY = y
        if (gesture == TouchGesture.Resting) invalidate()
        decide(touchGesture(x - startX, y - startY, event.eventTime - downAt, lifted, slop))
    }

    private fun decided() = gesture == TouchGesture.Ok || gesture is TouchGesture.Swipe

    private fun decide(now: TouchGesture) {
        if (now == gesture || decided() || finger < 0) return
        gesture = now
        removeCallbacks(rest)
        when (now) {
            is TouchGesture.Swipe -> held = holds[now.arrow.ordinal].also { it.down() }
            TouchGesture.Ok -> ui.actions.ok()
            else -> {}
        }
        show(now)
    }

    private fun release() {
        removeCallbacks(rest)
        finger = -1
        held?.up()
        held = null
        if (shown == TouchGesture.Resting) show(TouchGesture.Waiting) else postDelayed(clearShown, FEEDBACK_MS)
    }

    private fun show(what: TouchGesture) {
        removeCallbacks(clearShown)
        shown = what
        invalidate()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        // Android honours at most 200 dp of exclusion height per edge, so it goes where a thumb swipes most
        val tall = min(ui.dp(200), height)
        val from = (height * 3 / 4 - tall / 2).coerceIn(0, height - tall)
        ViewCompat.setSystemGestureExclusionRects(this,
            if (ui.live) listOf(Rect(0, from, width, from + tall)) else emptyList())
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(rest)
        held?.up()
        held = null
        super.onDetachedFromWindow()
    }

    private fun shade(amount: Float) = ColorUtil.mix(ui.theme.dpadRingBg, ui.theme.primaryText, amount)

    private fun sp(value: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val now = shown
        val size = ui.dp(34)
        val half = size / 2
        val across = ui.dp(18)
        val down = ui.dp(22)
        val left = arrayOf(cx.toInt() - half, width - across - size, cx.toInt() - half, across)
        val top = arrayOf(down, cy.toInt() - half, height - down - size, cy.toInt() - half)
        arrows.forEachIndexed { i, arrow ->
            val lit = now is TouchGesture.Swipe && now.arrow.ordinal == i
            arrow.setTint(if (lit) ui.theme.primaryText else shade(if (now == TouchGesture.Resting) 0.14f else 0.48f))
            arrow.setBounds(left[i], top[i], left[i] + size, top[i] + size)
            arrow.draw(canvas)
        }
        when (now) {
            TouchGesture.Waiting -> words(canvas, cx, cy, ui.theme.primaryText, hint = true)
            TouchGesture.Resting -> {
                words(canvas, cx, cy, shade(0.2f), hint = false)
                circle(canvas, shownX, shownY, ui.px(48f), shade(0.14f))
            }
            TouchGesture.Ok -> {
                circle(canvas, cx, cy, min(ui.px(74f), min(width, height) * 0.35f), ui.theme.btnAccentBg)
                bold(34f, ui.theme.btnAccentText)
                canvas.drawText("OK", cx, cy - (paint.ascent() + paint.descent()) / 2, paint)
                circle(canvas, shownX, shownY, ui.px(26f), shade(0.27f))
            }
            is TouchGesture.Swipe -> {
                canvas.save()
                canvas.rotate(90f * (now.arrow.ordinal - Arrow.RIGHT.ordinal), cx, cy)
                paint.color = shade(0.14f)
                paint.strokeWidth = ui.px(56f)
                paint.strokeCap = Paint.Cap.ROUND
                canvas.drawLine(cx - ui.px(57f), cy, cx + ui.px(17f), cy, paint)
                circle(canvas, cx + ui.px(51f), cy, ui.px(34f), ui.theme.btnAccentBg)
                canvas.restore()
            }
        }
    }

    private fun circle(canvas: Canvas, x: Float, y: Float, radius: Float, color: Int) {
        paint.color = color
        canvas.drawCircle(x, y, radius, paint)
    }

    private fun bold(size: Float, color: Int) {
        paint.textSize = sp(size)
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.color = color
    }

    private fun words(canvas: Canvas, cx: Float, cy: Float, okColor: Int, hint: Boolean) {
        val title = sp(34f) * 1.3f
        val line = sp(17f) * 1.5f
        var y = cy - (title + 2 * line) / 2
        fun baseline(top: Float, tall: Float) = top + tall / 2 - (paint.ascent() + paint.descent()) / 2
        bold(34f, okColor)
        canvas.drawText("OK", cx, baseline(y, title), paint)
        if (!hint) return
        y += title
        paint.textSize = sp(17f)
        paint.typeface = Typeface.DEFAULT
        paint.color = ui.theme.secondaryText
        listOf("Tap anywhere", "Swipe to move").forEach {
            canvas.drawText(it, cx, baseline(y, line), paint)
            y += line
        }
    }

    private companion object {
        const val FEEDBACK_MS = 220L
    }
}
