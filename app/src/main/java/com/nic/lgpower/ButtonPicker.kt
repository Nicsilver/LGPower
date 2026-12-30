package com.nic.lgpower

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Outline
import android.hardware.ConsumerIrManager
import android.os.Build
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/** Whether the list page puts a new button on the remote or changes one. */
sealed interface PickMode {
    /** Stays open for more. */
    object Add : PickMode
    /** Closes after one pick; [current] is the action id being replaced. */
    data class Swap(val current: String) : PickMode
}

enum class PickResult { Landed, RowFull }

class PickRequest(
    val mode: PickMode,
    /** The action ids on the remote right now; asked again after every change. */
    val onRemote: () -> Collection<String>,
    /** Called at once on a tap. */
    val onPick: (id: String) -> PickResult,
    /** The page starts to leave. */
    val onClosing: () -> Unit = {},
    val onClosed: () -> Unit = {},
    /** Takes the last pick back again; without it the message offers no Undo. */
    val onUndo: (() -> Unit)? = null
)

/**
 * The "Add a button" page, a full-screen layer over whatever the activity shows. It lists every
 * action and hands the chosen id to the [PickRequest]; it never changes the remote itself.
 */
class ButtonPicker(
    private val activity: AppCompatActivity,
    private val client: WebOsClient,
    private val prefs: SharedPreferences
) {
    private var overlay: FrameLayout? = null
    private lateinit var veil: View
    private lateinit var sheet: PickerPage
    private lateinit var message: PickerMessage
    private lateinit var slide: SpringAnimation
    private var builtFor: ThemeConfig? = null

    private var request: PickRequest? = null
    private var closing = false
    private var swapping = false
    private var corner = 0f
    private var softInput = 0
    private val hidden = ArrayList<Pair<View, Int>>()

    /** The TV that did not answer when last asked for its apps; the page opens saying so. */
    private var silentTv: String? = null
    private val offline get() = tv.let { it != null && it == silentTv }
    private var fetching = false
    private var waitingData = false

    val isOpen: Boolean get() = request != null && !closing

    private val content get() = activity.findViewById<ViewGroup>(android.R.id.content)
    private val tv get() = TvStore.activeId(prefs)

    /** Builds the page and asks the TV for its apps once things are quiet, so the first opening is like any other. */
    fun prewarm() {
        Looper.myQueue().addIdleHandler {
            if (!activity.isDestroyed) {
                build()
                if (request == null) {
                    sheet.setData(data())
                    drawUnseen()
                }
                refresh()
            }
            false
        }
    }

    // A view is only turned into drawing commands when it is first shown, which for this many
    // would make the first opening stutter. So it is shown once below the screen
    private fun drawUnseen() {
        val page = overlay ?: return
        if (request != null) return
        sheet.translationY = activity.resources.displayMetrics.heightPixels.toFloat()
        page.visibility = View.VISIBLE
        page.postOnAnimation { page.postOnAnimation { if (request == null) page.visibility = View.INVISIBLE } }
    }

    fun open(request: PickRequest) {
        // Opened again while leaving: the page turns round where it is
        val leaving = this.request.takeIf { closing }
        if (this.request != null && !closing) return
        leaving?.onClosed?.invoke()
        build()
        val page = overlay!!
        this.request = request
        closing = false
        swapping = false
        sheet.reset()
        // The ripple of the tap that last closed it is still half way through
        if (leaving == null) page.jumpDrawablesToCurrentState()
        sheet.setData(data())
        sheet.setTitle(title(request.mode))
        sheet.setOnRemote(onRemote(request), animate = false)
        ViewCompat.setAccessibilityPaneTitle(sheet, title(request.mode))
        message.clear()

        backCallback.remove()
        activity.onBackPressedDispatcher.addCallback(activity, backCallback)
        backCallback.isEnabled = true

        if (leaving == null) {
            softInput = activity.window.attributes.softInputMode
            hideBehind(page)
            page.visibility = View.VISIBLE
            page.isClickable = true
            ViewCompat.requestApplyInsets(page)
        }
        val start = start@{
            // Closed again before it was ever drawn
            if (closing || this.request !== request) return@start
            if (leaving == null) {
                sheet.translationY = page.height.toFloat()
                sheet.scaleX = 1f
                sheet.scaleY = 1f
                veil.alpha = 0f
            }
            round(activity.dpF(24f))
            veil.animate().alpha(VEIL).setDuration(BoardMotion.FADE_MS).setInterpolator(DecelerateInterpolator()).start()
            slide.animateToFinalPosition(0f)
        }
        if (page.height > 0 && !page.isLayoutRequested) start() else {
            sheet.translationY = activity.resources.displayMetrics.heightPixels.toFloat()
            page.doOnPreDraw { start() }
        }
        page.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        refresh()
    }

    fun close() {
        val current = request ?: return
        if (closing) return
        closing = true
        sheet.hideKeyboard()
        current.onClosing()
        message.dismiss()
        round(activity.dpF(24f).coerceAtLeast(corner))
        veil.animate().alpha(0f).setDuration(BoardMotion.FADE_MS * 2).start()
        slide.animateToFinalPosition(overlay!!.height.toFloat())
    }

    /** What the list calls the action [id], which the remote needs for apps and inputs. */
    fun nameOf(id: String): String? {
        val titles = knownTitles()
        val inputs = client.cachedInputs().associate { it.id to it.label }
        val pictures = PictureModes.forSavedTv(prefs, tv, current = null).toMap()
        return ButtonActions.find(id, appTitle = { titles[it] }, inputLabel = { inputs[it] },
            pictureLabel = { pictures[it] })?.name
    }

    // The app shortcuts sit on the full remote too, so their apps get a check like any button
    private fun onRemote(request: PickRequest): Set<String> = request.onRemote().toSet() +
        client.loadShortcuts(tv).map { ButtonActions.APP_PREFIX + it.id }

    private fun title(mode: PickMode) = when (mode) {
        PickMode.Add -> "Add a button"
        is PickMode.Swap -> nameOf(mode.current)?.let { "Swap $it" } ?: "Swap button"
    }

    // ── Building ───────────────────────────────────────────────────────────────

    private fun build() {
        val theme = ThemeManager.getActiveTheme(activity)
        overlay?.let {
            if (builtFor == theme) return
            content.removeView(it)
        }
        builtFor = theme
        val colors = PickerColors(theme)
        veil = View(activity).apply { setBackgroundColor(colors.page); alpha = 0f }
        // Trying again keeps the card until the TV answers, or the page would jump twice
        sheet = PickerPage(activity, colors, ::appColor, ::pick, ::close, onRetry = ::refresh, onSearch = {
            // Asked for only now: changing it lays the whole window out again
            @Suppress("DEPRECATION")
            activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        })
        sheet.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                // Longer than the page, so only its top corners are round
                outline.setRoundRect(0, 0, view.width, view.height + corner.toInt(), corner)
            }
        }
        // The page is the window's colour, so on a light theme only its shadow shows where it ends
        sheet.elevation = activity.dpF(12f)
        message = PickerMessage(activity, colors)
        val page = object : FrameLayout(activity) {
            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                super.onSizeChanged(w, h, oldw, oldh)
                sheet.invalidateOutline()
            }
        }.apply {
            visibility = View.INVISIBLE
            elevation = activity.dpF(12f)
            outlineProvider = null
            addView(veil)
            addView(sheet)
            addView(message, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
                marginStart = activity.dp(16)
                marginEnd = activity.dp(16)
            })
        }
        ViewCompat.setOnApplyWindowInsetsListener(page) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val keyboard = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            sheet.setInsets(bars.left, bars.top, bars.right, bars.bottom, keyboard)
            message.lift(maxOf(bars.bottom, keyboard) + activity.dp(10))
            insets
        }
        // The message rides up and down with the keyboard rather than jumping to where it ends
        ViewCompat.setWindowInsetsAnimationCallback(page, object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
            private var start = 0
            private var end = 0
            private fun bottom() = IntArray(2).also { message.getLocationInWindow(it) }[1] - message.translationY.toInt()

            override fun onPrepare(animation: WindowInsetsAnimationCompat) { start = bottom() }

            override fun onStart(animation: WindowInsetsAnimationCompat,
                                 bounds: WindowInsetsAnimationCompat.BoundsCompat): WindowInsetsAnimationCompat.BoundsCompat {
                page.post { end = bottom() }
                page.doOnPreDraw {
                    end = bottom()
                    message.translationY = (start - end).toFloat()
                }
                return bounds
            }

            override fun onProgress(insets: WindowInsetsCompat,
                                    running: MutableList<WindowInsetsAnimationCompat>): WindowInsetsCompat {
                val keyboard = running.firstOrNull { it.typeMask and WindowInsetsCompat.Type.ime() != 0 }
                if (keyboard != null) message.translationY = (start - end) * (1f - keyboard.interpolatedFraction)
                return insets
            }
        })
        content.addView(page)
        overlay = page
        slide = SpringAnimation(sheet, DynamicAnimation.TRANSLATION_Y).setSpring(BoardMotion.PAGE.force())
        slide.addEndListener { _, cancelled, _, _ ->
            if (cancelled) return@addEndListener
            if (closing) finishClose() else {
                round(0f)
                if (waitingData) sheet.setData(data())
                waitingData = false
            }
        }
    }

    private fun round(radius: Float) {
        corner = radius
        sheet.clipToOutline = radius > 0f
        sheet.invalidateOutline()
    }

    private fun finishClose() {
        val done = request ?: return
        request = null
        closing = false
        overlay?.visibility = View.INVISIBLE
        backCallback.isEnabled = false
        backCallback.remove()
        if (activity.window.attributes.softInputMode != softInput) activity.window.setSoftInputMode(softInput)
        hidden.forEach { (view, was) -> view.importantForAccessibility = was }
        hidden.clear()
        done.onClosed()
    }

    // A screen reader must not wander into the remote under the page
    private fun hideBehind(page: View) {
        hidden.clear()
        for (i in 0 until content.childCount) {
            val view = content.getChildAt(i)
            if (view === page) continue
            hidden += view to view.importantForAccessibility
            view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
    }

    private val backCallback = object : OnBackPressedCallback(false) {
        private val curve = PathInterpolator(0f, 0f, 0f, 1f)
        private var previewing = false

        override fun handleOnBackStarted(backEvent: BackEventCompat) {
            previewing = sheet.query.isEmpty() && BoardMotion.moves() && !closing
        }

        override fun handleOnBackProgressed(backEvent: BackEventCompat) {
            if (!previewing) return
            val p = curve.getInterpolation(backEvent.progress)
            slide.cancel()
            sheet.scaleX = 1f - 0.1f * p
            sheet.scaleY = sheet.scaleX
            sheet.translationY = activity.dpF(24f) * p
            round(activity.dpF(28f) * p)
        }

        override fun handleOnBackCancelled() {
            if (!previewing) return
            previewing = false
            for (property in arrayOf(DynamicAnimation.SCALE_X, DynamicAnimation.SCALE_Y))
                SpringAnimation(sheet, property, 1f).apply {
                    spring.stiffness = BoardMotion.SETTLE.stiffness
                    spring.dampingRatio = BoardMotion.SETTLE.damping
                    minimumVisibleChange = BoardMotion.SCALE_STEP
                }.start()
            slide.animateToFinalPosition(0f)
        }

        override fun handleOnBackPressed() {
            previewing = false
            if (sheet.query.isNotEmpty()) sheet.clearSearch() else close()
        }
    }

    // ── Picking ────────────────────────────────────────────────────────────────

    private fun pick(entry: PickerEntry) {
        val current = request ?: return
        if (closing || swapping) return
        val result = current.onPick(entry.id)
        if (result == PickResult.RowFull) {
            sheet.performHapticFeedback(if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.REJECT
                else HapticFeedbackConstants.LONG_PRESS)
            message.show(null, "This row is full. Six is the most.", null)
            return
        }
        sheet.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        sheet.setOnRemote(onRemote(current), animate = true, tapped = entry.id)
        if (current.mode is PickMode.Swap) {
            swapping = true
            sheet.postDelayed({ close() }, BoardMotion.SEEN_MS)
            return
        }
        val undo = current.onUndo?.let { takeBack ->
            {
                takeBack()
                sheet.setOnRemote(onRemote(current), animate = true)
                message.show(null, "Removed", null)
            }
        }
        message.show(disc(entry), "${entry.name} is on your remote", undo)
    }

    /** The button that landed, small. */
    private fun disc(entry: PickerEntry): View {
        val colors = PickerColors(ThemeManager.getActiveTheme(activity))
        val disc = PickKey(activity, colors).apply {
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            minHeightDp = 28
            startDp = 0
            endDp = 0
            iconDp = 16
            glyphSp = 12f
            glyphColor = colors.text
        }
        var fill: Int? = colors.tile
        val app = entry.id.removePrefix(ButtonActions.APP_PREFIX)
        if (app != entry.id) {
            fill = appColor(app) ?: colors.tile
            disc.glyph = entry.name.take(1).uppercase()
            if (appColor(app) != null) disc.glyphColor = -1
        } else {
            val action = ButtonActions.find(entry.id)
            val res = when {
                entry.id.startsWith(ButtonActions.INPUT_PREFIX) -> R.drawable.ic_input
                entry.id.startsWith(ButtonActions.SOUND_PREFIX) -> R.drawable.ic_sound
                entry.id.startsWith(ButtonActions.PICTURE_PREFIX) -> R.drawable.ic_picture
                else -> (action?.icon as? ActionIcon.Image)?.res
            }
            val color = when (action?.fill) {
                R.drawable.bg_circle_red -> 0xFFE53935.toInt()
                R.drawable.bg_circle_green -> 0xFF2E7D32.toInt()
                R.drawable.bg_circle_yellow -> 0xFFF9A825.toInt()
                R.drawable.bg_circle_blue -> 0xFF1565C0.toInt()
                else -> null
            }
            if (color != null) fill = color
            if (res != null) disc.icon = tintedIcon(activity, res,
                if (res == R.drawable.ic_colors) null else if (color != null) -1 else colors.text)
            else (action?.icon as? ActionIcon.Word)?.let { disc.glyph = it.text }
        }
        disc.background = oval(fill!!)
        return disc
    }

    // ── What the TV has ────────────────────────────────────────────────────────

    private fun appColor(id: String): Int? = client.loadCachedColor(id)?.let(::readableUnderWhite)

    private fun cacheKey() = "${APPS_KEY}_${tv ?: ""}"

    /** The TV's apps as it last listed them, so the page is complete before it answers. */
    private fun lastList(): List<WebOsClient.TvApp>? = prefs.getString(cacheKey(), null)?.let { json ->
        runCatching {
            val all = JSONArray(json)
            (0 until all.length()).map { all.getJSONObject(it) }
                .map { WebOsClient.TvApp(it.getString("id"), it.getString("title")) }
        }.getOrNull()
    }

    private fun knownTitles(): Map<String, String> {
        val titles = LinkedHashMap<String, String>()
        ButtonStore.load(prefs, tv).names.forEach { (id, name) ->
            if (id.startsWith(ButtonActions.APP_PREFIX)) titles[id.removePrefix(ButtonActions.APP_PREFIX)] = name
        }
        lastList()?.forEach { titles[it.id] = it.title }
        client.loadShortcuts(tv).forEach { titles.getOrPut(it.id) { it.title } }
        return titles
    }

    private fun data(): PickerData {
        val id = tv
        val shortcuts = client.loadShortcuts(id)
        val listed = lastList().takeUnless { offline }
        val apps = if (listed != null) {
            // The person's own shortcuts first, then the rest by name as the TV list comes
            val here = listed.associateBy { it.id }
            val first = shortcuts.mapNotNull { here[it.id] }
            (first + (listed - first.toSet())).map { it.id to it.title }
        } else {
            val titles = knownTitles()
            val onRemote = request?.onRemote?.invoke().orEmpty()
                .filter { it.startsWith(ButtonActions.APP_PREFIX) }.map { it.removePrefix(ButtonActions.APP_PREFIX) }
            (shortcuts.map { it.id } + onRemote).distinct().mapNotNull { app -> titles[app]?.let { app to it } }
        }
        val ir = activity.getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager
        return PickerData(TvStore.activeName(prefs), apps, offline,
            client.cachedInputs().map { it.id to it.label },
            PictureModes.forSavedTv(prefs, id, current = null), ir?.hasIrEmitter() == true)
    }

    private fun refresh() {
        if (fetching) return
        val asked = tv
        val key = cacheKey()
        fetching = true
        Thread {
            val (apps, error) = client.listApps()
            val failed = error != null || apps.isEmpty()
            if (!failed) {
                client.getExternalInputList()
                prefs.edit().putString(key, JSONArray().also { all ->
                    apps.forEach { all.put(JSONObject().put("id", it.id).put("title", it.title)) }
                }.toString()).apply()
            }
            activity.runOnUiThread {
                fetching = false
                if (activity.isDestroyed || overlay == null) return@runOnUiThread
                if (tv != asked) return@runOnUiThread refresh()
                silentTv = if (failed) asked else null
                // Never rebuild under a moving page
                if (slide.isRunning) waitingData = true else {
                    sheet.setData(data())
                    drawUnseen()
                }
            }
            if (!failed) fetchIcons(apps)
        }.start()
    }

    // Icons give the unbranded apps their colour, and the remote its picture of a picked app. A TV
    // full of apps takes a while one at a time, so a few are fetched at once
    private fun fetchIcons(apps: List<WebOsClient.TvApp>) {
        val pool = Executors.newFixedThreadPool(ICON_THREADS)
        apps.forEach { app ->
            val url = app.iconUrl ?: return@forEach
            pool.execute {
                if (client.loadCachedColor(app.id) != null && client.loadCachedIcon(app.id) != null) return@execute
                if (client.cacheIcon(app.id, url) != null) activity.runOnUiThread { sheet.repaintApp(app.id) }
            }
        }
        pool.shutdown()
    }

    companion object {
        /** Saved as `<key>_<tv id>`; [TvStore.remove] drops it with the TV. */
        const val APPS_KEY = "picker_apps"
        private const val VEIL = 0.75f
        private const val ICON_THREADS = 4
    }
}

/** The line at the bottom that says what landed, with Undo. */
class PickerMessage(context: Context, private val colors: PickerColors) : LinearLayout(context) {

    private val line = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        clipChildren = false
    }
    private val words = TextView(context).apply {
        setTextColor(colors.onMessage)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setPadding(0, context.dp(8), 0, context.dp(8))
    }
    private val undo = TextView(context).apply {
        text = "Undo"
        setTextColor(colors.onMessage)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        minHeight = context.dp(48)
        setPadding(context.dp(14), 0, context.dp(14), 0)
        isClickable = true
        isFocusable = true
    }
    private var disc: View? = null
    private var downY = 0f
    private val rise = SpringAnimation(this, DynamicAnimation.TRANSLATION_Y).setSpring(BoardMotion.SETTLE.force())
    private val expire = Runnable { dismiss() }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(52)
        background = rounded(context, colors.message, 16f)
        elevation = context.dpF(16f)
        setPadding(context.dp(12), 0, context.dp(6), 0)
        clipChildren = false
        visibility = INVISIBLE
        undo.setForegroundRipple(ColorUtil.withAlpha(colors.onMessage, 0x33), 12f)
        line.accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        addView(line, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(undo, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    fun lift(bottom: Int) {
        val params = layoutParams as FrameLayout.LayoutParams
        if (params.bottomMargin == bottom) return
        params.bottomMargin = bottom
        layoutParams = params
    }

    private fun put(picture: View?, text: String, onUndo: (() -> Unit)?) {
        line.removeAllViews()
        disc = picture
        if (picture != null) line.addView(picture, LayoutParams(context.dp(28), context.dp(28)).apply {
            marginEnd = context.dp(12)
        }) else words.setPadding(context.dp(4), words.paddingTop, 0, words.paddingBottom)
        if (picture != null) words.setPadding(0, words.paddingTop, 0, words.paddingBottom)
        words.text = text
        line.addView(words, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        undo.visibility = if (onUndo == null) GONE else VISIBLE
        undo.setOnClickListener { onUndo?.invoke() }
    }

    /** A message already showing keeps its box; only what is in it changes over. */
    fun show(picture: View?, text: String, onUndo: (() -> Unit)?) {
        removeCallbacks(expire)
        animate().cancel()
        line.animate().cancel()
        if (visibility != VISIBLE || alpha < 0.5f) {
            put(picture, text, onUndo)
            visibility = VISIBLE
            alpha = 0f
            line.alpha = 1f
            translationY = if (BoardMotion.moves()) context.dpF(24f) else 0f
            animate().alpha(1f).setDuration(BoardMotion.FADE_MS).start()
            rise.animateToFinalPosition(0f)
            popDisc()
        } else {
            alpha = 1f
            line.animate().alpha(0f).setDuration(BoardMotion.FADE_MS / 2).withEndAction {
                put(picture, text, onUndo)
                popDisc()
                line.animate().alpha(1f).setDuration(BoardMotion.FADE_MS / 2).start()
            }.start()
        }
        postDelayed(expire, BoardMotion.MESSAGE_MS)
    }

    private fun popDisc() {
        val view = disc ?: return
        if (!BoardMotion.moves()) return
        view.scaleX = 0f
        view.scaleY = 0f
        view.postDelayed({
            for (property in arrayOf(DynamicAnimation.SCALE_X, DynamicAnimation.SCALE_Y))
                SpringAnimation(view, property).apply {
                    spring = BoardMotion.POP.force()
                    minimumVisibleChange = BoardMotion.SCALE_STEP
                }.animateToFinalPosition(1f)
        }, BoardMotion.AFTER_MS)
    }

    fun dismiss() {
        removeCallbacks(expire)
        if (visibility != VISIBLE) return
        animate().alpha(0f).setDuration(BoardMotion.FADE_MS).withEndAction { visibility = INVISIBLE }.start()
    }

    /** Gone at once, for a page that opens afresh. */
    fun clear() {
        removeCallbacks(expire)
        animate().cancel()
        rise.cancel()
        visibility = INVISIBLE
    }

    // Swiped down, it goes
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) downY = event.rawY
        if (event.actionMasked == MotionEvent.ACTION_MOVE && event.rawY - downY > context.dpF(20f)) dismiss()
        return true
    }

}
