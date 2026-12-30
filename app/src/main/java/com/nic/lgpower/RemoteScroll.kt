package com.nic.lgpower

import android.content.Context
import android.util.AttributeSet
import android.widget.ScrollView

/** The full remote's scroll, which says how much room there is before the remote is measured into it. */
class RemoteScroll(context: Context, attrs: AttributeSet?) : ScrollView(context, attrs) {

    var beforeMeasure: ((width: Int, height: Int) -> Unit)? = null

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        beforeMeasure?.invoke(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
