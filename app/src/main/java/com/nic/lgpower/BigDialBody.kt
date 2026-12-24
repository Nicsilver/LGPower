package com.nic.lgpower

import android.annotation.SuppressLint
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import kotlin.math.roundToInt

/** Large arrows and OK, the volume under them, Back and Play/Pause at the bottom. */
@SuppressLint("ViewConstructor")
class BigDialBody(ui: LayoutUi) : LayoutBody(ui) {
    private val dial = DialView(ui, okDp = 168, arrowDp = 42)
    private val volume = LevelSlider(ui, vertical = false, radiusDp = 999f, iconDp = 32)
    private val back = ui.backKey(36)
    private val playPause = ui.playPauseKey(42)
    private val keys = ui.row(22, back to 1f, playPause to 1.45f)

    init {
        gravity = Gravity.CENTER
        addView(dial)
        addView(volume, LayoutParams(MATCH_PARENT, 0).also { it.leftMargin = ui.dp(16); it.rightMargin = ui.dp(16) })
        addView(keys, LayoutParams(MATCH_PARENT, 0).also { it.leftMargin = ui.dp(16); it.rightMargin = ui.dp(16) })
    }

    override fun minHeight() = ui.dp(BIG_DIAL_MIN_HEIGHT)

    override fun render(state: RemoteState) = volume.render(state.volume, state.muted)

    override fun arrange(widthPx: Int, heightPx: Int) {
        val d = resources.displayMetrics.density
        val s = bigDialSizes((widthPx / d).roundToInt(), (heightPx / d).roundToInt())
        (dial.layoutParams as LayoutParams).apply { width = ui.dp(s.dial); height = ui.dp(s.dial) }
        (volume.layoutParams as LayoutParams).apply { height = ui.dp(s.slider); topMargin = ui.dp(s.gap) }
        (keys.layoutParams as LayoutParams).apply { height = ui.dp(s.keys); topMargin = ui.dp(s.gap) }
        // The two keys keep the same gap between them as the rows have
        (playPause.layoutParams as LayoutParams).marginStart = ui.dp(s.gap)
    }
}
