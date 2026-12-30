package com.nic.lgpower

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.graphics.drawable.DrawableCompat
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** The list page's colours, all from the active theme. */
class PickerColors(theme: ThemeConfig) {
    val page = theme.windowBg or (0xFF shl 24)
    val text = theme.primaryText or (0xFF shl 24)
    // A theme whose buttons are the window's colour would leave the tiles invisible
    val tile = if (theme.circleBtnBg == theme.windowBg) ColorUtil.mix(page, text, 0.12f) else theme.circleBtnBg
    /** Words on a tile. */
    val label = ColorUtil.mix(tile, text, 0.84f)
    /** Quieter text; mixed, since some themes' own secondary colour is too faint on a tile. */
    val muted = ColorUtil.mix(page, text, 0.66f)
    val mutedOnTile = ColorUtil.mix(tile, text, 0.64f)
    val soft = ColorUtil.mix(tile, text, 0.77f)
    val faint = ColorUtil.mix(page, text, 0.47f)
    val line = theme.divider
    // A raised grey on dark themes; on light ones a dark bar, which a pale grey would not pass for
    private val light = ColorUtil.luminance(page) > 0.5f
    val message = ColorUtil.mix(page, text, if (light) 0.82f else 0.2f)
    val onMessage = if (light) page else text
    val ripple = rippleColor(theme)
}

fun Context.dpF(value: Float) = value * resources.displayMetrics.density
fun Context.dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()
fun Context.sp(value: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)

fun rounded(context: Context, color: Int, radiusDp: Float) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = context.dpF(radiusDp)
}

fun oval(color: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }

fun tintedIcon(context: Context, res: Int, tint: Int?): Drawable {
    val drawable = AppCompatResources.getDrawable(context, res)!!.mutate()
    if (tint != null) DrawableCompat.setTint(drawable, tint)
    return drawable
}

val MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

/** What a [FitRows] can lay out. */
interface Fitted {
    /** Room for the content on one line. */
    fun wantWidth(): Int
    /** Room for it with its words wrapped. */
    fun leastWidth(): Int
    fun compact(on: Boolean) {}
}

/**
 * One tile, key or row of the list page, drawn by itself: a page of a hundred of them scrolls as
 * flat pictures.
 */
class PickKey(context: Context, private val colors: PickerColors) : View(context), Fitted {

    /** Icon over the words, icon before them, or the words alone. */
    enum class Arrange { STACK, ROW, CENTER }

    /** Where the check sits: inside the corner, over it, or at the end of a row. */
    enum class Check { INSET, EDGE, END }

    var arrange = Arrange.CENTER
    var check = Check.INSET
    var title: CharSequence = ""
        set(value) { field = value; changed() }
    var sub: CharSequence? = null
        set(value) { field = value; changed() }
    var titleSp = 14f
    var subSp = 12f
    var titleColor = colors.label
    var subColor = colors.mutedOnTile
    var face: Typeface = Typeface.DEFAULT

    var icon: Drawable? = null
        set(value) { field = value; invalidate() }
    /** A few characters where the icon goes: "123", or an app's first letter. */
    var glyph: String? = null
    var glyphSp = 15f
    var glyphColor = colors.text
    /** A square behind [glyph], or a dot when there is none. */
    var badge: Int? = null
        set(value) { field = value; invalidate() }
    var iconDp = 0
    /** The width the icon is centred in, when rows have to line up. */
    var iconBoxDp = 0

    var gapDp = 4
    var startDp = 6
    var endDp = 6
    var minHeightDp = 52
    var pressScale = 0.96f
    /**
     * How small the words may get, as a share of their size, to keep a place in more columns: the
     * number pad never loses one, and one long app name should not put 80 tiles in a single file.
     */
    var shrinkTo = 1f

    private var tight = false
    private var shrunk = 1f
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val shapePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val checkIcon by lazy { tintedIcon(context, R.drawable.ic_check, colors.page) }
    private var titleLayout: StaticLayout? = null
    private var subLayout: StaticLayout? = null

    private var checkScale = 0f
    private var checked = false
    private var checkSpring: SpringAnimation? = null
    private var checkGrow: ValueAnimator? = null

    init {
        isClickable = true
        isFocusable = true
    }

    /** The tile's own shape; the ripple keeps to it. */
    fun fill(color: Int?, radiusDp: Float) {
        val shape = if (radiusDp < 0) oval(color ?: Color.TRANSPARENT) else rounded(context, color ?: Color.TRANSPARENT, radiusDp)
        val mask = if (radiusDp < 0) oval(Color.BLACK) else rounded(context, Color.BLACK, radiusDp)
        background = RippleDrawable(ColorStateList.valueOf(colors.ripple), shape, mask)
    }

    private fun changed() {
        titleLayout = null
        requestLayout()
        invalidate()
    }

    override fun compact(on: Boolean) {
        if (tight == on) return
        tight = on
        titleLayout = null
    }

    private val startPad get() = context.dp(if (tight) min(startDp, 9) else startDp)
    private val endPad get() = context.dp(if (tight) min(endDp, 6) else endDp)
    private val gap get() = context.dp(if (tight) min(gapDp, 7) else gapDp)

    private val iconWidth get() = context.dp(if (iconBoxDp > 0) iconBoxDp else iconDp)

    private fun paints(scale: Float = shrunk) {
        titlePaint.textSize = context.sp(titleSp) * scale
        titlePaint.typeface = face
        titlePaint.color = titleColor
        subPaint.textSize = context.sp(subSp)
        subPaint.color = subColor
    }

    private fun beside() = startPad + endPad +
        (if (arrange == Arrange.ROW && iconWidth > 0) iconWidth + gap else 0) +
        (if (check == Check.END) context.dp(CHECK_DP + 8) else 0)

    private fun longest(text: CharSequence?, paint: TextPaint) =
        text?.toString()?.split(' ')?.maxOfOrNull { paint.measureText(it) } ?: 0f

    override fun wantWidth(): Int {
        paints(1f)
        val text = max(Layout.getDesiredWidth(title, titlePaint),
            sub?.let { Layout.getDesiredWidth(it, subPaint) } ?: 0f)
        return max(ceil(text).toInt() + beside(), iconWidth + startPad + endPad)
    }

    override fun leastWidth(): Int {
        paints(1f)
        val text = max(longest(title, titlePaint) * shrinkTo, longest(sub, subPaint))
        return max(ceil(text).toInt() + beside(), iconWidth + startPad + endPad)
    }

    private fun lay(text: CharSequence, paint: TextPaint, width: Int): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, width.coerceAtLeast(1))
            .setAlignment(if (arrange == Arrange.ROW) Layout.Alignment.ALIGN_NORMAL else Layout.Alignment.ALIGN_CENTER)
            .setMaxLines(3)
            .setEllipsize(TextUtils.TruncateAt.END)
            .setIncludePad(false)
            .build()

    private fun textHeight() = (titleLayout?.height ?: 0) + (subLayout?.let { it.height + context.dp(2) } ?: 0)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = when (MeasureSpec.getMode(widthMeasureSpec)) {
            MeasureSpec.EXACTLY -> MeasureSpec.getSize(widthMeasureSpec)
            MeasureSpec.AT_MOST -> min(wantWidth(), MeasureSpec.getSize(widthMeasureSpec))
            else -> wantWidth()
        }
        val room = width - beside()
        if (shrinkTo < 1f) {
            paints(1f)
            val word = longest(title, titlePaint)
            val fit = if (word > room) (room / word).coerceAtLeast(shrinkTo) else 1f
            if (fit != shrunk) {
                shrunk = fit
                titleLayout = null
            }
        }
        paints()
        if (titleLayout == null || titleLayout!!.width != room.coerceAtLeast(1)) {
            titleLayout = if (title.isEmpty()) null else lay(title, titlePaint, room)
            subLayout = sub?.let { lay(it, subPaint, room) }
        }
        val pictured = icon != null || glyph != null || badge != null
        val content = when (arrange) {
            Arrange.STACK -> (if (pictured) context.dp(iconDp) + gap else 0) + textHeight()
            Arrange.ROW -> max(context.dp(iconDp), textHeight())
            Arrange.CENTER -> max(textHeight(), if (pictured) context.dp(iconDp) else 0)
        }
        val height = max(context.dp(minHeightDp), content + context.dp(12))
        setMeasuredDimension(width, resolveSize(height, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        paints()
        val pictured = icon != null || glyph != null || badge != null
        when (arrange) {
            Arrange.STACK -> {
                val iconH = if (pictured) context.dp(iconDp) else 0
                var y = (height - (iconH + (if (pictured) gap else 0) + textHeight())) / 2f
                if (pictured) {
                    drawIcon(canvas, width / 2f, y + iconH / 2f)
                    y += iconH + gap
                }
                drawText(canvas, startPad.toFloat(), y)
            }
            Arrange.ROW -> {
                val box = iconWidth
                if (pictured) drawIcon(canvas, startPad + box / 2f, height / 2f)
                drawText(canvas, (startPad + if (box > 0) box + gap else 0).toFloat(), (height - textHeight()) / 2f)
            }
            Arrange.CENTER -> {
                if (pictured) drawIcon(canvas, width / 2f, height / 2f)
                drawText(canvas, startPad.toFloat(), (height - textHeight()) / 2f)
            }
        }
        if (checkScale > 0.01f) drawCheck(canvas)
    }

    private fun drawText(canvas: Canvas, x: Float, y: Float) {
        val main = titleLayout ?: return
        canvas.save()
        canvas.translate(x, y)
        main.draw(canvas)
        subLayout?.let {
            canvas.translate(0f, (main.height + context.dp(2)).toFloat())
            it.draw(canvas)
        }
        canvas.restore()
    }

    private fun drawIcon(canvas: Canvas, cx: Float, cy: Float) {
        val side = context.dp(iconDp)
        val color = badge
        val letters = glyph
        if (color != null) {
            shapePaint.color = color
            if (letters == null) canvas.drawCircle(cx, cy, side / 2f, shapePaint)
            else canvas.drawRoundRect(cx - side / 2f, cy - side / 2f, cx + side / 2f, cy + side / 2f,
                context.dpF(9f), context.dpF(9f), shapePaint)
        }
        if (letters != null) {
            shapePaint.color = if (color != null) Color.WHITE else glyphColor
            shapePaint.textSize = context.sp(glyphSp)
            shapePaint.typeface = Typeface.DEFAULT_BOLD
            shapePaint.textAlign = Paint.Align.CENTER
            canvas.drawText(letters, cx, cy - (shapePaint.ascent() + shapePaint.descent()) / 2f, shapePaint)
        }
        icon?.let {
            it.setBounds((cx - side / 2f).toInt(), (cy - side / 2f).toInt(), (cx + side / 2f).toInt(), (cy + side / 2f).toInt())
            it.draw(canvas)
        }
    }

    private fun drawCheck(canvas: Canvas) {
        val r = context.dpF(CHECK_DP / 2f)
        val cx: Float
        val cy: Float
        when (check) {
            Check.INSET -> { cx = width - context.dpF(5f) - r; cy = context.dpF(5f) + r }
            Check.EDGE -> { cx = width + context.dpF(4f) - r; cy = -context.dpF(5f) + r }
            Check.END -> { cx = width - endPad - r; cy = height / 2f }
        }
        canvas.save()
        canvas.scale(checkScale, checkScale, cx, cy)
        shapePaint.color = colors.page
        canvas.drawCircle(cx, cy, r + context.dpF(2f), shapePaint)
        shapePaint.color = colors.text
        canvas.drawCircle(cx, cy, r, shapePaint)
        val half = context.dpF(5.5f)
        checkIcon.setBounds((cx - half).toInt(), (cy - half).toInt(), (cx + half).toInt(), (cy + half).toInt())
        checkIcon.draw(canvas)
        canvas.restore()
    }

    /** [again] is a tile that already had its check and got another button onto the remote. */
    fun setChecked(on: Boolean, animate: Boolean, again: Boolean = false) {
        if (on == checked && !again) return
        checked = on
        checkGrow?.cancel()
        checkSpring?.cancel()
        if (!animate || !BoardMotion.moves()) {
            showCheck(if (on) 1f else 0f)
            return
        }
        when {
            !on -> checkGrow = run(checkScale, 0f, BoardMotion.FADE_MS)
            again && checkScale > 0.5f -> checkGrow = run(1f, 1.3f, BoardMotion.PRESS_IN_MS) { pop(1.3f) }
            else -> pop(checkScale)
        }
    }

    private fun showCheck(scale: Float) {
        checkScale = scale
        invalidate()
    }

    private fun run(from: Float, to: Float, ms: Long, then: (() -> Unit)? = null) =
        ValueAnimator.ofFloat(from, to).apply {
            duration = ms
            addUpdateListener { showCheck(it.animatedValue as Float) }
            if (then != null) addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: android.animation.Animator) { cancelled = true }
                override fun onAnimationEnd(animation: android.animation.Animator) { if (!cancelled) then() }
            })
            start()
        }

    private fun pop(from: Float) {
        val spring = SpringAnimation(FloatValueHolder(from)).apply {
            spring = BoardMotion.POP.force()
            minimumVisibleChange = BoardMotion.SCALE_STEP
            addUpdateListener { _, value, _ -> showCheck(value) }
        }
        checkSpring = spring
        spring.animateToFinalPosition(1f)
    }

    // The pressed state comes late inside a scrolling page and goes when the finger slides off,
    // which is exactly when the tile should shrink and grow back
    override fun setPressed(pressed: Boolean) {
        val was = isPressed
        super.setPressed(pressed)
        if (was == pressed || !BoardMotion.moves()) return
        animatePress(pressed, pressScale)
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

    companion object {
        const val CHECK_DP = 17
    }
}

/**
 * Tiles in rows of equal height, with as many columns of [columnChoices] as the words allow, so a
 * large font size or a narrow phone gets fewer columns, never cut words.
 */
class FitRows(
    context: Context,
    private val columnChoices: IntArray,
    private val gapPx: Int,
    /** Columns as wide as their words need rather than all the same. */
    private val bySize: Boolean = false,
    /** A last row with room to spare shares all of it, as the strip and the lone tile do. */
    private val stretchLast: Boolean = false
) : ViewGroup(context), Fitted {

    private var rowHeights = IntArray(0)
    private var placed = ArrayList<IntArray>()
    var columns = columnChoices[0]
        private set

    /** The first choice, so that a container can tell when this no longer gets it. */
    val preferred get() = columnChoices[0]

    init {
        clipChildren = false
        clipToPadding = false
    }

    private fun kids() = (0 until childCount).map { getChildAt(it) }.filter { it.visibility != GONE }

    private fun widthsFor(kids: List<View>, width: Int): IntArray {
        // Words on one line beat wide padding, and wrapped words beat fewer columns
        for (n in columnChoices) {
            for (pass in 0..3) {
                val wrap = pass > 1
                kids.forEach { (it as? Fitted)?.compact(pass % 2 == 1) }
                // A lone tile on the last row takes the whole row, so its words widen no column
                val spanning = if (stretchLast && kids.size % n == 1 && n > 1) kids.lastOrNull() else null
                val want = IntArray(n)
                val least = IntArray(n)
                kids.forEachIndexed { i, kid ->
                    if (kid === spanning || kid !is Fitted) return@forEachIndexed
                    want[i % n] = max(want[i % n], kid.wantWidth())
                    least[i % n] = max(least[i % n], kid.leastWidth())
                }
                fitColumns(width, gapPx, want, least, bySize, wrap)?.let { return it }
            }
        }
        return intArrayOf(width)
    }

    override fun wantWidth(): Int = kids().maxOfOrNull { (it as? Fitted)?.wantWidth() ?: 0 }
        ?.let { it * columnChoices[0] + gapPx * (columnChoices[0] - 1) } ?: 0

    override fun leastWidth(): Int = kids().maxOfOrNull { (it as? Fitted)?.leastWidth() ?: 0 } ?: 0

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val kids = kids()
        val widths = widthsFor(kids, width)
        columns = widths.size
        placed = ArrayList(kids.size)
        val rows = (kids.size + columns - 1) / columns
        rowHeights = IntArray(rows)
        var y = 0
        for (row in 0 until rows) {
            val inRow = kids.subList(row * columns, min((row + 1) * columns, kids.size))
            val sizes = if (stretchLast && inRow.size < columns) {
                val each = (width - gapPx * (inRow.size - 1)) / inRow.size
                IntArray(inRow.size) { if (it == inRow.lastIndex) width - (each + gapPx) * it else each }
            } else widths
            var tallest = 0
            inRow.forEachIndexed { i, kid ->
                kid.measure(MeasureSpec.makeMeasureSpec(sizes[i], MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                tallest = max(tallest, kid.measuredHeight)
            }
            // A container taller than its rows (a rocker beside a long list) shares the spare
            var x = 0
            inRow.forEachIndexed { i, _ ->
                placed += intArrayOf(x, y, sizes[i], tallest)
                x += sizes[i] + gapPx
            }
            rowHeights[row] = tallest
            y += tallest + gapPx
        }
        var height = max(0, y - gapPx)
        if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY && rows > 0) {
            val spare = MeasureSpec.getSize(heightMeasureSpec) - height
            if (spare > 0) {
                placed.forEachIndexed { i, box ->
                    val row = i / columns
                    box[1] += row * (spare / rows)
                    box[3] += spare / rows + if (row == rows - 1) spare % rows else 0
                }
                height += spare
            }
        }
        kids.forEachIndexed { i, kid ->
            kid.measure(MeasureSpec.makeMeasureSpec(placed[i][2], MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(placed[i][3], MeasureSpec.EXACTLY))
        }
        setMeasuredDimension(width, height)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        kids().forEachIndexed { i, kid ->
            val (x, y, w, h) = placed[i]
            kid.layout(x, y, x + w, y + h)
        }
    }
}

/**
 * [side] (a rocker, the little dial) beside [rows]. When the rows would lose their columns there,
 * and [stacks] says they may, the side goes on top and the rows get the whole width.
 */
class BesideRows(
    context: Context,
    private val side: View,
    private val sideDp: Int,
    private val rows: FitRows,
    private val gapPx: Int,
    private val stacks: Boolean,
    /** The side is as tall as the rows (a rocker) rather than square and centred (the dial). */
    private val stretch: Boolean
) : ViewGroup(context) {

    private var stacked = false

    init {
        clipChildren = false
        addView(side)
        addView(rows)
    }

    private fun exact(size: Int) = MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY)
    private val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val sideWidth = context.dp(sideDp)
        rows.measure(exact(width - sideWidth - gapPx), free)
        stacked = stacks && rows.columns < rows.preferred
        val height = if (stacked) {
            side.measure(exact(sideWidth), exact(sideWidth))
            rows.measure(exact(width), free)
            sideWidth + gapPx + rows.measuredHeight
        } else {
            side.measure(exact(sideWidth), if (stretch) free else exact(sideWidth))
            val tall = max(rows.measuredHeight, side.measuredHeight)
            side.measure(exact(sideWidth), exact(if (stretch) tall else sideWidth))
            rows.measure(exact(width - sideWidth - gapPx), if (stretch) exact(tall) else free)
            tall
        }
        setMeasuredDimension(width, height)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val width = r - l
        if (stacked) {
            val x = (width - side.measuredWidth) / 2
            side.layout(x, 0, x + side.measuredWidth, side.measuredHeight)
            val y = side.measuredHeight + gapPx
            rows.layout(0, y, width, y + rows.measuredHeight)
        } else {
            val top = (b - t - side.measuredHeight) / 2
            side.layout(0, top, side.measuredWidth, top + side.measuredHeight)
            val x = side.measuredWidth + gapPx
            val y = (b - t - rows.measuredHeight) / 2
            rows.layout(x, y, width, y + rows.measuredHeight)
        }
    }
}

/** The arrows and OK as the little dial they are on the remote. */
class DialKeys(context: Context, keys: List<View>, color: Int) : ViewGroup(context) {

    private val cells = arrayOf(1 to 0, 0 to 1, 1 to 1, 2 to 1, 1 to 2)

    init {
        background = oval(color)
        keys.forEach(::addView)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val side = MeasureSpec.getSize(widthMeasureSpec)
        val cell = MeasureSpec.makeMeasureSpec(side / 3, MeasureSpec.EXACTLY)
        for (i in 0 until childCount) getChildAt(i).measure(cell, cell)
        setMeasuredDimension(side, side)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val cell = (r - l) / 3
        for (i in 0 until childCount) {
            val (x, y) = cells[i]
            getChildAt(i).layout(x * cell, y * cell, (x + 1) * cell, (y + 1) * cell)
        }
    }
}

/** Chips side by side, wrapping onto as many lines as they need. */
class ChipFlow(context: Context, private val gapPx: Int) : ViewGroup(context) {

    init { clipChildren = false }

    private fun place(width: Int, apply: ((View, Int, Int) -> Unit)?): Int {
        var x = 0
        var y = 0
        var line = 0
        for (i in 0 until childCount) {
            val kid = getChildAt(i)
            if (x > 0 && x + kid.measuredWidth > width) {
                x = 0
                y += line + gapPx
                line = 0
            }
            apply?.invoke(kid, x, y)
            x += kid.measuredWidth + gapPx
            line = max(line, kid.measuredHeight)
        }
        return y + line
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        for (i in 0 until childCount) getChildAt(i).measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        setMeasuredDimension(width, place(width, null))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        place(r - l) { kid, x, y -> kid.layout(x, y, x + kid.measuredWidth, y + kid.measuredHeight) }
    }
}
