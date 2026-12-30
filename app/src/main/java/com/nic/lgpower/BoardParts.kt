package com.nic.lgpower

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import kotlin.math.roundToInt

private val DECELERATE = DecelerateInterpolator()

fun View.dpPx(dp: Float) = (dp * resources.displayMetrics.density + 0.5f).toInt()

/** The system's animator speed, which our own delays and clocks have to follow too. */
fun animScale(context: Context): Float =
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)

fun View.postScaled(ms: Long, action: Runnable) = postDelayed(action, (ms * animScale(context)).toLong())

/**
 * Fades to [to] after [delay]. Unlike everything that travels or scales this stays when animations
 * are removed, so a change is still seen to happen. [each] hears of every step on the way.
 */
fun View.fadeTo(to: Float, delay: Long = 0, duration: Long = BoardMotion.FADE_MS, each: ((Float) -> Unit)? = null, then: Runnable? = null) {
    (getTag(R.id.board_fade) as? Choreographer.FrameCallback)?.let { Choreographer.getInstance().removeFrameCallback(it) }
    setTag(R.id.board_fade, null)
    animate().cancel()
    if (BoardMotion.moves()) {
        animate().setUpdateListener(each?.let { { _ -> it(alpha) } }).alpha(to).setStartDelay(delay).setDuration(duration).setInterpolator(DECELERATE)
            .withEndAction(then).start()
        return
    }
    val from = alpha
    var began = 0L
    val frames = object : Choreographer.FrameCallback {
        override fun doFrame(now: Long) {
            if (began == 0L) began = now
            val t = ((now - began) / 1_000_000f / BoardMotion.FADE_MS).coerceAtMost(1f)
            alpha = from + (to - from) * DECELERATE.getInterpolation(t)
            each?.invoke(alpha)
            if (t < 1f) Choreographer.getInstance().postFrameCallback(this) else then?.run()
        }
    }
    setTag(R.id.board_fade, frames)
    Choreographer.getInstance().postFrameCallback(frames)
}

/** One value on a spring. A new goal while it moves keeps the speed it has. */
class Sprung<T>(private val target: T, private val property: FloatPropertyCompat<T>, step: Float) {
    private val spring = SpringAnimation(target, property).setMinimumVisibleChange(step).also { it.spring = SpringForce() }
    var goal = property.getValue(target)
        private set
    val moving get() = spring.isRunning

    fun to(value: Float, how: BoardMotion.Spring, velocity: Float = 0f) {
        goal = value
        spring.spring.stiffness = how.stiffness
        spring.spring.dampingRatio = how.damping
        if (!spring.isRunning) {
            if (property.getValue(target) == value && velocity == 0f) return
            spring.setStartVelocity(velocity)
        }
        spring.animateToFinalPosition(value)
    }

    /**
     * From a standstill, already moving in the next frame: a spring spends its first one, [frame]
     * seconds long, standing still.
     */
    fun toAtOnce(value: Float, how: BoardMotion.Spring, frame: Float) {
        val way = value - property.getValue(target)
        val speed = way * how.stiffness * frame
        set(value - way + speed * frame / 2)
        to(value, how, speed)
    }

    /** Leaves it where it is. */
    fun stop() {
        spring.cancel()
        goal = property.getValue(target)
    }

    fun set(value: Float) {
        spring.cancel()
        goal = value
        property.setValue(target, value)
    }
}

fun <T> floatProperty(name: String, get: (T) -> Float, set: (T, Float) -> Unit) = object : FloatPropertyCompat<T>(name) {
    override fun getValue(target: T) = get(target)
    override fun setValue(target: T, value: Float) = set(target, value)
}

/** A dashed circle: an empty place, or where a dragged button would land. With [plus], one to tap. */
class DashRing(context: Context, color: Int, private val plus: Boolean) : View(context) {
    private val density = resources.displayMetrics.density
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        pathEffect = DashPathEffect(floatArrayOf(4f * density, 3f * density), 0f)
    }
    private val cross = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
    }

    /** The circle may be smaller than the view, which is then only tap area. */
    var diameter = 0f
        set(value) { field = value; invalidate() }

    // Fingers are handled by the board; the ring is only clickable for a screen reader
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent) = false

    override fun onDraw(canvas: Canvas) {
        val d = if (diameter > 0f) diameter else minOf(width, height).toFloat()
        val x = width / 2f
        val y = height / 2f
        canvas.drawCircle(x, y, d / 2 - ring.strokeWidth / 2, ring)
        if (!plus) return
        val arm = d * 0.2f
        canvas.drawLine(x - arm, y, x + arm, y, cross)
        canvas.drawLine(x, y - arm, x, y + arm, cross)
    }

    override fun hasOverlappingRendering() = false
}

/** The minus on a button's corner. */
class BadgeView(context: Context, theme: ThemeConfig) : View(context) {
    private val density = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ColorUtil.mix(theme.windowBg, theme.primaryText, 0.86f) }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = theme.windowBg
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val mark = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = theme.windowBg
        strokeWidth = 2.5f * density
        strokeCap = Paint.Cap.ROUND
    }

    override fun onDraw(canvas: Canvas) {
        val c = width / 2f
        canvas.drawCircle(c, c, c - edge.strokeWidth / 2, fill)
        canvas.drawCircle(c, c, c - edge.strokeWidth / 2, edge)
        canvas.drawLine(c - width * 0.22f, c, c + width * 0.22f, c, mark)
    }
}

/**
 * The name under a button, drawn as the remote's own TextView would. It keeps its size whatever it
 * says, so a new name is a redraw and never a layout.
 */
class NameView(context: Context, like: TextView, color: Int) : View(context) {
    private val paint = TextPaint(like.paint).apply { this.color = color }
    private var text = ""
    private var sp = 0f
    private var box = 0
    private var drawn: StaticLayout? = null

    fun show(text: String, sp: Float, width: Int) {
        if (text == this.text && sp == this.sp && width == box) return
        this.text = text
        this.sp = sp
        box = width
        paint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics).roundToInt().toFloat()
        drawn = if (text.isEmpty() || width <= 0) null else
            StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setIncludePad(true)
                .setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY)
                .also { if (Build.VERSION.SDK_INT >= 28) it.setUseLineSpacingFromFallbacks(true) }
                .build()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        drawn?.draw(canvas)
    }

    override fun hasOverlappingRendering() = false
}

/** Sizes shared by every cell, in px. */
class CellSizes(view: View) {
    /** The disc is drawn this big and scaled down to the row's size. */
    val base = view.dpPx(TOP_BUTTON)
    /**
     * The cell is no bigger than a button and its gap, so that a screen reader's finger lands on the
     * button under it; names and a lifted button reach outside it.
     */
    val width = view.dpPx(72f)
    /** Where the middle of the disc is, down from the top of the cell. */
    val anchor = view.dpPx(36f)
    val height = view.dpPx(84f)
    val badge = view.dpPx(22f)
    val icon = view.dpPx(24f)
    val name = view.dpPx(96f)
}

/**
 * One button on the board: its disc, picture and minus turn together, its name stays still. The cell
 * is laid out once; after that everything is translation, scale, rotation and alpha.
 */
class BoardCell(
    context: Context,
    val key: Int,
    private val sizes: CellSizes,
    private val theme: ThemeConfig,
    label: TextView
) : ViewGroup(context) {

    var actionId = ""
        private set
    /** What [RemoteButtons.paint] said when it was given its face. */
    var paint: Any? = null
    /** Its number for this visit, which sets how it wiggles so that neighbours never move alike. */
    var number = 0

    val spin = FrameLayout(context)
    private val halo = View(context)
    private val disc = View(context)
    private val outline = View(context)
    private var icon: View? = null
    private var picture = false
    val badge = BadgeView(context, theme)
    val name = NameView(context, label, theme.secondaryText)

    private var discSize = sizes.base.toFloat()
    private var lift = 1f
    private var pop = 1f
    private var badgeScale = 0f
    private var nameGap = 0f

    val x = Sprung(this as View, VIEW_X, 0.5f)
    val y = Sprung(this as View, VIEW_Y, 0.5f)
    val size = Sprung(this, floatProperty<BoardCell>("disc", { it.discSize }, { c, v -> c.discSize = v; c.sized() }), 0.5f)
    val lifted = Sprung(this, floatProperty<BoardCell>("lift", { it.lift }, { c, v -> c.lift = v; c.scaled() }), BoardMotion.SCALE_STEP)
    val popped = Sprung(this, floatProperty<BoardCell>("pop", { it.pop }, { c, v -> c.pop = v; c.scaled() }), BoardMotion.SCALE_STEP)
    val badged = Sprung(this, floatProperty<BoardCell>("badge", { it.badgeScale }, { c, v -> c.badgeScale = v; c.scaledBadge() }), BoardMotion.SCALE_STEP)

    /** Where the board has put it: the middle of its disc, and how big that is. */
    val centreX get() = translationX + sizes.width / 2f
    val centreY get() = translationY + sizes.anchor
    val discWidth get() = discSize

    init {
        clipChildren = false
        spin.clipChildren = false
        spin.pivotX = sizes.width / 2f
        spin.pivotY = sizes.anchor.toFloat()
        halo.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ColorUtil.withAlpha(theme.primaryText, 0x26))
            setStroke(dpPx(2f), theme.primaryText)
        }
        halo.alpha = 0f
        outline.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setStroke(dpPx(1.5f), ColorUtil.withAlpha(theme.primaryText, 0x40))
        }
        outline.alpha = 0f
        // Each would be drawn into a picture of its own while it fades, all of them in the very
        // frames in which the editor opens
        halo.forceHasOverlappingRendering(false)
        outline.forceHasOverlappingRendering(false)
        for (view in arrayOf(disc, outline)) spin.addView(view, centred(sizes.base))
        spin.addView(halo, centred(sizes.base))
        spin.addView(badge, centred(sizes.badge))
        badged.set(0f)
        addView(spin)
        addView(name)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        isFocusable = true
    }

    private fun centred(side: Int) = FrameLayout.LayoutParams(side, side).apply {
        leftMargin = (sizes.width - side) / 2
        topMargin = sizes.anchor - side / 2
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(sizes.width, sizes.height)
        spin.measure(MeasureSpec.makeMeasureSpec(sizes.width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(sizes.anchor * 2, MeasureSpec.EXACTLY))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        spin.layout(0, 0, sizes.width, sizes.anchor * 2)
        name.layout(0, 0, sizes.name, sizes.name)
    }

    /** Puts [face] on the disc, under the badge. */
    fun wear(actionId: String, face: RemoteButtons.Face) {
        this.actionId = actionId
        icon?.let { spin.removeView(it) }
        disc.background = face.disc
        picture = face.picture
        icon = face.icon.also {
            it.alpha = face.alpha
            val index = spin.indexOfChild(halo) + 1
            spin.addView(it, index, centred(sizes.base))
            // Added after the cell was laid out, it is placed here rather than by a layout pass
            if (isLaidOut) place(it)
        }
        disc.alpha = face.alpha
        sized()
    }

    private fun place(view: View) {
        val exactly = MeasureSpec.makeMeasureSpec(sizes.base, MeasureSpec.EXACTLY)
        view.measure(exactly, exactly)
        val left = (sizes.width - sizes.base) / 2
        val top = sizes.anchor - sizes.base / 2
        view.layout(left, top, left + sizes.base, top + sizes.base)
    }

    /** The picture changes and the disc stays: the old one shrinks away, the new one grows in. */
    fun swapTo(actionId: String, face: RemoteButtons.Face) {
        val old = icon
        val oldDisc = disc.background
        icon = null
        wear(actionId, face)
        val new = icon!!
        // Only a fill of its own differs between two discs, and that one fades over the old
        if (oldDisc != null && oldDisc.constantState != face.disc?.constantState) {
            val under = View(context).also { it.background = oldDisc; it.scaleX = disc.scaleX; it.scaleY = disc.scaleY }
            spin.addView(under, spin.indexOfChild(disc) + 1, centred(sizes.base))
            place(under)
            under.fadeTo(0f, then = { spin.removeView(under) })
        }
        if (old != null) {
            old.fadeTo(0f, then = { spin.removeView(old) })
            if (BoardMotion.moves()) old.animate().scaleX(0.6f * old.scaleX).scaleY(0.6f * old.scaleY)
        }
        val rest = new.scaleX
        val alpha = new.alpha
        new.alpha = 0f
        new.fadeTo(alpha, BoardMotion.AFTER_MS)
        if (BoardMotion.moves()) {
            val grown = Sprung(new, floatProperty<View>("icon", { it.scaleX }, { v, s -> v.scaleX = s; v.scaleY = s }), BoardMotion.SCALE_STEP)
            grown.set(rest * 0.6f)
            postScaled(BoardMotion.AFTER_MS) { if (icon === new) grown.to(rest, BoardMotion.POP) }
        }
    }

    fun nameAt(text: NameText, width: Int, fromCentre: Float, gap: Float) {
        // A name that is gone fades before it is forgotten
        if (text.text.isEmpty()) {
            name.fadeTo(0f)
        } else {
            name.show(text.text, text.sp, width)
            name.translationX = sizes.width / 2f + fromCentre
        }
        nameGap = gap
        sized()
    }

    fun haloTo(on: Boolean) = halo.fadeTo(if (on) 1f else 0f)

    /** Lit at once: it takes over from a real button that its press had lit. */
    fun lightUp() {
        halo.alpha = 1f
    }

    fun outlineTo(alpha: Float) = outline.fadeTo(alpha)

    // On the whole turning part: a raised disc alone would be drawn over its own icon
    fun liftShadow(on: Boolean) {
        spin.outlineProvider = if (!on) ViewOutlineProvider.BACKGROUND else object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val half = (discSize / 2).toInt()
                val x = sizes.width / 2
                outline.setOval(x - half, sizes.anchor - half, x + half, sizes.anchor + half)
                outline.alpha = 0.6f
            }
        }
        spin.elevation = if (on) dpPx(8f).toFloat() else 0f
    }

    private fun sized() {
        val scale = discSize / sizes.base
        for (view in arrayOf(disc, outline, halo)) {
            view.scaleX = scale
            view.scaleY = scale
        }
        if (picture) {
            val inner = (discSize - sizes.icon) / (sizes.base - sizes.icon)
            icon?.scaleX = inner
            icon?.scaleY = inner
        }
        // The corner of the disc, a little inside its square
        val corner = discSize / 2 * 0.72f
        badge.translationX = -corner
        badge.translationY = -corner
        name.translationY = sizes.anchor + discSize / 2 + nameGap
    }

    private fun scaled() {
        spin.scaleX = lift * pop
        spin.scaleY = lift * pop
    }

    private fun scaledBadge() {
        badge.scaleX = badgeScale
        badge.scaleY = badgeScale
        badge.visibility = if (badgeScale <= 0.01f) INVISIBLE else VISIBLE
    }

    private companion object {
        val VIEW_X = floatProperty<View>("x", { it.translationX }, { v, value -> v.translationX = value })
        val VIEW_Y = floatProperty<View>("y", { it.translationY }, { v, value -> v.translationY = value })
    }
}

/** A layer whose children are placed by translation alone, and can be added without a layout pass. */
open class FreeLayer(context: Context) : ViewGroup(context) {
    init {
        clipChildren = false
        clipToPadding = false
        isMotionEventSplittingEnabled = false
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
        for (i in 0 until childCount) measureOwn(getChildAt(i))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        for (i in 0 until childCount) layOwn(getChildAt(i))
    }

    private fun measureOwn(child: View) {
        val params = child.layoutParams
        fun spec(size: Int, parent: Int) = when (size) {
            LayoutParams.MATCH_PARENT -> MeasureSpec.makeMeasureSpec(parent, MeasureSpec.EXACTLY)
            LayoutParams.WRAP_CONTENT -> MeasureSpec.makeMeasureSpec(parent, MeasureSpec.AT_MOST)
            else -> MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY)
        }
        child.measure(spec(params.width, measuredWidth), spec(params.height, measuredHeight))
    }

    private fun layOwn(child: View) = child.layout(0, 0, child.measuredWidth, child.measuredHeight)

    /** Adds [child] at [index] and lays it out on the spot, leaving the rest of the window alone. */
    fun put(child: View, width: Int, height: Int, index: Int = -1) {
        (child.parent as? FreeLayer)?.take(child)
        addViewInLayout(child, index, LayoutParams(width, height), true)
        // Before the layer has been measured there is nothing to measure the child against
        if (measuredWidth == 0) requestLayout()
        else {
            measureOwn(child)
            layOwn(child)
        }
        invalidate()
    }

    fun take(child: View) {
        removeViewInLayout(child)
        invalidate()
    }
}
