package com.nic.lgpower

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import kotlin.math.max
import kotlin.math.min

private const val VEIL = 0.62f
private const val ROW_WAIT_MS = 110L

/** The window colour over everything but a round hole, through which the held button shows. */
private class HoleVeil(context: Context, color: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    private val path = Path()

    private var hx = 0f
    private var hy = 0f
    private var hr = 0f

    fun hole(x: Float, y: Float, radius: Float) {
        hx = x
        hy = y
        hr = radius
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        path.rewind()
        // Set here, as rewinding puts it back
        path.fillType = Path.FillType.EVEN_ODD
        path.addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
        path.addCircle(hx, hy, hr, Path.Direction.CW)
        canvas.drawPath(path, paint)
    }

    override fun hasOverlappingRendering() = false
}

/** The small arrow from the menu to its button. */
private class Pointer(context: Context, color: Int, private val down: Boolean) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    private val path = Path()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        path.rewind()
        path.moveTo(0f, if (down) 0f else h)
        path.lineTo(w / 2, if (down) h else 0f)
        path.lineTo(w, if (down) 0f else h)
        path.close()
        canvas.drawPath(path, paint)
    }
}

/**
 * The small menu a button opens when it is held: suggestions to swap it for, the whole list, the
 * editor and Remove. It comes out of the button as one piece.
 */
class HoldMenu(private val screen: EditorScreen, private val editor: RemoteEditor) {

    private val activity: AppCompatActivity = screen.activity
    private var open: Open? = null

    private class Open(val layer: Layer, val veil: HoleVeil, val menu: FrameLayout,
                       /** What a screen reader must not reach, with how it was. */
                       val behind: List<Pair<View, Int>>) {
        lateinit var scale: Sprung<View>
        var chosen = false
    }

    /** Stops taking touches once it is closing, so another button can be held at once. */
    @SuppressLint("ViewConstructor")
    private class Layer(context: Context, private val outside: () -> Unit) : FrameLayout(context) {
        var gone = false

        override fun dispatchTouchEvent(event: MotionEvent) = if (gone) false else super.dispatchTouchEvent(event)

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            // This tap only closes the menu; nothing under it is pressed
            if (event.actionMasked == MotionEvent.ACTION_UP) outside()
            return true
        }
    }

    private val easing = PathInterpolator(0f, 0f, 0f, 1f)

    private val back = object : OnBackPressedCallback(false) {
        override fun handleOnBackProgressed(backEvent: BackEventCompat) {
            val now = open ?: return
            val gone = easing.getInterpolation(backEvent.progress)
            now.scale.set(1f - 0.1f * gone)
            now.veil.alpha = VEIL * (1f - 0.4f * gone)
        }

        override fun handleOnBackCancelled() {
            val now = open ?: return
            now.scale.to(1f, BoardMotion.SETTLE)
            now.veil.fadeTo(VEIL)
        }

        override fun handleOnBackPressed() = dismiss()
    }

    private fun suggestions(): List<RemoteAction> {
        val layout = screen.buttons.layout
        val find = actionFinder(screen.prefs, screen.client, TvStore.activeId(screen.prefs), layout)
        val apps = screen.client.loadShortcuts().map { ButtonActions.APP_PREFIX + it.id }
        return (listOf("guide", "info", "live_tv", "subtitles", "channel_up", "channel_down", "exit") + apps)
            .filter { it !in layout.ids }.take(4).map(find)
    }

    /** [slot] has been held: its button stays as it is and the rest is veiled. */
    fun show(slot: RemoteButtons.Slot) {
        val action = slot.action ?: return
        val button = slot.button ?: return
        dismiss()
        val theme = ThemeManager.getActiveTheme(activity)
        val root = activity.findViewById<FrameLayout>(R.id.main_root)
        val layer = Layer(activity) { dismiss() }
        val veil = HoleVeil(activity, theme.windowBg)
        veil.alpha = 0f
        layer.addView(veil, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        val surface = ColorUtil.mix(theme.surfaceBg, theme.primaryText, 0.04f)
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { setColor(surface); cornerRadius = dpPx(18f).toFloat() }
            clipToOutline = true
            isClickable = true
        }
        panel.addView(TextView(activity).apply {
            text = action.name
            textSize = 15f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(theme.primaryText)
            setPadding(dpPx(16f), dpPx(14f), dpPx(16f), dpPx(2f))
            ViewCompat.setAccessibilityHeading(this, true)
        })

        val suggested = suggestions()
        if (suggested.isNotEmpty()) panel.addView(LinearLayout(activity).apply {
            setPadding(dpPx(8f), dpPx(8f), dpPx(8f), dpPx(8f))
            clipChildren = false
            isBaselineAligned = false
            suggested.forEach { other ->
                addView(tile(other, theme) { choose { editor.swapFromMenu(slot.key, other.id, other.name) } },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            repeat(4 - suggested.size) { addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f)) }
        })

        fun row(label: String, arrow: Boolean, click: () -> Unit) {
            panel.addView(View(activity).apply { setBackgroundColor(theme.divider) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1))
            panel.addView(TextView(activity).apply {
                text = label
                textSize = 15f
                setTextColor(theme.primaryText)
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dpPx(48f)
                setPadding(dpPx(16f), 0, dpPx(12f), 0)
                if (arrow) {
                    setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_chevron_right, 0)
                    compoundDrawableTintList = android.content.res.ColorStateList.valueOf(theme.secondaryText)
                }
                background = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(ColorUtil.withAlpha(theme.primaryText, 0x2A)),
                    null, android.graphics.drawable.ColorDrawable(android.graphics.Color.WHITE))
                setOnClickListener { click() }
            })
        }
        row("All buttons", true) { choose { editor.pickFor(slot.key) } }
        row("Edit whole remote", true) { choose(toEditor = true) { editor.open(veiled = true) } }
        if (screen.buttons.layout.posOf(slot.key)?.let { screen.buttons.layout.remove(it) !== screen.buttons.layout } == true)
            row("Remove", false) { choose { editor.removeFromMenu(slot.key) } }

        // The button in the window, as it rests
        val origin = IntArray(2).also { root.getLocationInWindow(it) }
        val at = IntArray(2).also { slot.cell.getLocationInWindow(it) }
        val cx = at[0] - origin[0] - root.paddingLeft + slot.cell.width / 2f
        val cy = at[1] - origin[1] - root.paddingTop + button.top + button.height / 2f
        val radius = button.width / 2f
        veil.hole(cx, cy, radius + dp0(2f))

        val width = root.width - root.paddingLeft - root.paddingRight
        val height = root.height - root.paddingTop - root.paddingBottom
        val margin = dp0(10f)
        val menuWidth = min(dp0(300f), width - 2 * margin)
        panel.measure(View.MeasureSpec.makeMeasureSpec(menuWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height - 2 * margin, View.MeasureSpec.AT_MOST))
        val arrowH = dp0(8f)
        val gap = dp0(4f)
        val below = cy + radius + gap + arrowH + panel.measuredHeight + margin <= height
        val left = (cx - menuWidth / 2f).toInt().coerceIn(margin, max(margin, width - margin - menuWidth))
        val top = if (below) (cy + radius + gap).toInt() else (cy - radius - gap - arrowH - panel.measuredHeight).toInt()

        // Menu and arrow are one piece, which grows out of the button
        val menu = FrameLayout(activity).apply { clipChildren = false }
        menu.addView(panel, FrameLayout.LayoutParams(menuWidth, panel.measuredHeight).apply {
            topMargin = if (below) arrowH else 0
        })
        menu.addView(Pointer(activity, surface, down = !below), FrameLayout.LayoutParams(dp0(16f), arrowH).apply {
            leftMargin = (cx - left - dp0(8f)).toInt().coerceIn(dp0(14f), menuWidth - dp0(30f))
            topMargin = if (below) 0 else panel.measuredHeight
        })
        layer.addView(menu, FrameLayout.LayoutParams(menuWidth, panel.measuredHeight + arrowH).apply {
            leftMargin = left
            topMargin = max(0, top)
        })
        menu.pivotX = cx - left
        menu.pivotY = cy - max(0, top)
        val behind = (0 until root.childCount).map { root.getChildAt(it) }.map { it to it.importantForAccessibility }
        behind.forEach { (view, _) -> view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS }
        root.addView(layer, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        // The editor and Remove are a tap away, and the menu has a moment to spare once it stands
        layer.postScaled(400) { if (open?.layer === layer) editor.warm() }
        val now = Open(layer, veil, menu, behind)
        now.scale = Sprung(menu as View, floatProperty("menu", { it.scaleX }, { v, s -> v.scaleX = s; v.scaleY = s }), BoardMotion.SCALE_STEP)
        open = now
        veil.fadeTo(VEIL)
        menu.alpha = 0f
        menu.fadeTo(1f)
        if (BoardMotion.moves()) {
            now.scale.set(0.6f)
            now.scale.to(1f, BoardMotion.PAGE)
        }
        activity.onBackPressedDispatcher.addCallback(activity, back)
        back.isEnabled = true
        ViewCompat.setAccessibilityPaneTitle(panel, "${action.name} options")
        panel.post { panel.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED) }
    }

    private fun dp0(value: Float) = (value * activity.resources.displayMetrics.density + 0.5f).toInt()

    private fun tile(action: RemoteAction, theme: ThemeConfig, click: () -> Unit): View {
        val tile = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isFocusable = true
            isClickable = true
            contentDescription = action.description
            setOnClickListener { click() }
        }
        val side = dp0(52f)
        val parent = FrameLayout(activity)
        val face = screen.buttons.face(action, theme, false, parent, 0)
        parent.addView(View(activity).apply { background = face.disc }, FrameLayout.LayoutParams(side, side))
        parent.addView(face.icon.apply { alpha = face.alpha }, FrameLayout.LayoutParams(side, side))
        tile.addView(parent, LinearLayout.LayoutParams(side, side))
        tile.addView(TextView(activity).apply {
            textSize = 11f
            text = action.name.takeIf { paint.measureText(it) <= dp0(66f) } ?: action.short.ifEmpty { action.name }
            setTextColor(theme.secondaryText)
            maxLines = 1
            gravity = Gravity.CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp0(5f) })
        tile.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> parent.animatePress(true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> parent.animatePress(false)
            }
            false
        }
        return tile
    }

    /** The ripple is seen, then the menu goes and the choice starts in the same frame. */
    private fun choose(toEditor: Boolean = false, act: () -> Unit) {
        val now = open ?: return
        if (now.chosen) return
        now.chosen = true
        now.layer.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        val go = Runnable {
            if (open !== now) return@Runnable
            dismiss(toEditor)
            act()
        }
        if (BoardMotion.moves()) now.layer.postDelayed(go, ROW_WAIT_MS) else go.run()
    }

    fun dismiss() = dismiss(toEditor = false)

    private fun dismiss(toEditor: Boolean) {
        val now = open ?: return
        open = null
        now.behind.forEach { (view, was) -> view.importantForAccessibility = was }
        back.remove()
        back.isEnabled = false
        now.layer.gone = true
        now.layer.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        if (BoardMotion.moves()) now.scale.to(0.85f, BoardMotion.SETTLE)
        val from = now.veil.alpha
        now.veil.fadeTo(0f, each = if (toEditor && from > 0f) { alpha -> editor.underVeil(alpha, from) } else null)
        now.menu.fadeTo(0f, then = { (now.layer.parent as? ViewGroup)?.let { it.post { it.removeView(now.layer) } } })
    }

    val isOpen get() = open != null
}
