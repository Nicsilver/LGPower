package com.nic.lgpower

import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import kotlin.math.max

private val DIAL_PLACES = intArrayOf(R.id.place_0, R.id.place_1, R.id.place_2, R.id.place_3, R.id.place_4, R.id.place_5)

private val VIEW_IDS = mapOf(
    "power" to R.id.btn_power, "touchpad" to R.id.btn_touchpad, "keyboard" to R.id.btn_keyboard,
    "play_pause" to R.id.btn_play_pause, "home" to R.id.btn_home, "mute" to R.id.btn_mute, "input" to R.id.btn_input,
    "back" to R.id.btn_back, "media" to R.id.btn_media, "menu" to R.id.btn_settings,
    "screen_off" to R.id.btn_screen_off, "picture" to R.id.btn_picture, "numpad" to R.id.btn_numpad,
    "colors" to R.id.btn_colors, "sound" to R.id.btn_sound
)

/**
 * Finds the action behind a stored id without asking the TV. Every id gets one: an app or input
 * that the TV's last list no longer has is marked unavailable, and so is an id nothing here knows.
 */
fun actionFinder(prefs: SharedPreferences, client: WebOsClient, tvId: String?, layout: ButtonLayout): (String) -> RemoteAction {
    val installed by lazy { client.cachedApps(tvId) }
    val shortcuts by lazy { client.loadShortcuts(tvId).associate { it.id to it.title } }
    val inputs by lazy { client.cachedInputs(tvId).associate { it.id to it.label } }
    val pictures by lazy { PictureModes.forSavedTv(prefs, tvId, current = null).toMap() }
    return { id ->
        ButtonActions.resolve(id, layout.names[id],
            installed = { installed }, shortcut = { shortcuts[it] }, inputs = { inputs }, picture = { pictures[it] })
    }
}

/**
 * The full remote's buttons, built into activity_main's containers from a [ButtonLayout]. The
 * default layout comes out as the XML once had it; only fuller rows are sized differently.
 */
class RemoteButtons(
    private val root: View,
    val layout: ButtonLayout,
    private var find: (String) -> RemoteAction?,
    private val appIcon: (String) -> Bitmap?,
    private val appColor: (String) -> Int?,
    private val screenDp: Float = root.resources.configuration.screenWidthDp.toFloat(),
    private val screenPx: Int = root.resources.displayMetrics.widthPixels
) {
    /**
     * One place on the remote and the cell that fills it; an empty dial place has no [action].
     * [key] is the button's in [ButtonLayout.keys]. [icon] is set where the button is not an
     * ImageButton itself.
     */
    class Slot(val pos: ButtonPos, val key: Int, val cell: LinearLayout) {
        var action: RemoteAction? = null
        var button: View? = null
        var icon: ImageView? = null
        internal var look: Look? = null
    }

    /** What a button shows that can change while it is on screen. */
    internal data class Look(val label: String, val available: Boolean, val hasIcon: Boolean)

    val slots = ArrayList<Slot>()

    /** The D-pad buttons, which take the Touchpad buttons' places while the pad replaces the arrows. */
    val dpads = ArrayList<Slot>()

    private val context = root.context
    private val inflater = LayoutInflater.from(context)
    private val density = context.resources.displayMetrics.density
    private val margin = context.resources.getDimension(R.dimen.main_pad_h) / density
    private val claimed = HashSet<Int>()
    private val gapDp = context.resources.getDimension(R.dimen.power_row_gap) / density
    private val measure = TextNameMeasure(context)

    private class Size(val button: Float, val labelGap: Float, val oneLine: Boolean = false)

    init {
        fillTop()
        fillDial()
        fillBottom()
        name()
        (root.findViewById<View>(R.id.main_scroll) as? RemoteScroll)?.beforeMeasure = ::fitHeight
    }

    /**
     * Second rows can be more than the screen holds, and then their areas lose the names. The same
     * rule is in [slots].
     */
    private fun fitHeight(width: Int, height: Int) {
        val tall = Zone.values().filter { it != Zone.DIAL && layout.rows(it).size > 1 }
        if (tall.isEmpty()) return
        val labels = (slots + dpads).filter { it.pos.zone in tall }.map { it.cell.findViewById<TextView>(R.id.remote_label) }
        fun show(named: Boolean) = labels.forEach {
            val visibility = when {
                !named -> View.GONE
                it.text.isBlank() -> View.INVISIBLE
                else -> View.VISIBLE
            }
            if (it.visibility != visibility) it.visibility = visibility
        }
        show(true)
        val content = (root.findViewById<ViewGroup>(R.id.main_scroll)).getChildAt(0)
        content.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        if (content.measuredHeight > height) show(false)
    }

    /**
     * What is written under each button. The usual rows keep their words as they are; any other row
     * fits them into its cells, see [fitNames].
     */
    private fun name() {
        (slots + dpads).filter { it.action != null }.groupBy { Triple(it.pos.zone, it.pos.row, it in dpads) }
            .forEach { (place, row) ->
                val (zone, index) = place
                val dialDefault = { slot: Slot -> slot.action!!.id == ButtonLayout.DEFAULT.dial[slot.pos.index] }
                val names = row.map { slot -> if (slot in dpads) ButtonName("D-pad") else slot.action!!.underName() }
                val inner = screenPx - 2 * px(margin)
                val fitted = when (zone) {
                    Zone.DIAL -> row.mapIndexed { i, slot ->
                        if (dialDefault(slot)) null else fitNames(listOf(names[i]), px(DIAL_BUTTON), measure)[0]
                    }
                    Zone.TOP -> topPlan(layout.top[index], screenDp, margin, gapDp).fit
                        ?.let { fitNames(rowNames(zone, index, names, row), px(it.button + it.gap), measure) }
                    Zone.BOTTOM -> bottomPlan(layout.bottom[index], screenDp, margin).takeIf { !it.asAlways }?.let { plan ->
                        val over = plan.fit?.let { px(max(0f, margin - it.side)) } ?: 0
                        val cells = max(layout.bottom[index].size, ButtonLayout.DEFAULT.bottom[0].size)
                        fitNames(rowNames(zone, index, names, row), (inner + 2 * over) / cells, measure)
                    }
                }
                row.forEachIndexed { i, slot ->
                    val label = slot.cell.findViewById<TextView>(R.id.remote_label)
                    val fit = fitted?.getOrNull(i)
                    val text = fit?.text ?: names[i]?.text ?: ""
                    if (fit != null && fit.sp != NAME_SP) label.setNameSize(fit.sp)
                    label.text = text.ifEmpty { " " }
                    label.visibility = if (text.isEmpty()) View.INVISIBLE else View.VISIBLE
                }
            }
    }

    // The row's names in the order of the layout, which is what decides the size they all get
    private fun rowNames(zone: Zone, index: Int, names: List<ButtonName?>, row: List<Slot>): List<ButtonName?> {
        val byPlace = row.indices.associate { row[it].pos.index to names[it] }
        return layout.rows(zone)[index].indices.map { byPlace[it] }
    }

    fun views(actionId: String): List<View> = slots.filter { it.action?.id == actionId }.mapNotNull { it.button }

    fun tint(theme: ThemeConfig, only: List<Slot> = slots + dpads) {
        val tint = ColorStateList.valueOf(theme.circleBtnIconTint)
        only.forEach { slot ->
            slot.icon?.imageTintList = tint
            val icon = slot.action?.icon
            val button = slot.button
            if (button is ImageButton && icon is ActionIcon.Image && icon.tinted && slot.action?.fill == null)
                button.imageTintList = tint
            if (button is Button && icon is ActionIcon.Word) button.setTextColor(theme.primaryText)
        }
    }

    // The Touchpad button answers to the finger moving off it, so a ripple would be left behind
    fun ripple(color: Int, only: List<Slot> = slots + dpads) =
        only.filter { it.action?.hold !== ActionHold.Touchpad || it in dpads }
            .forEach { it.button?.setForegroundRipple(color) }

    fun showPadMode(pad: Boolean) {
        slots.filter { it.action?.hold === ActionHold.Touchpad }.forEach { it.cell.visibility = if (pad) View.GONE else View.VISIBLE }
        dpads.forEach { it.cell.visibility = if (pad) View.VISIBLE else View.GONE }
    }

    /**
     * Redraws the buttons that now look different, say an app whose title arrived or which has
     * gone, and leaves every other view alone. The caller themes and wires the ones returned.
     */
    fun refresh(find: (String) -> RemoteAction?): List<Slot> {
        this.find = find
        val changed = slots.filter { slot ->
            val old = slot.action ?: return@filter false
            val action = find(old.id) ?: return@filter false
            slot.action = action
            if (old.hold === ActionHold.Touchpad || look(action) == slot.look) return@filter false
            val params = slot.button!!.layoutParams
            slot.cell.removeViewAt(0)
            val button = button(slot.cell, action)
            slot.cell.addView(button, 0, params)
            slot.button = button
            show(slot, action)
            true
        }
        if (changed.isNotEmpty()) name()
        return changed
    }

    /**
     * The disc and the picture of [action] apart from each other, as the editor moves and sizes
     * them. A button already on the remote is copied, with whatever is lit on it.
     */
    fun face(action: RemoteAction, theme: ThemeConfig, padMode: Boolean, parent: ViewGroup, key: Int): Face {
        val real = (if (padMode && action.hold === ActionHold.Touchpad) dpads else slots)
            .firstOrNull { it.key == key && it.action?.id == action.id }
        val view = if (action.hold === ActionHold.Touchpad) {
            surface(parent, if (padMode) R.drawable.ic_dpad else R.drawable.ic_touchpad, action.description).first
        } else button(parent, action)
        ThemeManager.applyToRoot(view, theme)
        val made = Slot(ButtonPos(Zone.TOP, 0, 0), 0, LinearLayout(context))
        made.action = action
        made.button = view
        made.icon = (view as? ViewGroup)?.getChildAt(1) as? ImageView
        tint(theme, listOf(made))
        fun copy(of: View?) = of?.background?.constantState?.newDrawable()?.mutate()
        val disc: View
        val icon: View
        if (view is ViewGroup) {
            val surface = view.getChildAt(0)
            val picture = view.getChildAt(1) as ImageView
            disc = surface
            view.removeAllViews()
            icon = picture
            real?.icon?.imageTintList?.let { picture.imageTintList = it }
        } else {
            disc = view
            icon = view
            if (view is ImageButton) (real?.button as? ImageButton)?.imageTintList?.let { view.imageTintList = it }
        }
        val background = copy((real?.button as? ViewGroup)?.getChildAt(0) ?: real?.button) ?: disc.background
        icon.background = null
        icon.foreground = null
        icon.stateListAnimator = null
        icon.isClickable = false
        icon.isFocusable = false
        icon.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        val picture = action.icon is ActionIcon.App && (view as? ImageButton)?.drawable is android.graphics.drawable.BitmapDrawable
        return Face(background, icon, picture, if (action.available) 1f else 0.4f)
    }

    /** The colours that tell whether a button is lit: those of its disc and of its icon. */
    fun paint(key: Int): Pair<Int?, Int?> {
        val button = slots.firstOrNull { it.key == key }?.button
        return (button?.background as? GradientDrawable)?.color?.defaultColor to (button as? ImageButton)?.imageTintList?.defaultColor
    }

    /** [picture] is an app's own icon, which grows and shrinks with its disc; other icons keep their size. */
    class Face(val disc: android.graphics.drawable.Drawable?, val icon: View, val picture: Boolean, val alpha: Float)

    private fun look(action: RemoteAction) = Look(action.label, action.available,
        (action.icon as? ActionIcon.App)?.let { appIcon(it.appId) != null } ?: false)

    // On the button and its name, not on the cell: a group that is see-through costs a layer
    private fun show(slot: Slot, action: RemoteAction) {
        slot.look = look(action)
        val alpha = if (action.available) 1f else 0.4f
        slot.button?.alpha = alpha
        slot.cell.findViewById<TextView>(R.id.remote_label).alpha = alpha
    }

    private fun px(dp: Float) = (dp * density + 0.5f).toInt()

    private fun fillTop() {
        val rows = root.findViewById<LinearLayout>(R.id.top_rows)
        rows.removeAllViews()
        val gap = context.resources.getDimensionPixelSize(R.dimen.power_row_gap)
        layout.top.forEachIndexed { index, ids ->
            val fit = topPlan(ids, screenDp, margin, gapDp).fit
            // Top aligned: a label that wraps at a large font size must not lift its button
            val row = row().apply { isBaselineAligned = false; gravity = Gravity.TOP }
            ids.forEachIndexed { i, id ->
                val pos = ButtonPos(Zone.TOP, index, i)
                if (fit == null) {
                    if (i > 0) row.addView(Space(context), LinearLayout.LayoutParams(gap, px(1f)))
                    add(row, pos, id, Size(68f, 5f)) { wrapped() }
                } else {
                    // The gap is part of the cell, which gives the name under the button that much more room
                    add(row, pos, id, Size(fit.button, 5f, oneLine = true)) {
                        LinearLayout.LayoutParams(px(fit.button + fit.gap), ViewGroup.LayoutParams.WRAP_CONTENT)
                    }
                }
            }
            rows.addView(row, rowParams(ViewGroup.LayoutParams.WRAP_CONTENT, index, fit?.let { margin - it.side + it.gap / 2 }))
        }
    }

    private fun fillDial() {
        DIAL_PLACES.forEachIndexed { i, id ->
            val place = root.findViewById<FrameLayout>(id)
            place.removeAllViews()
            val width = if (place.layoutParams.width == ViewGroup.LayoutParams.WRAP_CONTENT)
                ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT
            add(place, ButtonPos(Zone.DIAL, 0, i), layout.dial[i], Size(52f, 4f)) {
                FrameLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
    }

    private fun fillBottom() {
        val rows = root.findViewById<LinearLayout>(R.id.normal_bottom_row)
        rows.removeAllViews()
        val usual = ButtonLayout.DEFAULT.bottom[0].size
        layout.bottom.forEachIndexed { index, ids ->
            val fit = bottomPlan(ids, screenDp, margin).fit
            // A row with fewer keeps the usual spacing and stays together in the middle
            val row = row().apply { weightSum = max(ids.size, usual).toFloat(); gravity = Gravity.CENTER_HORIZONTAL }
            ids.forEachIndexed { i, id ->
                add(row, ButtonPos(Zone.BOTTOM, index, i), id, Size(fit?.button ?: 56f, 5f)) {
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
            }
            rows.addView(row, rowParams(ViewGroup.LayoutParams.MATCH_PARENT, index, fit?.let { margin - it.side }))
        }
    }

    private fun row() = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }

    private fun wrapped() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    /** [overhang] is how far into the side margins a crowded row reaches. */
    private fun rowParams(width: Int, index: Int, overhang: Float?) =
        LinearLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            if (index > 0) topMargin = px(10f)
            if (overhang != null && overhang > 0f) {
                marginStart = -px(overhang)
                marginEnd = -px(overhang)
                unclip()
            }
        }

    private fun unclip() {
        for (id in intArrayOf(R.id.top_rows, R.id.normal_bottom_row)) {
            var group = root.findViewById<ViewGroup>(id)
            while (group !== root) {
                group.clipChildren = false
                group.clipToPadding = false
                if (group.parent is android.widget.ScrollView) break
                group = group.parent as ViewGroup
            }
        }
    }

    private fun add(parent: ViewGroup, pos: ButtonPos, id: String, size: Size, params: () -> ViewGroup.LayoutParams) {
        val key = layout.keyAt(pos) ?: 0
        val action = if (id.isEmpty()) null else find(id)
        if (action == null) {
            // An empty slot holds its place
            val cell = cell(parent, Space(context), " ", size, params)
            cell.visibility = View.INVISIBLE
            slots += Slot(pos, key, cell)
            return
        }
        if (action.hold === ActionHold.Touchpad) {
            val (pad, padIcon) = surface(parent, R.drawable.ic_touchpad, action.description)
            claim(pad, VIEW_IDS.getValue(action.id))
            claim(padIcon, R.id.iv_touchpad_icon)
            val cell = cell(parent, pad, action.label, size, params).also { claim(it, R.id.touchpad_col) }
            slots += filled(Slot(pos, key, cell), action, pad, padIcon)
            val (dpad, dpadIcon) = surface(parent, R.drawable.ic_dpad, "D-pad")
            claim(dpad, R.id.btn_dpad)
            claim(dpadIcon, R.id.iv_dpad_icon)
            val dpadCell = cell(parent, dpad, "D-pad", size, params).also {
                claim(it, R.id.dpad_btn_col)
                it.visibility = View.GONE
            }
            dpads += filled(Slot(pos, key, dpadCell), action, dpad, dpadIcon)
            return
        }
        val button = button(parent, action)
        VIEW_IDS[action.id]?.let { claim(button, it) }
        val cell = cell(parent, button, action.label, size, params)
        // The button says the number already
        if (action.group == ActionGroup.NUMBERS)
            cell.findViewById<View>(R.id.remote_label).importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        val slot = filled(Slot(pos, key, cell), action, button, null)
        show(slot, action)
        slots += slot
    }

    private fun filled(slot: Slot, action: RemoteAction, button: View, icon: ImageView?) = slot.also {
        it.action = action
        it.button = button
        it.icon = icon
    }

    private fun claim(view: View, id: Int) {
        if (claimed.add(id)) view.id = id
    }

    private fun cell(parent: ViewGroup, button: View, label: String, size: Size, params: () -> ViewGroup.LayoutParams): LinearLayout {
        val cell = inflater.inflate(R.layout.remote_cell, parent, false) as LinearLayout
        val side = px(size.button)
        cell.addView(button, 0, LinearLayout.LayoutParams(side, side))
        cell.findViewById<TextView>(R.id.remote_label).apply {
            text = label
            (layoutParams as LinearLayout.LayoutParams).topMargin = px(size.labelGap)
            if (size.oneLine) {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
        }
        parent.addView(cell, params())
        return cell
    }

    private fun surface(parent: ViewGroup, res: Int, description: String): Pair<View, ImageView> {
        val surface = inflater.inflate(R.layout.remote_btn_surface, parent, false)
        val icon = surface.findViewById<ImageView>(R.id.remote_icon)
        icon.id = View.NO_ID
        icon.setImageResource(res)
        icon.contentDescription = description
        return surface to icon
    }

    private fun button(parent: ViewGroup, action: RemoteAction): View {
        fun image() = inflater.inflate(R.layout.remote_btn_icon, parent, false) as ImageButton
        fun word(text: String) = (inflater.inflate(R.layout.remote_btn_word, parent, false) as Button).also {
            it.text = text
            // Longer words would not fit inside the circle at the size "123" has
            if (text.length > 3) it.textSize = 11f
            if (action.group == ActionGroup.NUMBERS) it.textSize = 22f
        }
        val button: View = when (val icon = action.icon) {
            is ActionIcon.Image -> image().apply { setImageResource(icon.res) }
            ActionIcon.Blank -> image()
            is ActionIcon.Word -> word(icon.text)
            is ActionIcon.App -> appIcon(icon.appId)?.let { bitmap ->
                image().apply {
                    setImageBitmap(bitmap)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    val inset = px(12f)
                    setPadding(inset, inset, inset, inset)
                }
            } ?: word(action.name.take(1))
        }
        button.contentDescription = action.description
        // A fill of its own has no theme tag, which would paint the theme's colour over it
        val color = (action.icon as? ActionIcon.App)?.let { appColor(it.appId) }
        if (action.fill != null) {
            button.setBackgroundResource(action.fill)
            button.tag = null
        } else if (color != null) {
            button.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
            button.tag = null
        }
        return button
    }
}
