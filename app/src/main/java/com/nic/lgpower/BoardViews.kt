package com.nic.lgpower

import android.content.Context
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.View.MeasureSpec
import android.widget.TextView
import kotlin.math.roundToInt

/** The size of a name under a button, in whole pixels as the XML's own 11sp comes out. */
fun TextView.setNameSize(sp: Float) = setTextSize(TypedValue.COMPLEX_UNIT_PX,
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics).roundToInt().toFloat())

private val sizes = HashMap<Triple<String, Float, Int>, Pair<Int, Int>>()
private var sizesFor: Any? = null

/** Thrown by [TextNameMeasure] once its time is up; what it had measured by then is kept. */
class OutOfTime : RuntimeException(null, null, false, false)

/**
 * Measures names with the very TextView the remote uses for them. What has been measured is kept for
 * as long as text comes out the same, as measuring is most of the work of opening the editor.
 */
class TextNameMeasure(context: Context) : NameMeasure {
    private val label = (LayoutInflater.from(context).inflate(R.layout.remote_cell, null) as View)
        .findViewById<TextView>(R.id.remote_label)

    init {
        val config = context.resources.configuration
        val text = listOf(config.fontScale, config.densityDpi, config.locales)
        if (text != sizesFor) sizes.clear()
        sizesFor = text
    }

    /** From this moment, in [System.nanoTime], a name that is new is not measured any more. */
    var until: Long? = null

    override fun size(text: String, sp: Float, maxWidth: Int) = sizes.getOrPut(Triple(text, sp, maxWidth)) {
        if (until?.let { System.nanoTime() >= it } == true) throw OutOfTime()
        label.setNameSize(sp)
        label.text = text
        label.measure(MeasureSpec.makeMeasureSpec(maxWidth, MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        label.measuredWidth to label.measuredHeight
    }
}

/** What [slots] needs to know about the laid-out remote under [root]. */
fun boardSpec(root: View): BoardSpec {
    val scroll = root.findViewById<View>(R.id.main_scroll)
    val res = root.resources
    val density = res.displayMetrics.density
    fun px(id: Int) = res.getDimensionPixelSize(id)
    fun height(id: Int) = root.findViewById<View>(id).height
    return BoardSpec(
        width = scroll.width, height = scroll.height, density = density,
        screenDp = res.configuration.screenWidthDp.toFloat(),
        margin = px(R.dimen.main_pad_h), marginDp = res.getDimension(R.dimen.main_pad_h) / density,
        powerGap = px(R.dimen.power_row_gap), powerGapDp = res.getDimension(R.dimen.power_row_gap) / density,
        dpad = px(R.dimen.dpad_size), pillWidth = px(R.dimen.pill_width), pillGap = px(R.dimen.pill_gap),
        pillMirror = px(R.dimen.pill_mirror), dialTopGap = px(R.dimen.dpad_top_gap),
        dialBottomGap = px(R.dimen.dpad_bottom_gap),
        titleHeight = height(R.id.tv_main_title), shortcutsHeight = height(R.id.shortcuts_row),
        pillLabelHeight = height(R.id.volume_label)
    )
}
