package com.nic.lgpower

import android.annotation.SuppressLint
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import kotlin.math.roundToInt

/**
 * What is on and power at the top, then everything else within a thumb's reach, the dial and the
 * volume changing sides for the left hand.
 */
@SuppressLint("ViewConstructor")
class OneHandBody(ui: LayoutUi, leftHanded: Boolean, shortcuts: List<Shortcut>) : LayoutBody(ui) {
    private val app = line(30f, ui.theme.primaryText).apply { typeface = Typeface.DEFAULT_BOLD }
    private val state = line(17f, ui.theme.secondaryText)
    private val tiles = ShortcutTiles(ui, shortcuts, most = 4, columns = 2)
    private val mute = ui.key(R.drawable.ic_mute, 30, "Mute") { ui.actions.toggleMute() }
    private val keys = ui.row(14,
        ui.key(R.drawable.ic_home, 30, "Home") { ui.actions.press("HOME") } to 1f,
        mute to 1f,
        ui.key(R.drawable.ic_input, 30, "Input") { ui.actions.openInputs() } to 1f)
    private val dial = DialView(ui, okDp = 128, arrowDp = 36)
    private val volume = LevelSlider(ui, vertical = true, radiusDp = 999f, iconDp = 28, endPaddingDp = 18)
    private val thumb = LinearLayout(context)
    private val bottom: LinearLayout

    override val cornerPower get() = false

    init {
        setPadding(ui.dp(16), 0, ui.dp(16), 0)

        val text = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(app, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(state, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        val top = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ui.dp(4), 0, ui.dp(4), 0)
            addView(text, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(ui.powerButton(HAND_TOP, 36), LinearLayout.LayoutParams(ui.dp(HAND_TOP), ui.dp(HAND_TOP))
                .also { it.marginStart = ui.dp(16) })
        }

        val dialCell = dial to LinearLayout.LayoutParams(0, MATCH_PARENT, 1f)
        val volumeCell = volume to LinearLayout.LayoutParams(ui.dp(HAND_VOLUME), MATCH_PARENT)
        (if (leftHanded) listOf(volumeCell, dialCell) else listOf(dialCell, volumeCell)).forEachIndexed { i, (view, params) ->
            if (i > 0) params.marginStart = ui.dp(14)
            thumb.addView(view, params)
        }
        val back = ui.backKey(32) to 1f
        val playPause = ui.playPauseKey(36) to 1.7f
        bottom = if (leftHanded) ui.row(14, playPause, back) else ui.row(14, back, playPause)

        addView(top, LayoutParams(MATCH_PARENT, ui.dp(HAND_TOP)))
        addView(tiles, LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.topMargin = ui.dp(14) })
        // The small keys take the pixels the sized rows leave
        listOf(keys to 1f, thumb to 0f, bottom to 0f).forEach { (row, share) ->
            addView(row, LayoutParams(MATCH_PARENT, 0, share).also { it.topMargin = ui.dp(14) })
        }
    }

    private fun line(sp: Float, color: Int) = ui.text("", sp, color).apply {
        gravity = Gravity.START
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    override fun minHeight() = ui.dp(handMinHeight(tiles.rows))

    override fun render(state: RemoteState) {
        volume.render(state.volume, state.muted)
        ui.showMuted(mute, state.muted)
        app.text = state.now.title
        this.state.text = state.now.detail
        this.state.visibility = if (state.now.detail.isEmpty()) View.GONE else View.VISIBLE
    }

    override fun arrange(widthPx: Int, heightPx: Int) {
        val d = resources.displayMetrics.density
        val s = handSizes((widthPx / d).roundToInt(), (heightPx / d).roundToInt(), tiles.rows)
        tiles.rowHeight = ui.dp(s.tile)
        thumb.layoutParams.height = ui.dp(s.dial)
        bottom.layoutParams.height = ui.dp(s.bottom)
    }
}
