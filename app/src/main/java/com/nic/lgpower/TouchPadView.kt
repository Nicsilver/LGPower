package com.nic.lgpower

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import kotlin.math.min

/**
 * The whole surface is one control: a quick tap anywhere is OK, a swipe is an arrow that repeats
 * while the finger stays down, and a finger left lying on it sends nothing until it swipes.
 */
@SuppressLint("ViewConstructor")
class TouchPadView(private val ui: LayoutUi) : View(ui.context) {

    // How far the lit arrow is into the pulse of a repeated step
    private var bump = 0f
    private val beat = ValueAnimator.ofFloat(0f, 1f, 0f).apply {
        duration = PULSE_MS
        addUpdateListener { bump = it.animatedValue as Float; invalidate() }
    }
    private val holds = Arrow.values().map { ui.actions.arrow(it) { beat.start() } }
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
    private var look = lookOf(shown)
    private var fade: ValueAnimator? = null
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
        decide(touchGesture(event.getX(i) - startX, event.getY(i) - startY, event.eventTime - downAt, lifted, slop))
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
        if (what == shown) return
        shown = what
        val from = look
        val to = lookOf(what)
        fade?.cancel()
        // The system's animator scale applies, so with animations off this is a plain switch
        fade = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (what == TouchGesture.Waiting) FADE_MS else LIGHT_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val t = it.animatedValue as Float
                look = FloatArray(to.size) { i -> from[i] + (to[i] - from[i]) * t }
                invalidate()
            }
            start()
        }
    }

    /**
     * How [what] is drawn: each arrow's strength and size, then OK's strength and size and the
     * hint's strength.
     */
    private fun lookOf(what: TouchGesture): FloatArray {
        val lit = (what as? TouchGesture.Swipe)?.arrow?.ordinal
        val rest = what == TouchGesture.Resting
        val answered = lit != null || what == TouchGesture.Ok
        val idleArrow = if (answered) 0.22f else if (rest) 0.3f else 0.48f
        return FloatArray(LOOK_SIZE).also { out ->
            repeat(4) { i ->
                out[i] = if (i == lit) 1f else idleArrow
                out[4 + i] = if (i == lit) GROWN else 1f
            }
            out[OK_TONE] = if (lit != null) 0.35f else if (rest) 0.6f else 1f
            out[OK_SCALE] = if (what == TouchGesture.Ok) GROWN else 1f
            out[HINT_TONE] = if (answered) 0.4f else if (rest) 0.6f else 1f
        }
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
        fade?.cancel()
        beat.cancel()
        super.onDetachedFromWindow()
    }

    private fun shade(amount: Float) = ColorUtil.mix(ui.theme.dpadRingBg, ui.theme.primaryText, amount)

    private fun sp(value: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val size = ui.dp(34)
        val half = size / 2
        val across = ui.dp(18)
        val down = ui.dp(22)
        val left = arrayOf(cx.toInt() - half, width - across - size, cx.toInt() - half, across)
        val top = arrayOf(down, cy.toInt() - half, height - down - size, cy.toInt() - half)
        val lit = (shown as? TouchGesture.Swipe)?.arrow?.ordinal
        arrows.forEachIndexed { i, arrow ->
            val scale = look[4 + i] + if (i == lit) PULSE * bump else 0f
            arrow.setTint(shade(look[i]))
            arrow.setBounds(left[i], top[i], left[i] + size, top[i] + size)
            canvas.save()
            canvas.scale(scale, scale, arrow.bounds.exactCenterX(), arrow.bounds.exactCenterY())
            arrow.draw(canvas)
            canvas.restore()
        }
        words(canvas, cx, cy)
    }

    private fun words(canvas: Canvas, cx: Float, cy: Float) {
        val title = sp(34f) * 1.3f
        val line = sp(17f) * 1.5f
        var y = cy - (title + 2 * line) / 2
        fun baseline(top: Float, tall: Float) = top + tall / 2 - (paint.ascent() + paint.descent()) / 2
        paint.textSize = sp(34f) * look[OK_SCALE]
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.color = shade(look[OK_TONE])
        canvas.drawText("OK", cx, baseline(y, title), paint)
        y += title
        paint.textSize = sp(17f)
        paint.typeface = Typeface.DEFAULT
        paint.color = ColorUtil.mix(ui.theme.dpadRingBg, ui.theme.secondaryText, look[HINT_TONE])
        listOf("Tap anywhere", "Swipe to move").forEach {
            canvas.drawText(it, cx, baseline(y, line), paint)
            y += line
        }
    }

    private companion object {
        const val FEEDBACK_MS = 220L
        const val LIGHT_MS = 120L
        const val FADE_MS = 200L
        const val PULSE_MS = 110L
        const val GROWN = 1.25f
        const val PULSE = 0.12f
        const val OK_TONE = 8
        const val OK_SCALE = 9
        const val HINT_TONE = 10
        const val LOOK_SIZE = 11
    }
}
