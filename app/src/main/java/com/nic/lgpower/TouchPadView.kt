package com.nic.lgpower

import android.annotation.SuppressLint
import android.graphics.Rect
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.core.view.ViewCompat
import kotlin.math.min

/** The full remote's touchpad as a square-cornered surface that reaches both screen edges. */
@SuppressLint("ViewConstructor")
class TouchPadView(private val ui: LayoutUi) : FrameLayout(ui.context) {

    init {
        val icon = ImageView(context).apply {
            setImageResource(R.drawable.ic_touchpad)
            alpha = 0.45f
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(icon, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        styleTouchpad(this, icon, ui.theme, radiusDp = 0f)
        isClickable = true
        contentDescription = "Touchpad"
        ui.actions.touchpad(this)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        // A drag from either screen edge would be taken as Back. Android honours at most 200 dp of
        // exclusion height per edge, so it goes low on the pad, where a thumb drags most
        val tall = min(ui.dp(200), height)
        val from = (height * 3 / 4 - tall / 2).coerceIn(0, height - tall)
        ViewCompat.setSystemGestureExclusionRects(this,
            if (ui.live) listOf(Rect(0, from, width, from + tall)) else emptyList())
    }
}
