package com.nic.lgpower

import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs

/** The one drag-or-tap gesture of every level control, the full remote's pills included. */
class SliderTouch(
    private val vertical: Boolean,
    private val swipeEnabled: () -> Boolean,
    private val listener: Listener
) : View.OnTouchListener {

    interface Listener {
        /** The finger is down at [pos] on a control [length] long; null once it lifts or starts to drag. */
        fun onPressed(pos: Float?, length: Float)
        fun onTap(pos: Float, length: Float)
        fun onDrag(level: Int)
        fun onDragEnd(level: Int)
        /** The gesture was taken away; [draggedTo] is where a drag had got to. */
        fun onCancel(draggedTo: Int?) {}
        fun onLifted() {}
    }

    private var start = 0f
    private var dragging = false
    // A swipe with swiping off is neither a drag nor a tap, so lifting the finger must not
    // fall through to the tap
    private var swipeIgnored = false
    private var lastHapticLevel = -1
    private var lastLevel = 0

    override fun onTouch(v: View, event: MotionEvent): Boolean {
        val pos = if (vertical) event.y else event.x
        val length = (if (vertical) v.height else v.width).toFloat()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                start = pos
                dragging = false
                swipeIgnored = false
                lastHapticLevel = -1
                v.parent?.requestDisallowInterceptTouchEvent(true)
                listener.onPressed(pos, length)
            }
            MotionEvent.ACTION_MOVE -> {
                val threshold = 10 * v.resources.displayMetrics.density
                if (!dragging && !swipeIgnored && abs(pos - start) > threshold) {
                    listener.onPressed(null, length)
                    if (swipeEnabled()) dragging = true else swipeIgnored = true
                }
                if (dragging) {
                    lastLevel = levelAt(pos, length, vertical)
                    listener.onDrag(lastLevel)
                    if (lastHapticLevel == -1 || abs(lastLevel - lastHapticLevel) >= 3) {
                        v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        lastHapticLevel = lastLevel
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                listener.onPressed(null, length)
                v.parent?.requestDisallowInterceptTouchEvent(false)
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                if (dragging) listener.onDragEnd(levelAt(pos, length, vertical))
                else if (!swipeIgnored) listener.onTap(pos, length)
                listener.onLifted()
            }
            MotionEvent.ACTION_CANCEL -> {
                listener.onPressed(null, length)
                v.parent?.requestDisallowInterceptTouchEvent(false)
                listener.onCancel(if (dragging) lastLevel else null)
            }
            else -> return false
        }
        return true
    }
}
