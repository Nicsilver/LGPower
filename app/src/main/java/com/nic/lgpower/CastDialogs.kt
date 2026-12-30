package com.nic.lgpower

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged

/**
 * Dialogs for the Cast screen, styled from the active app theme instead of the
 * phone's stock AlertDialog chrome. [onCancel] runs for Cancel, Back and taps
 * outside, but not when the dialog is dismissed programmatically.
 */
internal fun Activity.showCastInputDialog(
    title: String,
    message: String,
    hint: String,
    inputType: Int,
    confirmLabel: String,
    maxLength: Int? = null,
    inputTextSize: Float = 18f,
    centerText: Boolean = false,
    confirmEnabled: (String) -> Boolean = { it.isNotBlank() },
    onConfirm: (String) -> Unit,
    onCancel: () -> Unit,
): Dialog {
    val theme = ThemeManager.getActiveTheme(this)
    val d = resources.displayMetrics.density
    fun dp(value: Int) = (value * d).toInt()

    val dialog = Dialog(this)
    val fieldInputType = inputType
    val fieldHint = hint
    val input = EditText(this).apply {
        this.inputType = fieldInputType
        if (maxLength != null) filters = arrayOf(InputFilter.LengthFilter(maxLength))
        setHint(fieldHint)
        textSize = inputTextSize
        gravity = if (centerText) Gravity.CENTER else Gravity.START or Gravity.CENTER_VERTICAL
        isSingleLine = true
        imeOptions = EditorInfo.IME_ACTION_DONE
        setTextColor(theme.primaryText)
        setHintTextColor(theme.secondaryText)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = GradientDrawable().apply {
            setColor(theme.windowBg)
            cornerRadius = 12 * d
            setStroke((1f * d).toInt().coerceAtLeast(1), theme.btnGhostBorder)
        }
    }

    val cancel = castButton("Cancel", accent = false) { dialog.cancel() }
    val confirm = castButton(confirmLabel, accent = true)
    fun refreshConfirm() {
        val enabled = confirmEnabled(input.text.toString())
        confirm.isEnabled = enabled
        confirm.alpha = if (enabled) 1f else 0.35f
    }
    input.doAfterTextChanged { refreshConfirm() }
    refreshConfirm()
    confirm.setOnClickListener {
        val value = input.text.toString()
        if (!confirmEnabled(value)) return@setOnClickListener
        dialog.dismiss()
        onConfirm(value)
    }
    input.setOnEditorActionListener { _, actionId, event ->
        val submit = actionId == EditorInfo.IME_ACTION_DONE ||
            (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
        if (submit && confirmEnabled(input.text.toString())) {
            confirm.performClick()
            true
        } else {
            false
        }
    }
    dialog.setOnCancelListener { onCancel() }

    val buttonRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(
            cancel,
            LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(10) },
        )
        addView(confirm, LinearLayout.LayoutParams(0, dp(48), 1f))
    }
    val content = castCard(
        title = title,
        message = message,
        input = input,
        buttonRow = buttonRow,
    )
    showCastDialog(dialog, content, horizontalMarginDp = 24, showKeyboard = true)
    input.requestFocus()
    input.post {
        getSystemService(InputMethodManager::class.java)
            ?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
    }
    return dialog
}

internal fun Activity.showCastMessageDialog(
    title: String,
    message: String,
    buttonText: String = "OK",
) {
    val dialog = Dialog(this)
    val confirm = castButton(buttonText, accent = true) { dialog.dismiss() }
    val content = castCard(
        title = title,
        message = message,
        input = null,
        buttonRow = confirm,
    )
    showCastDialog(dialog, content, horizontalMarginDp = 24)
}

private fun Activity.castCard(
    title: String,
    message: String,
    input: EditText?,
    buttonRow: View,
): LinearLayout {
    val theme = ThemeManager.getActiveTheme(this)
    val d = resources.displayMetrics.density
    fun dp(value: Int) = (value * d).toInt()

    return LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(20), dp(20), dp(18))
        background = GradientDrawable().apply {
            setColor(theme.surfaceBg)
            cornerRadius = 20 * d
        }
        addView(
            TextView(this@castCard).apply {
                text = title
                textSize = 18f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(theme.primaryText)
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        addView(
            TextView(this@castCard).apply {
                text = message
                textSize = 14f
                setTextColor(theme.secondaryText)
                setLineSpacing(0f, 1.15f)
                setPadding(0, dp(6), 0, 0)
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        if (input != null) {
            addView(
                input,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(16) },
            )
        }
        addView(
            buttonRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(48),
            ).apply { topMargin = dp(18) },
        )
    }
}

private fun Activity.castButton(
    label: String,
    accent: Boolean,
    onClick: (() -> Unit)? = null,
): TextView {
    val theme = ThemeManager.getActiveTheme(this)
    val d = resources.displayMetrics.density
    return TextView(this).apply {
        text = label
        textSize = 15f
        gravity = Gravity.CENTER
        typeface = Typeface.DEFAULT_BOLD
        isClickable = true
        isFocusable = true
        setTextColor(if (accent) theme.btnAccentText else theme.primaryText)
        background = GradientDrawable().apply {
            cornerRadius = 12 * d
            if (accent) {
                setColor(theme.btnAccentBg)
            } else {
                setColor(Color.TRANSPARENT)
                setStroke((1f * d).toInt().coerceAtLeast(1), theme.btnGhostBorder)
            }
        }
        if (onClick != null) setOnClickListener { onClick() }
    }
}

@Suppress("DEPRECATION") // ADJUST_RESIZE keeps the code field above the keyboard on older Android.
private fun Activity.showCastDialog(
    dialog: Dialog,
    content: View,
    horizontalMarginDp: Int,
    showKeyboard: Boolean = false,
) {
    val margin = (horizontalMarginDp * resources.displayMetrics.density).toInt()
    val outer = FrameLayout(this).apply {
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        setPadding(margin, 0, margin, 0)
        addView(
            content,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
    }
    dialog.setContentView(outer)
    dialog.window?.apply {
        setBackgroundDrawableResource(android.R.color.transparent)
        setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
        setGravity(Gravity.CENTER)
        addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        setDimAmount(0.55f)
        if (showKeyboard) {
            setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE,
            )
        }
    }
    dialog.show()
}
