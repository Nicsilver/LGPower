package com.nic.lgpower

import android.app.Activity
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/** One row in a [showChecklistSheet]; [id] is handed back to the caller when confirmed. */
data class ChecklistItem(
    val id: String,
    val label: String,
    val checked: Boolean,
)

/**
 * App-styled multi-select bottom sheet for a short list of on/off options.
 *
 * Matches [showPickerSheet] and [showWarningSheet]: same bottom sheet, rounded
 * surface card, theme colours and accent confirmation button, with none of the
 * phone's stock Material checkbox dialog chrome. Rows toggle in place; changes
 * are only handed to [onConfirm] when the confirm button is tapped, so
 * cancelling leaves the current settings untouched.
 */
fun Activity.showChecklistSheet(
    title: String,
    items: List<ChecklistItem>,
    confirmLabel: String = "Done",
    cancelLabel: String = "Cancel",
    onConfirm: (Set<String>) -> Unit,
) {
    val theme = ThemeManager.getActiveTheme(this)
    val d = resources.displayMetrics.density
    fun dp(v: Int) = (v * d).toInt()
    val strokePx = (1.5f * d).toInt().coerceAtLeast(1)

    val dialog = Dialog(this)
    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(16), dp(16), dp(32))
        background = GradientDrawable().apply {
            setColor(theme.windowBg)
            val r = 20 * d
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
    }
    root.addView(TextView(this).apply {
        text = title.uppercase()
        textSize = 12f
        letterSpacing = 0.06f
        setTextColor(theme.sectionLabel)
        setPadding(dp(4), 0, dp(4), dp(8))
    })

    val card = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(theme.surfaceBg)
            cornerRadius = 14 * d
        }
        clipToOutline = true
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
    }

    val selected = items.filter { it.checked }.map { it.id }.toMutableSet()
    val indicators = mutableMapOf<String, TextView>()

    fun refreshIndicator(id: String) {
        val on = id in selected
        indicators[id]?.apply {
            text = if (on) "✓" else ""
            setTextColor(theme.btnAccentText)
            background = GradientDrawable().apply {
                cornerRadius = 6 * d
                if (on) {
                    setColor(theme.btnAccentBg)
                } else {
                    setColor(Color.TRANSPARENT)
                    setStroke(strokePx, ColorUtil.withAlpha(theme.secondaryText, 0x99))
                }
            }
            contentDescription = if (on) "Selected" else "Not selected"
        }
    }

    items.forEach { item ->
        if (card.childCount > 0) {
            card.addView(View(this).apply {
                setBackgroundColor(theme.divider)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
                    .also { it.marginStart = dp(16) }
            })
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            minimumHeight = dp(54)
            background = RippleDrawable(
                ColorStateList.valueOf(ColorUtil.withAlpha(theme.primaryText, 0x2A)),
                null,
                ColorDrawable(Color.WHITE),
            )
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        row.addView(TextView(this).apply {
            text = item.label
            textSize = 15f
            setTextColor(theme.primaryText)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val indicator = TextView(this).apply {
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).also { it.marginStart = dp(12) }
        }
        indicators[item.id] = indicator
        refreshIndicator(item.id)
        row.addView(indicator)
        row.setOnClickListener {
            if (!selected.add(item.id)) selected.remove(item.id)
            refreshIndicator(item.id)
        }
        card.addView(row)
    }
    root.addView(card)

    val buttons = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(14) }
    }
    fun actionButton(label: String, primary: Boolean, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setTextColor(if (primary) theme.btnAccentText else theme.primaryText)
            background = GradientDrawable().apply {
                cornerRadius = 11 * d
                if (primary) {
                    setColor(theme.btnAccentBg)
                } else {
                    setColor(Color.TRANSPARENT)
                    setStroke(dp(1).coerceAtLeast(1), theme.btnGhostBorder)
                }
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).also {
                if (primary) it.marginStart = dp(10)
            }
            setOnClickListener { onClick() }
        }
    buttons.addView(actionButton(cancelLabel, primary = false) { dialog.dismiss() })
    buttons.addView(actionButton(confirmLabel, primary = true) {
        dialog.dismiss()
        onConfirm(selected.toSet())
    })
    root.addView(buttons)

    dialog.setContentView(root)
    dialog.window?.apply {
        setBackgroundDrawableResource(android.R.color.transparent)
        setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
        setGravity(Gravity.BOTTOM)
        addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        setDimAmount(0.5f)
        attributes = attributes.also { it.windowAnimations = android.R.style.Animation_InputMethod }
    }
    dialog.show()
}
