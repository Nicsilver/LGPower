package com.nic.lgpower

import android.animation.Animator
import android.annotation.SuppressLint
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.RippleDrawable
import android.text.Editable
import android.text.InputType
import android.text.Spannable
import android.text.SpannableString
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** What the page shows that depends on the TV. */
data class PickerData(
    val tvName: String,
    /** Id and title, in the order the tiles are shown. */
    val apps: List<Pair<String, String>>,
    /** The TV did not answer, so [apps] is only what was known already. */
    val offline: Boolean,
    val inputs: List<Pair<String, String>>,
    val pictureModes: List<Pair<String, String>>,
    val hasIr: Boolean
)

/** The page itself: header, search, tabs and the sections, with no knowledge of what a tap does. */
class PickerPage(
    context: Context,
    val colors: PickerColors,
    private val appColor: (String) -> Int?,
    private val onPick: (PickerEntry) -> Unit,
    private val onClose: () -> Unit,
    private val onRetry: () -> Unit,
    /** The keyboard is about to come up. */
    private val onSearch: () -> Unit
) : LinearLayout(context) {

    private val title = text(22f, colors.text, Typeface.DEFAULT_BOLD)
    private val search = EditText(context)
    private val clear: ImageView
    private val tabs = TabStrip(context, colors, PickerGroup.entries.map { it.title }) { jumpTo(it) }
    private val sections = column()
    private val scroller = SectionScroller(context)
    private val hits = ResultList()
    // Only the rows in view are made: one letter can match every app on the TV
    private val resultScroller = RecyclerView(context)
    private val nothing = column()
    private val nothingTitle = text(20f, colors.text, Typeface.DEFAULT_BOLD)
    // Clipping, unlike the columns inside it: the scrolled sections must not show through the tabs
    private val browse = LinearLayout(context).apply { orientation = VERTICAL }

    private var data: PickerData? = null
    private var entries = listOf<PickerEntry>()
    private var byId = mapOf<String, PickerEntry>()
    private val keys = HashMap<String, MutableList<PickKey>>()
    private val appKeys = HashMap<String, PickKey>()
    private val sectionViews = LinkedHashMap<PickerGroup, LinearLayout>()
    private var onRemote = setOf<String>()

    private var scrollRun: ValueAnimator? = null
    private var searching = false
    private val showNothing = Runnable { nothing.visibility = VISIBLE; fade(nothing, true) }

    val query: String get() = search.text.toString()

    init {
        orientation = VERTICAL
        clipChildren = false
        setBackgroundColor(colors.page)
        isClickable = true
        // It takes focus to keep the keyboard down, not to be lit up as the focused thing
        defaultFocusHighlightEnabled = false

        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.dp(56)
            setPadding(context.dp(16), 0, context.dp(6), 0)
        }
        title.letterSpacing = -0.01f
        ViewCompat.setAccessibilityHeading(title, true)
        header.addView(title, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        header.addView(iconButton(R.drawable.ic_close, 24, "Close") { onClose() },
            LayoutParams(context.dp(44), context.dp(44)))
        addView(header)

        val pill = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.dp(50)
            background = rounded(context, colors.tile, 25f)
            setPadding(context.dp(16), 0, context.dp(4), 0)
            setOnClickListener { focusSearch() }
        }
        pill.addView(ImageView(context).apply {
            setImageDrawable(tintedIcon(context, R.drawable.ic_search, colors.muted))
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LayoutParams(context.dp(20), context.dp(20)).apply { marginEnd = context.dp(10) })
        search.apply {
            background = null
            setPadding(0, context.dp(8), 0, context.dp(8))
            setTextColor(colors.text)
            setHintTextColor(colors.muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            hint = HINT
            // A large font or a narrow phone has no room for all of it, and a hint cut mid-word reads as broken
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                val fits = if (paint.measureText(HINT) <= width - paddingLeft - paddingRight) HINT else "Search"
                if (hint != fits) post { hint = fits }
            }
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setOnFocusChangeListener { _, focused -> if (focused) onSearch() }
            setOnEditorActionListener { _, _, _ -> hideKeyboard(); true }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable) = onQuery(s.toString())
            })
        }
        // The page takes focus first, so that opening it never brings up the keyboard
        isFocusableInTouchMode = true
        pill.addView(search, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        clear = iconButton(R.drawable.ic_close, 18, "Clear search") { clearSearch() }
        clear.visibility = INVISIBLE
        pill.addView(clear, LayoutParams(context.dp(44), context.dp(44)))
        addView(pill, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            marginStart = context.dp(16)
            marginEnd = context.dp(16)
        })

        browse.addView(tabs, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(6)
        })
        sections.setPadding(context.dp(16), 0, context.dp(16), context.dp(36))
        scroller.apply {
            isVerticalScrollBarEnabled = false
            addView(sections)
            setOnScrollChangeListener { _, _, y, _, _ -> if (scrollRun == null) spy(y) }
            onTouched = { scrollRun?.cancel() }
        }
        browse.addView(scroller, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        resultScroller.apply {
            layoutManager = LinearLayoutManager(context)
            adapter = hits
            // Rows are replaced in place as the letters come
            itemAnimator = null
            clipToPadding = false
            setPadding(context.dp(16), context.dp(14), context.dp(16), context.dp(36))
            visibility = INVISIBLE
        }
        buildNothing()

        val body = FrameLayout(context)
        body.addView(browse)
        body.addView(resultScroller)
        body.addView(nothing)
        addView(body, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
    }

    // ── Content ────────────────────────────────────────────────────────────────

    fun setTitle(text: String) {
        title.text = text
    }

    /** Room for the system bars; with the keyboard up the page ends above it. */
    fun setInsets(left: Int, top: Int, right: Int, bar: Int, keyboard: Int) {
        setPadding(left, top, right, keyboard)
        val under = if (keyboard > 0) 0 else bar
        sections.setPadding(context.dp(16), 0, context.dp(16), context.dp(36) + under)
        resultScroller.setPadding(context.dp(16), context.dp(14), context.dp(16), context.dp(36) + under)
    }

    /** Builds the sections; nothing happens when [new] is what is already shown. */
    fun setData(new: PickerData) {
        if (data == new) return
        data = new
        entries = PickerCatalog.build(new.apps, new.inputs, new.pictureModes)
        byId = entries.associateBy { it.id }
        // A section above can grow or shrink, so the place is kept within the section being read
        val y = scroller.scrollY
        val reading = sectionViews.entries.lastOrNull { it.value.top <= y }
        val into = y - (reading?.value?.top ?: 0)
        keys.clear()
        appKeys.clear()
        sectionViews.clear()
        sections.removeAllViews()
        for (group in PickerGroup.entries) {
            val section = column()
            section.addView(heading(group, sectionViews.isEmpty()))
            fill(section, group, new)
            sectionViews[group] = section
            sections.addView(section)
        }
        refreshChecks(false)
        if (reading != null && y > 0) scroller.doOnPreDraw {
            scroller.scrollTo(0, sectionViews.getValue(reading.key).top + into)
        }
        if (searching) onQuery(query)
    }

    private fun heading(group: PickerGroup, first: Boolean) = text(17f, colors.text, Typeface.DEFAULT_BOLD).apply {
        text = group.title
        ViewCompat.setAccessibilityHeading(this, true)
        setPadding(0, context.dp(if (first) 16 else 24), 0, context.dp(12))
    }

    private fun fill(section: LinearLayout, group: PickerGroup, data: PickerData) {
        val gap = context.dp(8)
        fun entry(id: String) = byId.getValue(id)
        fun add(view: View, top: Int = 0) = section.addView(view,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(top) })
        fun rows(columns: IntArray, tiles: List<View>, bySize: Boolean = false, stretch: Boolean = false, space: Int = gap) =
            FitRows(context, columns, space, bySize, stretch).apply { tiles.forEach(::addView) }

        /** Keys in one block with hairlines between them: a rocker or the playback strip. */
        fun block(columns: IntArray, ids: List<String>, radius: Float, height: Int, spacing: Int) =
            rows(columns, ids.map { stacked(entry(it), height, spacing) }, stretch = true, space = max(1, context.dp(1))).apply {
                background = rounded(context, colors.page, radius)
                clipToOutline = true
            }

        fun rocker(ids: List<String>, side: FitRows): BesideRows {
            val width = (104 * context.resources.configuration.fontScale.coerceIn(1f, 1.35f)).roundToInt()
            return BesideRows(context, block(intArrayOf(1), ids, 26f, 52, 4), width, side, gap, stacks = false, stretch = true)
        }

        fun modes(caption: String, list: List<PickerEntry>) {
            if (list.isEmpty()) return
            add(text(14f, colors.muted).apply { text = caption; setPadding(0, context.dp(14), 0, context.dp(8)) })
            add(ChipFlow(context, gap).apply { list.forEach { addView(chip(it)) } })
        }

        fun modesOf(prefix: String) = entries.filter { it.id.startsWith(prefix) }

        when (group) {
            PickerGroup.NUMBERS -> add(rows(intArrayOf(3), PickerCatalog.NUMBER_PAD.map { numberKey(entry(it)) }))

            PickerGroup.APPS -> {
                if (data.offline) add(offlineCard(data.tvName))
                val apps = entries.filter { it.group == PickerGroup.APPS }
                if (apps.isNotEmpty())
                    add(rows(intArrayOf(3, 2, 1), apps.map(::appTile)), if (data.offline) 12 else 0)
                if (data.offline && apps.isNotEmpty() && apps.all { it.id in onRemote })
                    add(text(14f, colors.muted).apply { text = "These are on your remote already." }, 10)
                else if (!data.offline && apps.isEmpty())
                    add(text(14f, colors.muted).apply { text = "Looking for the apps on the TV…" })
            }

            PickerGroup.CHANNELS -> add(rocker(PickerCatalog.CHANNEL_ROCKER, rows(intArrayOf(2, 1),
                PickerCatalog.CHANNEL_SIDE.map { rowTile(entry(it), endPad = 8) }, bySize = true, stretch = true)))

            PickerGroup.PLAYBACK -> add(block(intArrayOf(5, 3, 2, 1), PickerCatalog.PLAYBACK_STRIP, 22f, 70, 5))

            PickerGroup.SOUND -> {
                add(rocker(PickerCatalog.VOLUME_ROCKER,
                    rows(intArrayOf(1), PickerCatalog.SOUND_SIDE.map { rowTile(entry(it), height = 56) })))
                modes("Switch straight to a sound mode", modesOf(ButtonActions.SOUND_PREFIX))
            }

            PickerGroup.PICTURE -> {
                add(rocker(PickerCatalog.BRIGHTNESS_ROCKER,
                    rows(intArrayOf(1), PickerCatalog.PICTURE_SIDE.map { rowTile(entry(it), height = 56) })))
                modes("Switch straight to a picture mode", modesOf(ButtonActions.PICTURE_PREFIX))
            }

            PickerGroup.INPUTS -> add(rows(intArrayOf(2, 1),
                entries.filter { it.group == PickerGroup.INPUTS }.map { rowTile(it) }))

            PickerGroup.COLORS -> add(rows(intArrayOf(4, 2, 1), PickerCatalog.COLOR_BARS.map { colorBar(entry(it)) }))

            PickerGroup.PANELS -> add(rows(intArrayOf(2, 1),
                PickerCatalog.PANELS.map { rowTile(entry(it), iconDp = 24) }))

            PickerGroup.TV -> {
                val dial = DialKeys(context, PickerCatalog.DIAL.map { dialKey(entry(it)) }, colors.tile)
                val side = rows(intArrayOf(2, 1), PickerCatalog.TV_SIDE.map { id ->
                    val choice = entry(id)
                    val note = if (id == "power_ir" && !data.hasIr) "No IR" else null
                    rowTile(if (note != null) choice.copy(sub = note) else choice, sp = 13f, startPad = 9, endPad = 4, gap = 6)
                        // Narrow tiles: the check sits on the corner, clear of the word
                        .apply { check = PickKey.Check.EDGE }
                }, bySize = true, stretch = true)
                add(BesideRows(context, dial, 148, side, gap, stacks = true, stretch = false))
            }
        }
    }

    // ── Tiles ──────────────────────────────────────────────────────────────────

    private fun key(entry: PickerEntry, register: Boolean = true) = PickKey(context, colors).apply {
        contentDescription = listOfNotNull(entry.name, entry.sub).joinToString(", ")
        setOnClickListener { onPick(entry) }
        if (register) keys.getOrPut(entry.id) { mutableListOf() }.add(this)
    }

    private class Picture(val icon: Int? = null, val glyph: String? = null, val badge: Int? = null, val tinted: Boolean = true)

    private fun pictureOf(entry: PickerEntry): Picture {
        val id = entry.id
        val action = when {
            id.startsWith(ButtonActions.APP_PREFIX) ->
                return Picture(glyph = entry.name.take(1).uppercase(),
                    badge = appColor(id.removePrefix(ButtonActions.APP_PREFIX)) ?: colors.message)
            id.startsWith(ButtonActions.INPUT_PREFIX) -> return Picture(R.drawable.ic_input)
            id.startsWith(ButtonActions.SOUND_PREFIX) -> return Picture(R.drawable.ic_sound)
            id.startsWith(ButtonActions.PICTURE_PREFIX) -> return Picture(R.drawable.ic_picture)
            else -> ButtonActions.find(id)!!
        }
        return when (val icon = action.icon) {
            // The colour dots keep their own colours; a white drawing with a red button behind it on
            // the remote takes the text colour here, or a light theme would lose it
            is ActionIcon.Image -> Picture(icon.res, tinted = icon.res != R.drawable.ic_colors)
            is ActionIcon.Word -> Picture(glyph = icon.text)
            ActionIcon.Blank -> Picture(badge = COLOR_KEYS[id])
            is ActionIcon.App -> Picture()
        }
    }

    /** Puts the entry's picture on [key], [size] dp high. */
    private fun show(key: PickKey, entry: PickerEntry, size: Int) {
        val picture = pictureOf(entry)
        key.iconDp = size
        key.icon = picture.icon?.let { tintedIcon(context, it, if (picture.tinted) colors.text else null) }
        key.glyph = picture.glyph
        key.glyphSp = if ((picture.glyph?.length ?: 0) > 2) 15f else 18f
        key.badge = picture.badge
    }

    private fun numberKey(entry: PickerEntry) = key(entry).apply {
        fill(colors.tile, 14f)
        shrinkTo = 0.6f
        titleColor = colors.text
        if (entry.id == "channel_list") {
            arrange = PickKey.Arrange.STACK
            show(this, entry, 22)
            gapDp = 3
            titleSp = 12f
            titleColor = colors.label
        } else {
            titleSp = 23f
            face = MEDIUM
        }
        title = entry.tile
    }

    private fun appTile(entry: PickerEntry) = key(entry).apply {
        val app = entry.id.removePrefix(ButtonActions.APP_PREFIX)
        check = PickKey.Check.EDGE
        face = Typeface.DEFAULT_BOLD
        shrinkTo = 0.75f
        title = entry.tile
        appKeys[app] = this
        paintApp(this, app)
    }

    private fun paintApp(key: PickKey, appId: String) {
        val color = appColor(appId)
        key.titleColor = if (color == null) colors.text else -1
        key.fill(color ?: colors.tile, 14f)
        key.invalidate()
    }

    /** An app's colour has arrived with its icon. */
    fun repaintApp(appId: String) {
        appKeys[appId]?.let { paintApp(it, appId) }
    }

    private fun stacked(entry: PickerEntry, height: Int, spacing: Int) = key(entry).apply {
        arrange = PickKey.Arrange.STACK
        fill(colors.tile, 0f)
        show(this, entry, 24)
        gapDp = spacing
        titleSp = if (spacing > 4) 12f else 13f
        minHeightDp = height
        startDp = 1
        endDp = 1
        title = entry.tile
    }

    private fun rowTile(
        entry: PickerEntry, height: Int = 52, iconDp: Int = 22, sp: Float = 14f,
        startPad: Int = 13, endPad: Int = 10, gap: Int = 10
    ) = key(entry).apply {
        arrange = PickKey.Arrange.ROW
        fill(colors.tile, 14f)
        show(this, entry, iconDp)
        titleSp = sp
        titleColor = colors.text
        minHeightDp = height
        startDp = startPad
        endDp = endPad
        gapDp = gap
        title = entry.tile
        sub = entry.sub
    }

    private fun chip(entry: PickerEntry) = key(entry).apply {
        fill(colors.tile, 22f)
        titleColor = colors.text
        minHeightDp = 44
        startDp = 16
        endDp = 16
        title = entry.tile
    }

    private fun colorBar(entry: PickerEntry) = key(entry).apply {
        val color = COLOR_KEYS.getValue(entry.id)
        fill(color, 12f)
        face = Typeface.DEFAULT_BOLD
        titleColor = if (entry.id == "yellow") 0xFF000000.toInt() else -1
        minHeightDp = 48
        title = entry.tile
    }

    private fun dialKey(entry: PickerEntry) = key(entry).apply {
        fill(null, -1f)
        pressScale = 0.82f
        minHeightDp = 0
        startDp = 0
        endDp = 0
        if (entry.id == "ok") {
            titleSp = 17f
            titleColor = colors.text
            face = Typeface.DEFAULT_BOLD
            title = "OK"
        } else show(this, entry, 24)
    }

    private fun offlineCard(tvName: String): View {
        val card = LinearLayout(context).apply {
            orientation = HORIZONTAL
            background = rounded(context, colors.tile, 22f)
            setPadding(context.dp(16), context.dp(16), context.dp(16), context.dp(16))
        }
        card.addView(ImageView(context).apply {
            setImageDrawable(tintedIcon(context, R.drawable.ic_tv_off, colors.text))
        }, LayoutParams(context.dp(28), context.dp(28)).apply {
            topMargin = context.dp(8)
            marginEnd = context.dp(14)
        })
        val words = column()
        words.addView(text(16f, colors.text, Typeface.DEFAULT_BOLD).apply { text = "$tvName is not connected" })
        words.addView(text(15f, colors.mutedOnTile).apply {
            text = "Turn it on to see all its apps."
            setPadding(0, context.dp(2), 0, 0)
        })
        words.addView(solidButton("Try again", 44) { onRetry() },
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(12) })
        card.addView(words, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        return card
    }

    // ── Checks ─────────────────────────────────────────────────────────────────

    /** [tapped] is the id that just landed, whose tiles bounce even if they had a check. */
    fun setOnRemote(ids: Set<String>, animate: Boolean, tapped: String? = null) {
        onRemote = ids
        refreshChecks(animate, tapped)
    }

    private fun refreshChecks(animate: Boolean, tapped: String? = null) {
        keys.forEach { (id, list) ->
            val on = id in onRemote
            list.forEach {
                it.setChecked(on, animate, again = on && id == tapped)
                describe(it, byId[id], on)
            }
        }
        for (i in 0 until resultScroller.childCount) {
            val row = resultScroller.getChildAt(i) as PickKey
            val id = row.tag as? String ?: continue
            val on = id in onRemote
            row.setChecked(on, animate, again = on && id == tapped)
            describe(row, byId[id], on)
        }
    }

    private fun describe(key: PickKey, entry: PickerEntry?, on: Boolean) {
        entry ?: return
        key.contentDescription = listOfNotNull(entry.name, entry.sub, if (on) "on your remote" else null).joinToString(", ")
    }

    // ── Tabs and scrolling ─────────────────────────────────────────────────────

    private fun spy(y: Int) {
        if (sectionViews.isEmpty()) return
        var current = 0
        sectionViews.values.forEachIndexed { i, section -> if (section.top <= y + context.dp(60)) current = i }
        if (y >= sections.height - scroller.height - context.dp(4) && y > context.dp(40)) current = sectionViews.size - 1
        tabs.select(current, animate = true)
    }

    private fun jumpTo(index: Int) {
        performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
        val section = sectionViews.values.elementAtOrNull(index) ?: return
        tabs.select(index, animate = true)
        val last = max(0, sections.height - scroller.height)
        val target = (if (index == 0) 0 else section.top).coerceAtMost(last)
        scrollRun?.cancel()
        scroller.fling(0)
        if (!BoardMotion.moves()) {
            scroller.scrollTo(0, target)
            return
        }
        // A far tab starts one screen short, so the trip is never a blur of everything between
        val far = (scroller.height * 1.5f).toInt()
        var from = scroller.scrollY
        if (abs(target - from) > far) from = if (target > from) target - scroller.height else target + scroller.height
        scrollRun = ValueAnimator.ofInt(from, target).apply {
            duration = BoardMotion.SCROLL_MS
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener { scroller.scrollTo(0, it.animatedValue as Int) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (scrollRun === animation) scrollRun = null
                }
            })
        }
        // Started once it is assigned: starting already scrolls, and the scroll must know this is a jump
        scrollRun?.start()
    }

    // ── Search ─────────────────────────────────────────────────────────────────

    private fun onQuery(raw: String) {
        clear.visibility = if (raw.isEmpty()) INVISIBLE else VISIBLE
        val on = raw.isNotBlank()
        if (on != searching) {
            searching = on
            // The sections stay laid out underneath, at the place they were left
            crossFade(browse, !on)
            crossFade(resultScroller, on)
        }
        if (!on) {
            hideNothing()
            return
        }
        val hits = searchButtons(entries, raw)
        this.hits.show(raw.trim(), hits)
        resultScroller.scrollToPosition(0)
        if (hits.isEmpty()) {
            nothingTitle.text = "Nothing called ${raw.trim()}"
            if (nothing.visibility != VISIBLE) {
                nothing.removeCallbacks(showNothing)
                nothing.postDelayed(showNothing, NONE_WAIT_MS)
            }
        } else hideNothing()
    }

    private fun hideNothing() {
        nothing.removeCallbacks(showNothing)
        nothing.animate().cancel()
        nothing.visibility = INVISIBLE
    }

    private inner class ResultList : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var found = listOf<PickerHit>()
        private var query = ""

        @SuppressLint("NotifyDataSetChanged")
        fun show(query: String, found: List<PickerHit>) {
            this.query = query
            this.found = found
            notifyDataSetChanged()
        }

        override fun getItemCount() = found.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val row = resultKey()
            row.layoutParams = RecyclerView.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = context.dp(8) }
            return object : RecyclerView.ViewHolder(row) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) =
            bind(holder.itemView as PickKey, found[position], query)
    }

    private fun bind(row: PickKey, hit: PickerHit, query: String) {
        val entry = hit.entry
        row.tag = entry.id
        show(row, entry, 24)
        if (row.badge != null) {
            row.iconDp = if (row.glyph != null) 32 else 24
            row.glyphSp = 18f
        }
        row.iconBoxDp = 36
        row.title = marked(entry.name, query)
        row.sub = subtitle(hit, query)
        row.setOnClickListener { onPick(entry) }
        row.setChecked(entry.id in onRemote, animate = false)
        describe(row, entry, entry.id in onRemote)
    }

    private fun resultKey() = PickKey(context, colors).apply {
        arrange = PickKey.Arrange.ROW
        check = PickKey.Check.END
        fill(colors.tile, 18f)
        titleSp = 17f
        titleColor = colors.soft
        subSp = 14f
        minHeightDp = 64
        startDp = 14
        endDp = 14
        gapDp = 14
    }

    private fun marked(text: String, query: String): CharSequence {
        val at = text.lowercase().indexOf(query.lowercase())
        if (at < 0) return text
        return SpannableString(text).apply {
            setSpan(ForegroundColorSpan(colors.text), at, at + query.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(StyleSpan(Typeface.BOLD), at, at + query.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun subtitle(hit: PickerHit, query: String): CharSequence {
        val first = hit.entry.sub ?: hit.entry.group.title
        val alias = hit.alias ?: return marked(first, query)
        val text = android.text.SpannableStringBuilder(first).append(", ").append(marked(alias, query))
        return text
    }

    fun clearSearch() {
        search.text.clear()
    }

    private fun focusSearch() {
        search.requestFocus()
        context.getSystemService(InputMethodManager::class.java).showSoftInput(search, 0)
    }

    fun hideKeyboard() {
        context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(windowToken, 0)
        search.clearFocus()
    }

    /** Back to how a freshly opened page looks. */
    fun reset() {
        scrollRun?.cancel()
        search.text.clear()
        search.clearFocus()
        requestFocus()
        for (view in listOf(browse, resultScroller)) view.animate().cancel()
        browse.visibility = VISIBLE
        browse.alpha = 1f
        resultScroller.visibility = INVISIBLE
        searching = false
        hideNothing()
        scroller.scrollTo(0, 0)
        tabs.select(0, animate = false)
    }

    // ── Pieces ─────────────────────────────────────────────────────────────────

    private fun buildNothing() {
        nothing.apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(context.dp(24), context.dp(56), context.dp(24), 0)
            visibility = INVISIBLE
            accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        }
        nothing.addView(ImageView(context).apply {
            setImageDrawable(tintedIcon(context, R.drawable.ic_search, colors.faint))
        }, LayoutParams(context.dp(34), context.dp(34)))
        nothingTitle.gravity = Gravity.CENTER
        nothing.addView(nothingTitle.apply { setPadding(0, context.dp(14), 0, context.dp(8)) })
        nothing.addView(text(16f, colors.muted).apply {
            text = "An app shows up here once it is installed on the TV."
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.2f)
        })
        nothing.addView(solidButton("Show everything", 48) { clearSearch() },
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(20) })
    }

    private fun column() = LinearLayout(context).apply {
        orientation = VERTICAL
        clipChildren = false
        clipToPadding = false
    }

    private fun text(sp: Float, color: Int, face: Typeface = Typeface.DEFAULT) = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        typeface = face
    }

    private fun solidButton(label: String, height: Int, onClick: () -> Unit) = TextView(context).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTextColor(colors.page)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        minHeight = context.dp(height)
        setPadding(context.dp(21), context.dp(8), context.dp(21), context.dp(8))
        background = RippleDrawable(ColorStateList.valueOf(0x55888888), rounded(context, colors.text, height / 2f), null)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
        accessibilityDelegate = AsButton
    }

    private fun iconButton(res: Int, size: Int, description: String, onClick: () -> Unit) = ImageView(context).apply {
        setImageDrawable(tintedIcon(context, res, ColorUtil.mix(colors.page, colors.text, 0.78f)))
        val pad = context.dp((44 - size) / 2)
        setPadding(pad, pad, pad, pad)
        contentDescription = description
        background = RippleDrawable(ColorStateList.valueOf(colors.ripple), null, oval(-1))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
        accessibilityDelegate = AsButton
    }

    private fun crossFade(view: View, show: Boolean) {
        view.animate().cancel()
        if (show) {
            if (view.visibility != VISIBLE) view.alpha = 0f
            view.visibility = VISIBLE
            fade(view, true)
        } else view.animate().alpha(0f).setDuration(BoardMotion.FADE_MS).withEndAction { view.visibility = INVISIBLE }.start()
    }

    private fun fade(view: View, fromNothing: Boolean) {
        if (fromNothing && view.alpha == 1f) view.alpha = 0f
        view.animate().alpha(1f).setInterpolator(DecelerateInterpolator()).setDuration(BoardMotion.FADE_MS).start()
    }

    private object AsButton : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.className = android.widget.Button::class.java.name
        }
    }

    private companion object {
        const val HINT = "Search buttons and apps"
        const val NONE_WAIT_MS = 150L
        val COLOR_KEYS = mapOf("red" to 0xFFE53935.toInt(), "green" to 0xFF2E7D32.toInt(),
            "yellow" to 0xFFF9A825.toInt(), "blue" to 0xFF1565C0.toInt())
    }
}

/** A page that tells when a finger lands on it, so a running tab jump can let go. */
private class SectionScroller(context: Context) : ScrollView(context) {
    var onTouched: () -> Unit = {}

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) onTouched()
        return super.dispatchTouchEvent(ev)
    }
}

/** The text tabs, with a line that slides to the section in view. */
class TabStrip(context: Context, private val colors: PickerColors, titles: List<String>, private val onTab: (Int) -> Unit) :
    HorizontalScrollView(context) {

    private var selected = 0
    private var lineLeft = 0f
    private var lineRight = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val corner = context.dpF(2f)

    private val row = object : LinearLayout(context) {
        override fun dispatchDraw(canvas: Canvas) {
            super.dispatchDraw(canvas)
            paint.color = colors.text
            val bottom = height.toFloat()
            canvas.save()
            canvas.clipRect(lineLeft - 1, bottom - context.dpF(3f), lineRight + 1, bottom)
            canvas.drawRoundRect(lineLeft, bottom - context.dpF(3f), lineRight, bottom + corner, corner, corner, paint)
            canvas.restore()
        }
    }

    private val tabs = titles.mapIndexed { i, title -> Tab(context, title).apply { setOnClickListener { onTab(i) } } }

    private fun property(name: String, get: () -> Float, set: (Float) -> Unit) =
        SpringAnimation(row, object : FloatPropertyCompat<View>(name) {
            override fun getValue(view: View) = get()
            override fun setValue(view: View, value: Float) { set(value); view.invalidate() }
        }).setSpring(BoardMotion.SETTLE.force())

    private val leftSpring = property("lineLeft", { lineLeft }) { lineLeft = it }
    private val rightSpring = property("lineRight", { lineRight }) { lineRight = it }

    init {
        isHorizontalScrollBarEnabled = false
        row.setPadding(context.dp(5), 0, context.dp(5), 0)
        tabs.forEach(row::addView)
        addView(row)
        tabs[0].isSelected = true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        paint.color = colors.line
        val y = height - context.dpF(1f)
        canvas.drawRect(scrollX.toFloat(), y, scrollX + width.toFloat(), height.toFloat(), paint)
    }

    init { setWillNotDraw(false) }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        if (!leftSpring.isRunning) place(selected, false)
    }

    fun select(index: Int, animate: Boolean) {
        if (index == selected && animate) return
        tabs[selected].isSelected = false
        selected = index
        tabs[index].isSelected = true
        place(index, animate && BoardMotion.moves())
    }

    private fun place(index: Int, animate: Boolean) {
        val tab = tabs[index]
        if (tab.width == 0) return
        val left = tab.left + tab.paddingLeft.toFloat()
        val right = tab.right - tab.paddingRight.toFloat()
        if (animate) {
            leftSpring.animateToFinalPosition(left)
            rightSpring.animateToFinalPosition(right)
        } else {
            leftSpring.cancel()
            rightSpring.cancel()
            lineLeft = left
            lineRight = right
            row.invalidate()
        }
        // Keep it in view, with the next one along peeking
        if (row.width <= width) return
        val before = context.dp(40)
        if (!animate) scrollTo(0.coerceAtLeast(min(tab.left - before, row.width - width).takeIf { index > 1 } ?: 0), 0)
        else if (tab.left < scrollX + context.dp(16) || tab.right > scrollX + width - before)
            smoothScrollTo(max(0, tab.left - before), 0)
    }

    /** As wide as its word in bold, so that selecting it moves nothing. */
    private inner class Tab(context: Context, private val title: String) : View(context) {
        private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = context.sp(16f)
            textAlign = Paint.Align.CENTER
        }

        init {
            // 22 between two words, half on each side of each tab
            setPadding(context.dp(11), 0, context.dp(11), 0)
            isClickable = true
            isFocusable = true
            contentDescription = title
            background = RippleDrawable(ColorStateList.valueOf(colors.ripple), null, rounded(context, -1, 8f))
            ViewCompat.setAccessibilityDelegate(this, object : androidx.core.view.AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.roleDescription = "Tab"
                    info.isSelected = host.isSelected
                }
            })
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            ink.typeface = Typeface.DEFAULT_BOLD
            setMeasuredDimension(ink.measureText(title).roundToInt() + paddingLeft + paddingRight,
                max(context.dp(48), (ink.textSize * 1.4f).toInt() + context.dp(16)))
        }

        override fun dispatchSetSelected(selected: Boolean) = invalidate()

        override fun setSelected(selected: Boolean) {
            super.setSelected(selected)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            ink.typeface = if (isSelected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            ink.color = if (isSelected) colors.text else colors.muted
            canvas.drawText(title, width / 2f, height / 2f - (ink.ascent() + ink.descent()) / 2f, ink)
        }
    }
}
