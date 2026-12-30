package com.nic.lgpower

import android.animation.ValueAnimator
import androidx.dynamicanimation.animation.SpringForce
import kotlin.math.exp
import kotlin.math.sqrt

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
    /** How long a tapped tile is seen before a swap closes the page. */
    const val SEEN_MS = 110L
    /** A second part of a change, such as the message's disc, starts this much after the first. */
    const val AFTER_MS = 60L
    /** A tab's trip down the list page. */
    const val SCROLL_MS = 350L
    const val MESSAGE_MS = 6_000L

    const val SCALE_STEP = 0.002f

    /** A way the screen can run: its id, size in px and frames a second. */
    data class ScreenMode(val id: Int, val width: Int, val height: Int, val rate: Float)

    /** The fastest of [modes] that keeps the resolution of [now], or null where that is no faster. */
    fun faster(modes: List<ScreenMode>, now: ScreenMode): ScreenMode? =
        modes.filter { it.width == now.width && it.height == now.height }.maxByOrNull { it.rate }
            ?.takeIf { it.rate > now.rate + 1f }

    /**
     * How long after the list page starts to leave its top edge is about to pass [share] of the
     * screen's height, so that a change low on the remote is not played while still covered.
     */
    fun pagePast(share: Float): Long {
        val speed = sqrt(PAGE.stiffness)
        val to = share.coerceIn(0.65f, 0.92f)
        var t = 0f
        while (1f - (1f + speed * t) * exp(-speed * t) < to) t += 0.005f
        return ((t - 0.030f) * 1000).toLong()
    }

    /** False when animations are removed: then nothing travels or scales. */
    fun moves(): Boolean = ValueAnimator.areAnimatorsEnabled()
}
