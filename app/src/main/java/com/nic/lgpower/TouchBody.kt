package com.nic.lgpower

import android.annotation.SuppressLint
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import kotlin.math.roundToInt

/** A touchpad tile, a slim volume slider lying under it, then Back, Play/Pause and Home. */
@SuppressLint("ViewConstructor")
class TouchBody(ui: LayoutUi) : LayoutBody(ui) {
    private val volume = LevelSlider(ui, vertical = false, radiusDp = LayoutUi.TILE_RADIUS, iconDp = 32)
    private val keys = ui.row(14,
        ui.backKey(32) to 1f,
        ui.playPauseKey(36) to 1.5f,
        ui.key(R.drawable.ic_home, 32, "Home") { ui.actions.press("HOME") } to 1f)

    init {
        setPadding(ui.dp(16), 0, ui.dp(16), 0)
        addView(TouchPadView(ui), LayoutParams(MATCH_PARENT, 0, 1f))
        listOf(volume, keys).forEach { view ->
            addView(view, LayoutParams(MATCH_PARENT, 0).also { it.topMargin = ui.dp(14) })
        }
    }

    override fun minHeight() = ui.dp(TOUCH_MIN_HEIGHT)

    override fun render(state: RemoteState) = volume.render(state.volume, state.muted)

    override fun arrange(widthPx: Int, heightPx: Int) {
        val d = resources.displayMetrics.density
        val s = touchSizes((heightPx / d).roundToInt())
        volume.layoutParams.height = ui.dp(s.slider)
        keys.layoutParams.height = ui.dp(s.keys)
    }
}
