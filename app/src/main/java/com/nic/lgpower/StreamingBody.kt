package com.nic.lgpower

import android.annotation.SuppressLint
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import kotlin.math.min
import kotlin.math.roundToInt

/** App shortcuts on top, the dial with a key in each corner, the volume and the media keys. */
@SuppressLint("ViewConstructor")
class StreamingBody(ui: LayoutUi, shortcuts: List<Shortcut>) : LayoutBody(ui) {
    private val tiles = ShortcutTiles(ui, shortcuts, most = 8, columns = 4)
    private val dial = DialView(ui, okDp = 200, arrowDp = if (tiles.rows == 1) 36 else 34, okShare = 0.43f)
    private val mute = ui.roundKey(R.drawable.ic_mute, 26, "Mute") { ui.actions.toggleMute() }
    private val ring = FrameLayout(context)
    private val volume = LevelSlider(ui, vertical = false, radiusDp = 999f, iconDp = 28)
    private val strip = LinearLayout(context)

    init {
        setPadding(ui.dp(16), 0, ui.dp(16), 0)
        gravity = Gravity.CENTER_VERTICAL

        ring.addView(dial, FrameLayout.LayoutParams(0, 0, Gravity.CENTER))
        corner(ui.roundKey(R.drawable.ic_home, 26, "Home") { ui.actions.press("HOME") }, Gravity.TOP or Gravity.LEFT)
        corner(mute, Gravity.TOP or Gravity.RIGHT)
        corner(ui.roundKey(R.drawable.ic_back, 26, "Back") { ui.actions.press("BACK") }.apply {
            setOnLongClickListener { ui.actions.press("EXIT"); true }
        }, Gravity.BOTTOM or Gravity.LEFT)
        corner(ui.roundKey(R.drawable.ic_keyboard, 26, "Keyboard") { ui.actions.openKeyboard() },
            Gravity.BOTTOM or Gravity.RIGHT)

        strip.background = ui.rounded(ui.theme.circleBtnBg, LayoutUi.TILE_RADIUS)
        strip.setPadding(ui.dp(10), 0, ui.dp(10), 0)
        media(R.drawable.ic_rewind, 34, "Rewind") { ui.actions.press("REWIND") }
        media(R.drawable.ic_play_pause, 42, "Play/Pause") { ui.actions.playPause() }
        media(R.drawable.ic_fast_forward, 34, "Forward") { ui.actions.press("FASTFORWARD") }

        addView(tiles, LayoutParams(MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        listOf(ring, volume, strip).forEach { addView(it, LayoutParams(MATCH_PARENT, 0).also { p -> p.topMargin = ui.dp(14) }) }
    }

    private fun corner(key: View, gravity: Int) =
        ring.addView(key, FrameLayout.LayoutParams(ui.dp(STREAM_CORNER_KEY), ui.dp(STREAM_CORNER_KEY), gravity))

    private fun media(icon: Int, iconDp: Int, label: String, onClick: () -> Unit) {
        val cell = FrameLayout(context).apply {
            contentDescription = label
            addView(ui.icon(icon), FrameLayout.LayoutParams(ui.dp(iconDp), ui.dp(iconDp), Gravity.CENTER))
            ui.tap(this, LayoutUi.TILE_RADIUS, LayoutUi.TILE_SCALE, onClick)
        }
        strip.addView(cell, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
    }

    override fun minHeight() = ui.dp(streamMinHeight(tiles.rows))

    override fun render(state: RemoteState) {
        volume.render(state.volume, state.muted)
        ui.showMuted(mute, state.muted, radiusDp = null)
    }

    override fun arrange(widthPx: Int, heightPx: Int) {
        val d = resources.displayMetrics.density
        val s = streamSizes((widthPx / d).roundToInt(), (heightPx / d).roundToInt(), tiles.rows)
        tiles.rowHeight = ui.dp(s.tile)
        ring.layoutParams.height = ui.dp(s.dial)
        dial.layoutParams.width = ui.dp(s.dial)
        dial.layoutParams.height = ui.dp(s.dial)
        volume.layoutParams.height = ui.dp(s.volume)
        // Taken from the pixels left, so dp rounding cannot push its bottom edge off the screen
        val used = tiles.rows * ui.dp(s.tile) + (tiles.rows - 1) * ui.dp(TILE_GAP) +
            ui.dp(s.dial) + ui.dp(s.volume) + 3 * ui.dp(14)
        strip.layoutParams.height = min(ui.dp(s.strip), heightPx - used)
    }
}
