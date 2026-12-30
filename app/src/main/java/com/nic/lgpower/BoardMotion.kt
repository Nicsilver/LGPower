package com.nic.lgpower

import android.animation.ValueAnimator
import androidx.dynamicanimation.animation.SpringForce

/** The motion of the custom-buttons screens. Mass is always 1; times are at animator scale 1. */
object BoardMotion {

    class Spring(val stiffness: Float, val damping: Float) {
        fun force(target: Float? = null): SpringForce =
            (if (target == null) SpringForce() else SpringForce(target)).setStiffness(stiffness).setDampingRatio(damping)
    }

    /** Making room, rows, the tab line, messages, cancelled gestures. */
    val SETTLE = Spring(700f, 1f)
    /** Scale only: badges, new buttons, checks, pick-up. */
    val POP = Spring(900f, 0.70f)
    /** A dropped button and its trading partner. */
    val LAND = Spring(500f, 0.85f)
    /** The list page, the hold menu, any trip over 250 dp. */
    val PAGE = Spring(450f, 1f)

    const val FADE_MS = 120L
    const val PRESS_IN_MS = 70L
    const val PRESS_OUT_MS = 150L
    /** How long a tapped tile is seen before a swap closes the page. */
    const val SEEN_MS = 110L
    /** A second part of a change, such as the message's disc, starts this much after the first. */
    const val AFTER_MS = 60L
    /** A tab's trip down the list page. */
    const val SCROLL_MS = 350L
    const val MESSAGE_MS = 6_000L

    const val SCALE_STEP = 0.002f

    /** False when animations are removed: then nothing travels or scales. */
    fun moves(): Boolean = ValueAnimator.areAnimatorsEnabled()
}
