package com.nic.lgpower

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.widget.FrameLayout
import android.widget.ScrollView

/** The full remote's scroll, which says how much room there is before the remote is measured into it. */
class RemoteScroll(context: Context, attrs: AttributeSet?) : ScrollView(context, attrs) {

    var beforeMeasure: ((width: Int, height: Int) -> Unit)? = null

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        beforeMeasure?.invoke(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

/** What scrolls: the remote, and the editor's board over it. */
class RemotePage(context: Context, attrs: AttributeSet?) : FrameLayout(context, attrs) {

    /**
     * Lays [child] over the rest without a layout pass for the window, which would measure the whole
     * remote again while a button is held.
     */
    fun slipIn(child: View) {
        addViewInLayout(child, -1, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT), true)
        child.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        child.layout(0, 0, child.measuredWidth, child.measuredHeight)
        invalidate()
    }

    fun slipOut(child: View) {
        removeViewInLayout(child)
        invalidate()
    }
}
