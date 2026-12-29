package com.nic.lgpower

import android.app.Activity
import android.app.Dialog
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.nic.lgpower.WebOsClient.TypeResult

/** The bottom sheet behind the Keyboard button. What it does is in [KeyboardSession]. */
class KeyboardSheet(
    private val activity: Activity,
    private val client: WebOsClient,
    private val prefs: SharedPreferences,
    private val onClosed: () -> Unit,
) : KeyboardField, KeyboardInput.Host {

    private val dialog = Dialog(activity)
    private val handler = Handler(Looper.getMainLooper())
    private val theme = ThemeManager.getActiveTheme(activity)
    private val density = activity.resources.displayMetrics.density
    private val input: KeyboardInput
    private val session: KeyboardSession
    private var inputKind = -1
    private val tv = TvStore.activeId(prefs)
    @Volatile private var closed = false

    init {
        dialog.setContentView(R.layout.dialog_keyboard_input)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.88f)
            attributes = attributes.also { it.windowAnimations = android.R.style.Animation_InputMethod }
        }
        input = view(R.id.keyboard_input)
        session = KeyboardSession(KeyboardMode.load(prefs), TypingSupport.isRefused(prefs), this, ::run,
            { KeyboardMode.save(prefs, it) }, SystemClock::uptimeMillis,
            { delay, action -> handler.postDelayed(action, delay) })
    }

    private fun <T : View> view(id: Int): T = dialog.findViewById(id)

    private fun dp(value: Int) = value * density

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius)
    }

    /** Opens the sheet and returns what closes it and stops its TV subscription. */
    fun show(): () -> Unit {
        view<View>(R.id.keyboard_card).background = rounded(theme.circleBtnBg, 23)
        view<View>(R.id.keyboard_modes).background = rounded(theme.windowBg, 17)
        view<View>(R.id.keyboard_status).background = rounded(theme.circleBtnBg, 16)
        input.setTextColor(theme.primaryText)
        input.setHintTextColor(theme.secondaryText)
        input.host = this

        view<View>(R.id.keyboard_mode_send).setOnClickListener { tick(it); session.switchMode(KeyboardMode.SEND) }
        view<View>(R.id.keyboard_mode_direct).setOnClickListener { tick(it); session.switchMode(KeyboardMode.DIRECT) }

        val send = view<ImageButton>(R.id.keyboard_send)
        send.background = InsetDrawable(GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#555555"))
        }, dp(4).toInt())
        send.imageTintList = ColorStateList.valueOf(Color.WHITE)
        send.setOnClickListener { tick(it); session.action() }

        val backspace = view<ImageButton>(R.id.keyboard_backspace)
        val enter = view<ImageButton>(R.id.keyboard_enter)
        listOf(backspace, enter).forEach { it.imageTintList = ColorStateList.valueOf(theme.primaryText) }
        backspace.setOnClickListener { tick(it); session.backspaceButton() }
        backspace.setOnLongClickListener { button ->
            if (!session.clearField(client.keyboardTextLength)) repeatBackspace(button)
            true
        }
        ViewCompat.replaceAccessibilityAction(backspace,
            AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_LONG_CLICK, "Clear the TV's field", null)
        enter.setOnClickListener { tick(it); session.enter() }

        input.setOnEditorActionListener { _, _, event ->
            // A key press arrives in onKeyDown; this is the keyboard's action button
            if (event != null) false else { tick(input); session.action(); true }
        }

        val stopFocusWatch = client.watchKeyboardFocus { focus, moved ->
            activity.runOnUiThread { if (dialog.isShowing) session.focusChanged(focus, moved) }
        }
        activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
        dialog.setOnDismissListener {
            closed = true
            stopFocusWatch()
            activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_UNSPECIFIED)
            onClosed()
        }

        render()
        dialog.show()
        input.requestFocus()

        // A firmware update lifts the refusal; the version is read now, so the sheet leaves search
        // mode on its own when the TV reports a new one
        Thread {
            client.refreshSoftwareVersion()
            activity.runOnUiThread {
                if (dialog.isShowing && !TypingSupport.isRefused(prefs)) session.refusalLifted()
            }
        }.start()
        return {
            stopFocusWatch()
            close()
        }
    }

    private fun tick(v: View) {
        v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }

    private fun repeatBackspace(button: View) {
        object : Runnable {
            override fun run() {
                session.backspaceButton()
                if (button.isPressed && dialog.isShowing) handler.postDelayed(this, REPEAT_MS)
            }
        }.run()
    }

    private fun run(op: TypeOp, done: (TypeResult) -> Unit) {
        Thread {
            val result = when {
                // Work left from a closed sheet must not reach a TV picked since
                TvStore.activeId(prefs) != tv -> TypeResult.Failed("Typing stopped, you switched TV")
                // In standby a TV can keep the socket open and answer every call with success
                client.confirmedOff() -> TypeResult.Failed("The TV is off")
                else -> when (op) {
                    is TypeOp.Insert -> client.typeText(op.text)
                    is TypeOp.SendDraft -> client.typeText(op.text)
                    is TypeOp.Delete -> client.deleteCharacters(op.count) { closed }
                    TypeOp.Enter -> client.sendEnterKey()
                    is TypeOp.Search -> search(op.text)
                }
            }
            if (result === TypeResult.Refused) TypingSupport.markRefused(prefs)
            handler.post { done(result) }
        }.start()
    }

    private fun search(text: String): TypeResult = when (val r = client.openInBrowser(text)) {
        is WebOsClient.Result.Success -> TypeResult.Typed
        is WebOsClient.Result.NeedsPairing -> TypeResult.NeedsPairing
        is WebOsClient.Result.Error -> TypeResult.Failed(
            if (isPermissionError(r.message)) "This TV won't open links from this app" else r.shown)
    }

    // ── KeyboardField ─────────────────────────────────────────────────────────

    override val text get() = input.text?.toString().orEmpty()
    override val composingStart get() = input.text?.let { BaseInputConnection.getComposingSpanStart(it) } ?: -1
    override val composingEnd get() = input.text?.let { BaseInputConnection.getComposingSpanEnd(it) } ?: -1

    override fun replace(text: String) = input.replace(text)

    override fun close() {
        if (dialog.isShowing) dialog.dismiss()
    }

    override fun failed(message: String) {
        if (!dialog.isShowing && !activity.isFinishing) Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }

    override fun render() {
        view<View>(R.id.keyboard_modes).visibility = shownIf(!session.searchOnly)
        paintMode(R.id.keyboard_mode_send, R.id.keyboard_mode_send_icon, R.id.keyboard_mode_send_label,
            session.mode == KeyboardMode.SEND)
        paintMode(R.id.keyboard_mode_direct, R.id.keyboard_mode_direct_icon, R.id.keyboard_mode_direct_label,
            session.mode == KeyboardMode.DIRECT)

        view<ImageView>(R.id.keyboard_tv).apply {
            visibility = shownIf(session.direct)
            imageTintList = ColorStateList.valueOf(if (text.isEmpty()) theme.secondaryText else theme.primaryText)
        }
        input.showHint(session.placeholder)

        val buttons = session.buttons
        view<View>(R.id.keyboard_backspace).visibility = shownIf(buttons == FieldButtons.KEYS)
        view<View>(R.id.keyboard_enter).visibility = shownIf(buttons == FieldButtons.KEYS)
        view<ImageButton>(R.id.keyboard_send).apply {
            visibility = shownIf(buttons != FieldButtons.KEYS)
            setImageResource(if (buttons == FieldButtons.SEARCH) R.drawable.ic_search else R.drawable.ic_send)
            contentDescription = if (buttons == FieldButtons.SEARCH) "Search on the TV" else "Send"
            isEnabled = !session.sending
        }

        view<TextView>(R.id.keyboard_status).apply {
            val status = session.status
            visibility = shownIf(status != null)
            if (status != null) {
                if (this.text.toString() != status.text) this.text = status.text
                setTextColor(if (status.isError) 0xFFE05555.toInt() else theme.secondaryText)
            }
        }
        configureInput()
    }

    private fun shownIf(shown: Boolean) = if (shown) View.VISIBLE else View.GONE

    private fun paintMode(half: Int, icon: Int, label: Int, selected: Boolean) {
        val color = if (selected) theme.btnAccentText else theme.secondaryText
        view<LinearLayout>(half).apply {
            isSelected = selected
            background = if (selected) rounded(theme.btnAccentBg, 17) else null
        }
        view<ImageView>(icon).imageTintList = ColorStateList.valueOf(color)
        view<TextView>(label).setTextColor(color)
    }

    // Changing these restarts the keyboard's session, so only on a real change
    private fun configureInput() {
        val kind = when {
            session.searchOnly -> 2
            session.direct -> 1
            else -> 0
        }
        if (kind == inputKind) return
        inputKind = kind
        input.imeOptions = when (kind) {
            2 -> EditorInfo.IME_ACTION_SEARCH
            // The keyboard then shows a return key and sends Enter
            1 -> EditorInfo.IME_ACTION_NONE
            else -> EditorInfo.IME_ACTION_SEND
        }
        input.inputType = InputType.TYPE_CLASS_TEXT or
            (if (kind == 1) InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS else 0)
        input.setSelection(input.length())
        activity.getSystemService(InputMethodManager::class.java)?.restartInput(input)
    }

    // ── KeyboardInput.Host ────────────────────────────────────────────────────

    override fun changed() = session.textChanged()
    override fun emptyBackspace(source: BackspaceSource, at: Long) = session.emptyBackspace(source, at)
    override fun enter() = session.action()
    override val pinCaret get() = session.direct

    private companion object {
        const val REPEAT_MS = 100L
    }
}
