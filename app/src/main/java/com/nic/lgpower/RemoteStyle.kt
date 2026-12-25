package com.nic.lgpower

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

// Styling of activity_main's views, shared by the remote screen and the Layout page's
// picture of it

fun styleRemoteViews(root: View, theme: ThemeConfig) {
    ThemeManager.applyToRoot(root, theme)
    val iconTint = ColorStateList.valueOf(theme.circleBtnIconTint)
    listOf(R.id.btn_keyboard, R.id.btn_play_pause, R.id.btn_home, R.id.btn_input,
           R.id.btn_back, R.id.btn_settings, R.id.btn_picture,
           R.id.btn_sound,
           R.id.btn_up, R.id.btn_down, R.id.btn_left, R.id.btn_right,
           R.id.btn_mute, R.id.btn_screen_off,
           R.id.btn_volume_up, R.id.btn_volume_down,
           R.id.btn_brightness_up, R.id.btn_brightness_down,
           R.id.btn_media_rew, R.id.btn_media_play, R.id.btn_media_pause, R.id.btn_media_ff)
        .forEach { id -> root.findViewById<ImageButton>(id)?.imageTintList = iconTint }
    styleMediaButton(root, theme, open = false)
    // Touchpad icon is an ImageView (no button wrapper has the icon directly)
    root.findViewById<ImageView>(R.id.iv_touchpad_icon)?.imageTintList = iconTint
    root.findViewById<ImageView>(R.id.iv_dpad_icon)?.imageTintList = iconTint
    // App settings gear: tint with primaryText so it's visible in both modes
    root.findViewById<ImageButton>(R.id.btn_app_settings)?.imageTintList =
        ColorStateList.valueOf(theme.primaryText)
    // OK button: slightly lighter than the d-pad ring, same text color as theme
    val okBtn = root.findViewById<Button>(R.id.btn_ok)
    okBtn?.background = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(theme.dpadOkBg)
    }
    okBtn?.setTextColor(theme.primaryText)
    val density = root.resources.displayMetrics.density
    root.findViewById<View>(R.id.pad_surface)?.let {
        styleTouchpad(it, root.findViewById(R.id.iv_pad_icon), theme, radiusDp = 28f)
    }
    // Numpad dialer: type colors and ghost-key fills derived from the theme so the
    // chrome-less look holds on light themes too
    fun ghostKey() = GradientDrawable().apply {
        cornerRadius = 18f * density
        setColor((theme.primaryText and 0x00FFFFFF) or (0x0C shl 24))
    }
    root.findViewById<Button>(R.id.btn_numpad)?.setTextColor(theme.primaryText)
    listOf(R.id.btn_num_0, R.id.btn_num_1, R.id.btn_num_2, R.id.btn_num_3,
           R.id.btn_num_4, R.id.btn_num_5, R.id.btn_num_6, R.id.btn_num_7,
           R.id.btn_num_8, R.id.btn_num_9, R.id.btn_num_dash,
           R.id.btn_np_ch_up, R.id.btn_np_ch_down, R.id.btn_np_enter)
        .forEach { id -> root.findViewById<Button>(id)?.apply {
            setTextColor(theme.primaryText)
            background = ghostKey()
        } }
    root.findViewById<Button>(R.id.btn_num_list)?.apply {
        setTextColor(theme.secondaryText)
        background = ghostKey()
    }
    listOf(R.id.btn_np_guide, R.id.btn_np_info, R.id.btn_np_cc, R.id.btn_np_exit, R.id.btn_np_tv)
        .forEach { id -> root.findViewById<Button>(id)?.setTextColor(theme.secondaryText) }
    root.findViewById<TextView>(R.id.tv_np_readout)?.setTextColor(
        (theme.primaryText and 0x00FFFFFF) or (0x40 shl 24))
    root.findViewById<ImageButton>(R.id.btn_numpad_close)?.imageTintList = iconTint
}

// Lit while its row is open. Inverted from the theme: on light themes the resting button is
// already white, so a fixed white would not show
fun styleMediaButton(root: View, theme: ThemeConfig, open: Boolean) {
    root.findViewById<ImageButton>(R.id.btn_media)?.apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (open) theme.primaryText else theme.circleBtnBg)
        }
        imageTintList = ColorStateList.valueOf(if (open) theme.windowBg else theme.circleBtnIconTint)
    }
}

/** The TV name with its chevron, at the top of every remote. */
fun styleRemoteTitle(title: TextView, theme: ThemeConfig) {
    val d = title.resources.displayMetrics.density
    fun dp(v: Int) = (v * d).roundToInt()
    // Whole pixels, as a size set in XML is; a fraction changes the letter spacing
    val px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 20f, title.resources.displayMetrics)
    title.setTextSize(TypedValue.COMPLEX_UNIT_PX, px.roundToInt().toFloat())
    title.typeface = android.graphics.Typeface.DEFAULT_BOLD
    title.setTextColor(theme.primaryText)
    title.gravity = Gravity.CENTER
    title.maxWidth = dp(240)
    title.maxLines = 1
    title.ellipsize = TextUtils.TruncateAt.END
    title.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_chevron_down, 0)
    title.compoundDrawablePadding = dp(4)
    title.compoundDrawableTintList = ColorStateList.valueOf(theme.secondaryText)
    title.setPadding(dp(12), dp(4), dp(12), dp(4))
    // Pressed state hugs the text as a rounded pill; the borderless ripple is a circle
    title.background = RippleDrawable(
        ColorStateList.valueOf(ColorUtil.withAlpha(theme.primaryText, 0x22)),
        null,
        GradientDrawable().apply { cornerRadius = 12 * d; setColor(Color.WHITE) })
}

/** The full remote's shortcut pills; [onTap] is null for a picture of them. */
fun fillShortcutRows(
    container: LinearLayout,
    shortcuts: List<WebOsClient.TvApp>,
    theme: ThemeConfig,
    colorOf: (String) -> Int?,
    onTap: ((WebOsClient.TvApp) -> Unit)?
) {
    val context = container.context
    container.removeAllViews()
    val density = context.resources.displayMetrics.density
    val gap = (8 * density).toInt()
    val rowHeight = (52 * density).toInt()

    // One row up to 2 shortcuts, otherwise two rows split as evenly as possible
    val perRow = if (shortcuts.size <= 2) shortcuts.size else (shortcuts.size + 1) / 2
    val chunks = shortcuts.chunked(perRow.coerceAtLeast(1))

    chunks.forEachIndexed { rowIndex, chunk ->
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, rowHeight
            ).also { if (rowIndex > 0) it.topMargin = gap }
        }

        chunk.forEachIndexed { colIndex, app ->
            val pillBg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 16 * density
                setColor(colorOf(app.id) ?: theme.circleBtnBg)
            }

            val item = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                background = pillBg
                if (onTap != null) {
                    isClickable = true
                    isFocusable = true
                    setForegroundRipple(rippleColor(theme), 16f)
                    setOnTouchListener { v, event ->
                        when (event.action) {
                            android.view.MotionEvent.ACTION_DOWN -> v.animatePress(true, 0.95f)
                            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> v.animatePress(false)
                        }
                        false
                    }
                    setOnClickListener { onTap(app) }
                }
            }

            val label = TextView(context).apply {
                text = app.title
                textSize = if (perRow >= 3) 12f else 14f
                setTextColor(0xFFFFFFFF.toInt())
                setTypeface(null, android.graphics.Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            item.addView(label)

            val params = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            if (colIndex > 0) params.marginStart = gap
            row.addView(item, params)
        }

        container.addView(row)
    }
}

/** The pad standing in for the d-pad, [swapped] back to arrows until the next tap outside. */
fun showPadMode(root: View, pad: Boolean, swapped: Boolean) {
    root.findViewById<View>(R.id.dpad_group).visibility = if (pad && !swapped) View.GONE else View.VISIBLE
    root.findViewById<View>(R.id.pad_surface).visibility = if (pad && !swapped) View.VISIBLE else View.GONE
    root.findViewById<View>(R.id.touchpad_col).visibility = if (pad) View.GONE else View.VISIBLE
    root.findViewById<View>(R.id.dpad_btn_col).visibility = if (pad) View.VISIBLE else View.GONE
}

/** The right pill's icons and level bar, which the channel buttons do without. */
fun showRightPillMode(root: View, channel: Boolean) {
    root.findViewById<View>(R.id.brightness_bar).visibility = if (channel) View.INVISIBLE else View.VISIBLE
    root.findViewById<ImageButton>(R.id.btn_brightness_up)
        .setImageResource(if (channel) R.drawable.ic_channel_up else R.drawable.ic_brightness_up)
    root.findViewById<ImageButton>(R.id.btn_brightness_down)
        .setImageResource(if (channel) R.drawable.ic_channel_down else R.drawable.ic_brightness_down)
}

/** The touchpad's fill and icon, shared by the full remote's pad and the Touch layout's. */
fun styleTouchpad(pad: View, icon: ImageView, theme: ThemeConfig, radiusDp: Float) {
    pad.background = GradientDrawable().apply {
        cornerRadius = radiusDp * pad.resources.displayMetrics.density
        setColor(theme.dpadRingBg)
    }
    icon.imageTintList = ColorStateList.valueOf(theme.secondaryText)
}
