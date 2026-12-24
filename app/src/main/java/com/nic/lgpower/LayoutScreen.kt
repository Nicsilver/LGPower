package com.nic.lgpower

import android.annotation.SuppressLint
import android.view.View
import android.view.View.MeasureSpec.AT_MOST
import android.view.View.MeasureSpec.EXACTLY
import android.view.View.MeasureSpec.UNSPECIFIED
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.max
import kotlin.math.min

/** What a layout shows of the TV's state. */
data class RemoteState(val volume: Int? = null, val muted: Boolean = false)

/** Everything under a layout's header: it fills the room there is, and scrolls only if it cannot fit. */
abstract class LayoutBody(protected val ui: LayoutUi) : LinearLayout(ui.context) {
    init {
        orientation = VERTICAL
        clipChildren = false
        clipToPadding = false
    }

    /** In px. With less room than this the body scrolls instead of squeezing further. */
    abstract fun minHeight(): Int

    /** Called before every measure, with the exact room in px. */
    protected open fun arrange(widthPx: Int, heightPx: Int) {}

    open fun render(state: RemoteState) {}

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // A scroll view asks with no height first and stretches the answer to its own if that is shorter
        val height = if (MeasureSpec.getMode(heightMeasureSpec) == EXACTLY) MeasureSpec.getSize(heightMeasureSpec)
                     else minHeight()
        arrange(MeasureSpec.getSize(widthMeasureSpec), height)
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, EXACTLY))
    }
}

fun RemoteLayout.createBody(ui: LayoutUi, leftHanded: Boolean): LayoutBody = when (this) {
    RemoteLayout.FULL -> error("The full remote is activity_main")
    RemoteLayout.BIG_DIAL -> BigDialBody(ui)
    RemoteLayout.SLABS -> SlabsBody(ui)
}

/**
 * A layout on screen: the header all of them share (power in the corner, the TV name) with
 * the body under it. The connection dot and the gear are the full remote's own, drawn above this.
 */
@SuppressLint("ViewConstructor")
class LayoutScreen(private val ui: LayoutUi, layout: RemoteLayout, leftHanded: Boolean) : ViewGroup(ui.context) {
    val title = TextView(ui.context)
    private val power = ui.powerButton()
    private val body = layout.createBody(ui, leftHanded)
    private val scroll = ScrollView(ui.context).apply {
        isFillViewport = true
        isVerticalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        addView(body)
    }

    init {
        addView(scroll)
        addView(power)
        addView(title)
        styleRemoteTitle(title, ui.theme)
    }

    fun render(state: RemoteState) = body.render(state)

    private var headerHeight = 0
    private var columnLeft = 0

    private fun exactly(px: Int) = MeasureSpec.makeMeasureSpec(px, EXACTLY)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        // A tablet gets one phone-wide column in the middle
        val column = min(width, ui.dp(480))
        columnLeft = (width - column) / 2
        setMeasuredDimension(width, height)
        power.measure(exactly(ui.dp(56)), exactly(ui.dp(56)))
        // Stays clear of the power button on one side and the dot and gear on the other
        title.measure(MeasureSpec.makeMeasureSpec(column - ui.dp(160), AT_MOST), MeasureSpec.makeMeasureSpec(0, UNSPECIFIED))
        headerHeight = max(ui.dp(75), ui.dp(16) + title.measuredHeight + ui.dp(8))
        scroll.measure(exactly(column), exactly(max(0, height - headerHeight - ui.dp(10))))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val width = r - l
        scroll.layout(columnLeft, headerHeight, columnLeft + scroll.measuredWidth, headerHeight + scroll.measuredHeight)
        val left = columnLeft + ui.dp(16)
        power.layout(left, ui.dp(5), left + power.measuredWidth, ui.dp(5) + power.measuredHeight)
        val tl = (width - title.measuredWidth) / 2
        title.layout(tl, ui.dp(16), tl + title.measuredWidth, ui.dp(16) + title.measuredHeight)
    }
}
