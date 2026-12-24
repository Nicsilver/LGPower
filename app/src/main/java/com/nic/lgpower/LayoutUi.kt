package com.nic.lgpower

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import kotlin.math.roundToInt

fun View.animatePress(down: Boolean, scale: Float = 0.82f) {
    val to = if (down) scale else 1f
    animate().scaleX(to).scaleY(to).setDuration(if (down) 70 else 150).start()
}

fun isDark(theme: ThemeConfig) = ColorUtils.calculateLuminance(theme.windowBg) < 0.5

fun rippleColor(theme: ThemeConfig): Int = if (isDark(theme)) 0x33FFFFFF else 0x1F000000

// A foreground ripple rather than a background one: backgrounds on these views are replaced
// by theme tags and per-state tinting, so a ripple wrapped around them would be lost
fun View.setForegroundRipple(color: Int, radiusDp: Float? = null) {
    val mask = GradientDrawable().apply {
        if (radiusDp == null) shape = GradientDrawable.OVAL
        else cornerRadius = radiusDp * resources.displayMetrics.density
        setColor(Color.BLACK)
    }
    foreground = RippleDrawable(ColorStateList.valueOf(color), null, mask)
}

/** Lights the quarter of a round d-pad that is being held. */
class DpadHighlightView(context: Context, color: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    private val oval = RectF()
    private val sectorPath = Path()
    private val clipPath = Path()
    private val startAngles = floatArrayOf(225f, 315f, 45f, 135f) // up, right, down, left
    var sector = -1

    init {
        isClickable = false; isFocusable = false
    }

    override fun onDraw(canvas: Canvas) {
        if (sector < 0) return
        val cx = width / 2f; val cy = height / 2f; val r = minOf(cx, cy)
        oval.set(cx - r, cy - r, cx + r, cy + r)
        clipPath.reset(); clipPath.addOval(oval, Path.Direction.CW)
        canvas.clipPath(clipPath)
        sectorPath.reset(); sectorPath.moveTo(cx, cy)
        sectorPath.arcTo(oval, startAngles[sector], 90f); sectorPath.close()
        canvas.drawPath(sectorPath, paint)
    }
}

fun highlightColor(theme: ThemeConfig): Int = if (theme.id != "light") 0x33FFFFFF else 0x20000000

/** The pieces every layout is built from, in the active theme. */
class LayoutUi(val context: Context, val theme: ThemeConfig, val actions: RemoteActions, val live: Boolean = true) {
    private val density = context.resources.displayMetrics.density

    fun px(dp: Float): Float = dp * density
    fun dp(v: Int): Int = (v * density).roundToInt()

    fun rounded(color: Int, radiusDp: Float) = GradientDrawable().apply { setColor(color); cornerRadius = px(radiusDp) }
    fun oval(color: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }

    fun icon(res: Int, tint: Int = theme.circleBtnIconTint) = ImageView(context).apply {
        setImageResource(res)
        imageTintList = ColorStateList.valueOf(tint)
        scaleType = ImageView.ScaleType.FIT_CENTER
    }

    fun text(value: String, sp: Float, color: Int = theme.primaryText, bold: Boolean = false) = TextView(context).apply {
        text = value
        textSize = sp
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
    }

    /** A click with the app's press animation and ripple. */
    @SuppressLint("ClickableViewAccessibility")
    fun tap(view: View, radiusDp: Float?, scale: Float, onClick: () -> Unit) {
        view.setForegroundRipple(rippleColor(theme), radiusDp)
        view.setOnClickListener { onClick() }
        view.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animatePress(true, scale)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animatePress(false)
            }
            false
        }
    }

    /** Makes [view] a held key: it sends on touch down and repeats, like the d-pad arrows. */
    @SuppressLint("ClickableViewAccessibility")
    fun hold(view: View, radiusDp: Float, scale: Float, key: HoldKey) {
        view.setForegroundRipple(rippleColor(theme), radiusDp)
        // Only a screen reader or a keyboard reaches this: touches are consumed below
        view.setOnClickListener { key.down(); key.up() }
        view.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.foreground.setHotspot(e.x, e.y)
                    v.isPressed = true; v.animatePress(true, scale); key.down()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false; v.animatePress(false); key.up()
                }
            }
            true
        }
    }

    /** A labelled tile such as Back or Play/Pause. */
    fun key(iconRes: Int, iconDp: Int, label: String, onClick: () -> Unit) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        background = rounded(theme.circleBtnBg, TILE_RADIUS)
        contentDescription = label
        addView(icon(iconRes), LinearLayout.LayoutParams(dp(iconDp), dp(iconDp)))
        addView(text(label, 15f, theme.secondaryText).apply { maxLines = 1 },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .also { it.topMargin = dp(6) })
        tap(this, TILE_RADIUS, TILE_SCALE, onClick)
    }

    fun backKey(iconDp: Int) = key(R.drawable.ic_back, iconDp, "Back") { actions.press("BACK") }.apply {
        setOnLongClickListener { actions.press("EXIT"); true }
    }

    fun playPauseKey(iconDp: Int) = key(R.drawable.ic_play_pause, iconDp, "Play/Pause") { actions.playPause() }

    /** Tiles side by side, each with its share of the width. */
    fun row(gapDp: Int, vararg tiles: Pair<View, Float>) = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        isBaselineAligned = false
        tiles.forEachIndexed { i, (view, weight) ->
            addView(view, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight)
                .also { if (i > 0) it.marginStart = dp(gapDp) })
        }
    }

    /** A round icon-only key. */
    fun roundKey(iconRes: Int, iconDp: Int, label: String, onClick: () -> Unit) = LinearLayout(context).apply {
        gravity = Gravity.CENTER
        background = oval(theme.circleBtnBg)
        contentDescription = label
        addView(icon(iconRes), LinearLayout.LayoutParams(dp(iconDp), dp(iconDp)))
        tap(this, null, 0.82f, onClick)
    }

    /** White (the theme's accent) while the TV is muted. [radiusDp] is null for a round key. */
    fun showMuted(key: ViewGroup, muted: Boolean, radiusDp: Float? = TILE_RADIUS) {
        val fill = if (muted) theme.btnAccentBg else theme.circleBtnBg
        key.background = if (radiusDp == null) oval(fill) else rounded(fill, radiusDp)
        for (i in 0 until key.childCount) when (val child = key.getChildAt(i)) {
            is ImageView -> child.imageTintList =
                ColorStateList.valueOf(if (muted) theme.btnAccentText else theme.circleBtnIconTint)
            is TextView -> child.setTextColor(if (muted) theme.btnAccentText else theme.secondaryText)
        }
        key.isSelected = muted
    }

    fun powerButton(sizeDp: Int = 56, iconDp: Int = 26) = ImageView(context).apply {
        setImageResource(R.drawable.ic_power)
        setBackgroundResource(R.drawable.bg_circle_red)
        scaleType = ImageView.ScaleType.FIT_CENTER
        contentDescription = "Power"
        val inset = dp((sizeDp - iconDp) / 2)
        setPadding(inset, inset, inset, inset)
        tap(this, null, 0.82f) { actions.power() }
        setOnLongClickListener { actions.powerIr(); true }
    }

    companion object {
        const val TILE_RADIUS = 28f
        const val TILE_SCALE = 0.95f
    }
}
