package com.nic.lgpower

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import androidx.core.view.doOnLayout
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView

class SettingsActivity : AppCompatActivity() {

    companion object {
        const val PREF_HAS_TIPPED = "has_tipped"
        const val EXTRA_FAKE_TIP = "fake_tip"
        const val EXTRA_SHOW_SHORTCUTS = "show_shortcuts"
    }

    private val prefs  by lazy { getSharedPreferences("webos", MODE_PRIVATE) }
    private val client by lazy { WebOsClient(this) }

    private lateinit var tvShortcutsSummary: TextView
    private lateinit var appsGrid:           RecyclerView
    private lateinit var adapter:            AppGridAdapter

    private var tipJar: TipSource? = null
    private var tipOptions: List<TipOption> = emptyList()
    private var tipPending = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        SystemBars.applyTo(this, findViewById(R.id.settings_root), ThemeManager.getActiveTheme(this).windowBg)
        applyTheme()

        findViewById<View>(R.id.row_add_tv).setOnClickListener {
            startActivity(android.content.Intent(this, SetupActivity::class.java)
                .putExtra(SetupActivity.EXTRA_ADD_TV, true))
        }

        // Controls toggles
        val switchKeepScreenOn     = findViewById<Switch>(R.id.switch_keep_screen_on)
        switchKeepScreenOn.isChecked     = prefs.getBoolean("keep_screen_on", false)
        refreshWakeActionLabel()
        findViewById<View>(R.id.row_wake_action).setOnClickListener { openWakeActionPicker() }
        val switchChannelPill = findViewById<Switch>(R.id.switch_channel_pill)
        switchChannelPill.isChecked = RightPill.get(prefs) == RightPill.CHANNEL
        val switchPad = findViewById<Switch>(R.id.switch_pad_instead_of_dpad)
        switchPad.isChecked = prefs.getBoolean(MainActivity.PREF_PAD_INSTEAD_OF_DPAD, false)
        switchPad.setOnCheckedChangeListener { _, v ->
            prefs.edit().putBoolean(MainActivity.PREF_PAD_INSTEAD_OF_DPAD, v).apply()
        }
        val switchVolumeSwipe = findViewById<Switch>(R.id.switch_volume_swipe)
        switchVolumeSwipe.isChecked = prefs.getBoolean(MainActivity.PREF_VOLUME_SWIPE, true)
        switchVolumeSwipe.setOnCheckedChangeListener { _, v ->
            prefs.edit().putBoolean(MainActivity.PREF_VOLUME_SWIPE, v).apply()
        }
        val switchBrightnessSwipe = findViewById<Switch>(R.id.switch_brightness_swipe)
        switchBrightnessSwipe.isChecked = prefs.getBoolean(MainActivity.PREF_BRIGHTNESS_SWIPE, true)
        switchBrightnessSwipe.setOnCheckedChangeListener { _, v ->
            prefs.edit().putBoolean(MainActivity.PREF_BRIGHTNESS_SWIPE, v).apply()
        }
        // The brightness pill only exists while the right pill is on brightness.
        fun showBrightnessSwipeRow(channel: Boolean) {
            val vis = if (channel) View.GONE else View.VISIBLE
            findViewById<View>(R.id.row_brightness_swipe).visibility = vis
            findViewById<View>(R.id.divider_brightness_swipe).visibility = vis
        }
        showBrightnessSwipeRow(switchChannelPill.isChecked)
        switchChannelPill.setOnCheckedChangeListener { _, v ->
            RightPill.set(prefs, if (v) RightPill.CHANNEL else RightPill.BRIGHTNESS)
            showBrightnessSwipeRow(v)
        }
        val switchLockButtons = findViewById<Switch>(R.id.switch_lock_buttons)
        switchLockButtons.isChecked = ButtonStore.locked(prefs)
        switchLockButtons.setOnCheckedChangeListener { _, v -> ButtonStore.setLocked(prefs, v) }
        listOf(switchKeepScreenOn, switchChannelPill, switchPad, switchVolumeSwipe, switchBrightnessSwipe, switchLockButtons).forEach { makeRowToggle(it) }
        switchKeepScreenOn.setOnCheckedChangeListener { sw, v ->
            if (!v) { prefs.edit().putBoolean("keep_screen_on", false).apply(); return@setOnCheckedChangeListener }
            if (prefs.getBoolean("keep_screen_on", false)) return@setOnCheckedChangeListener
            // A static remote left on for hours is exactly what burns in an OLED phone
            showWarningSheet(
                chipText = "SCREEN STAYS ON",
                title = "Careful with OLED screens",
                body = "The remote will keep the screen awake for as long as it's open, even if you put the phone down. " +
                    "On an OLED phone that can burn the remote layout into the panel over time, and it drains the battery. " +
                    "Meant for a spare phone used as a dedicated remote.",
                buttonText = "Keep screen on",
                cancelClosesScreen = false,
                onAccept = { prefs.edit().putBoolean("keep_screen_on", true).apply() },
                onCancel = { sw.isChecked = false }
            )
        }
        tvShortcutsSummary  = findViewById(R.id.tv_shortcuts_summary)
        appsGrid            = findViewById(R.id.apps_grid)

        // Auto-save on every selection/reorder change
        adapter = AppGridAdapter(this, client) { chosen ->
            client.saveShortcuts(chosen)
            updateSummary(chosen)
            Thread {
                chosen.forEach { app ->
                    if (!app.iconUrl.isNullOrEmpty() && client.loadCachedIcon(app.id) == null)
                        client.cacheIcon(app.id, app.iconUrl)
                }
            }.start()
        }

        appsGrid.adapter = adapter
        appsGrid.layoutManager = GridLayoutManager(this, 4)
        (appsGrid.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false

        val touchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT, 0
        ) {
            override fun getMovementFlags(rv: RecyclerView, vh: RecyclerView.ViewHolder): Int {
                val pos = vh.bindingAdapterPosition
                val drag = if (pos >= 0 && adapter.isSelected(pos))
                    ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT
                else 0
                return makeMovementFlags(drag, 0)
            }
            override fun onMove(rv: RecyclerView, from: RecyclerView.ViewHolder, to: RecyclerView.ViewHolder): Boolean {
                val f = from.bindingAdapterPosition
                val t = to.bindingAdapterPosition
                if (f < 0 || t < 0 || t >= adapter.selectedCount) return false
                adapter.moveItem(f, t)
                return true
            }
            override fun onSelectedChanged(vh: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(vh, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && vh != null) {
                    vh.itemView.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                    vh.itemView.animate().scaleX(1.12f).scaleY(1.12f).alpha(0.85f).setDuration(120).start()
                    // The grid sits inside the settings scroll view, which otherwise steals the drag
                    appsGrid.parent.requestDisallowInterceptTouchEvent(true)
                }
            }
            override fun clearView(rv: RecyclerView, vh: RecyclerView.ViewHolder) {
                super.clearView(rv, vh)
                vh.itemView.animate().cancel()
                vh.itemView.scaleX = 1f; vh.itemView.scaleY = 1f; vh.itemView.alpha = 1f
                appsGrid.parent.requestDisallowInterceptTouchEvent(false)
                adapter.commitOrder()
            }
            override fun isLongPressDragEnabled() = false
            override fun onSwiped(vh: RecyclerView.ViewHolder, dir: Int) {}
        })
        touchHelper.attachToRecyclerView(appsGrid)
        adapter.onStartDrag = { vh -> touchHelper.startDrag(vh) }

        // Pre-populate grid with current shortcuts so user can reorder without loading all apps
        val current = client.loadShortcuts()
        if (current.isNotEmpty()) {
            adapter.setApps(current, current)
            appsGrid.visibility = View.VISIBLE
            updateSummary(current)
        } else {
            tvShortcutsSummary.text = "No shortcuts configured — load apps from TV to pick some"
        }

        findViewById<View>(R.id.row_service_wifi).setOnClickListener {
            startActivity(android.content.Intent(this, ServiceMenuWifiActivity::class.java))
        }
        // The IR page does nothing on a phone without a blaster, so the row is not offered there
        val hasIr = (getSystemService(CONSUMER_IR_SERVICE) as? android.hardware.ConsumerIrManager)
            ?.hasIrEmitter() == true
        val irVisibility = if (hasIr) View.VISIBLE else View.GONE
        findViewById<View>(R.id.divider_service_ir).visibility = irVisibility
        findViewById<View>(R.id.row_service_ir).apply {
            visibility = irVisibility
            setOnClickListener {
                startActivity(android.content.Intent(this@SettingsActivity, ServiceRemoteActivity::class.java))
            }
        }

        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_SHOW_SHORTCUTS, false)) {
            val root = findViewById<androidx.core.widget.NestedScrollView>(R.id.settings_root)
            root.doOnLayout { root.scrollTo(0, findViewById<View>(R.id.tv_section_shortcuts).top - (12 * resources.displayMetrics.density).toInt()) }
        }

        val experimentalVisibility = if (ExperimentalActivity.hasFeatures) View.VISIBLE else View.GONE
        findViewById<View>(R.id.divider_experimental).visibility = experimentalVisibility
        findViewById<View>(R.id.row_experimental).apply {
            visibility = experimentalVisibility
            setOnClickListener {
                startActivity(android.content.Intent(this@SettingsActivity, ExperimentalActivity::class.java))
            }
        }
        // Back to the remote, which opens its editor once this screen has slid away
        findViewById<View>(R.id.row_edit_remote).setOnClickListener {
            RemoteEditor.requested = true
            finish()
        }
        findViewById<View>(R.id.row_remote_layouts).setOnClickListener {
            TvStore.activeId(prefs)?.let(::openLayouts)
        }

        setupTipJar()
        // The tour runs on the remote itself, so hand back to it
        findViewById<View>(R.id.row_tour).setOnClickListener {
            prefs.edit().putBoolean("tour_pending", true).apply()
            finish()
        }
        findViewById<View>(R.id.row_release_notes).setOnClickListener {
            showReleaseNotesDialog("Release notes", ReleaseNotes.all, "Close", markLatest = true)
        }
        findViewById<View>(R.id.row_contact).setOnClickListener { ContactMail.open(this) }
        findViewById<View>(R.id.row_conn_report).setOnClickListener { showConnReportSheet(client) }
        // Hidden: a long press on the app header opens the keyboard test
        findViewById<View>(R.id.row_app_header).setOnLongClickListener {
            it.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            startActivity(android.content.Intent(this, KeyboardTestActivity::class.java))
            true
        }

        // Theme picker
        refreshThemeLabel()
        findViewById<View>(R.id.row_theme).setOnClickListener { openThemePicker() }
        findViewById<View>(R.id.row_create_theme).setOnClickListener {
            openThemeEditor(baseId = ThemeManager.getActiveThemeId(this), editId = null)
        }

        // Load full app list from TV
        val loadAppsSpinner = findViewById<ProgressBar>(R.id.load_apps_spinner)
        findViewById<Button>(R.id.btn_load_apps).setOnClickListener { loadBtn ->
            loadAppsSpinner.visibility = View.VISIBLE
            loadBtn.isEnabled = false
            Thread {
                val (apps, error) = client.listApps()
                runOnUiThread {
                    loadAppsSpinner.visibility = View.GONE
                    loadBtn.isEnabled = true
                    if (error != null) {
                        Toast.makeText(this, error, Toast.LENGTH_LONG).show()
                        return@runOnUiThread
                    }
                    if (apps.isEmpty()) {
                        Toast.makeText(this, "No apps returned by TV", Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                    adapter.setApps(apps, adapter.selectedApps.ifEmpty { client.loadShortcuts() })
                    appsGrid.visibility = View.VISIBLE
                    // Download missing icons in parallel
                    val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
                    apps.forEach { app ->
                        if (app.iconUrl.isNullOrEmpty()) return@forEach
                        if (client.loadCachedIcon(app.id) != null) return@forEach
                        pool.submit {
                            client.cacheIcon(app.id, app.iconUrl)
                            runOnUiThread { adapter.refreshItem(app.id) }
                        }
                    }
                    pool.shutdown()
                }
            }.start()
        }
    }

    private var pendingThemeRefresh = false

    private fun refreshThemeLabel() {
        val themes = ThemeManager.listThemes(this)
        val activeId = ThemeManager.getActiveThemeId(this)
        findViewById<TextView>(R.id.tv_current_theme).text =
            themes.firstOrNull { it.id == activeId }?.name ?: "Dark"
    }

    private fun refreshWakeActionLabel() {
        findViewById<TextView>(R.id.tv_wake_action).text = WakeAction.get(prefs).display
    }

    // Inputs come from the TV when it answers, otherwise from the last list it gave us,
    // so the picker still works with the TV off. Shortcuts are local.
    private fun openWakeActionPicker() {
        Thread {
            val live = client.getExternalInputList().first
            val inputs = live.ifEmpty { client.cachedInputs() }
            val apps = client.loadShortcuts()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (inputs.isEmpty()) Toast.makeText(this, "Turn the TV on once to list its inputs here", Toast.LENGTH_LONG).show()
                showWakeActionPicker(inputs, apps)
            }
        }.start()
    }

    private fun showWakeActionPicker(inputs: List<WebOsClient.InputSource>, apps: List<WebOsClient.TvApp>) {
        val current = WakeAction.get(prefs)
        val options = mutableListOf(
            WakeAction.Action(WakeAction.HOME),
            WakeAction.Action(WakeAction.STAY),
        )
        inputs.forEach { options.add(WakeAction.Action(WakeAction.INPUT, it.id, it.label)) }
        apps.forEach { options.add(WakeAction.Action(WakeAction.APP, it.id, it.title)) }
        val keyOf = { a: WakeAction.Action -> "${a.kind}:${a.id}" }
        showPickerSheet(
            "After waking the TV",
            options.map { Triple(keyOf(it), it.display, keyOf(it) == keyOf(current)) }
        ) { key ->
            options.firstOrNull { keyOf(it) == key }?.let { WakeAction.set(prefs, it) }
            refreshWakeActionLabel()
        }
    }

    private fun openThemePicker() {
        val themes = ThemeManager.listThemes(this)
        val activeId = ThemeManager.getActiveThemeId(this)
        showPickerSheet(
            "Theme",
            themes.map { Triple(it.id, it.name, it.id == activeId) },
            onLongPress = { id -> showThemeActions(id) }
        ) { id ->
            ThemeManager.setActiveThemeId(this, id)
            recreate()
        }
    }

    /** Long-press a theme to duplicate it, or edit/delete it if it's custom. */
    private fun showThemeActions(id: String) {
        val theme = ThemeManager.listThemes(this).firstOrNull { it.id == id } ?: return
        val actions = buildList {
            add(Triple("duplicate", "Duplicate", false))
            if (theme.editable) {
                add(Triple("edit", "Edit", false))
                add(Triple("delete", "Delete", false))
            }
        }
        showPickerSheet(theme.name, actions) { action ->
            when (action) {
                "duplicate" -> openThemeEditor(baseId = id, editId = null)
                "edit"      -> openThemeEditor(baseId = id, editId = id)
                "delete"    -> {
                    ThemeManager.deleteCustom(this, id)
                    recreate()
                }
            }
        }
    }

    private fun openThemeEditor(baseId: String, editId: String?) {
        pendingThemeRefresh = true
        startActivity(android.content.Intent(this, ThemeEditorActivity::class.java).apply {
            putExtra(ThemeEditorActivity.EXTRA_BASE_ID, baseId)
            if (editId != null) putExtra(ThemeEditorActivity.EXTRA_EDIT_ID, editId)
        })
    }

    override fun onResume() {
        super.onResume()
        // Coming back from the editor: a theme may have been created, edited,
        // or made active — rebuild this screen so it reflects the change.
        if (pendingThemeRefresh) {
            pendingThemeRefresh = false
            recreate()
            return
        }
        refreshTvRows()
        refreshLayoutRow()
        refreshFullRemoteNotes()
        tipJar?.refreshPurchases()
        if (prefs.getBoolean(Tour.PREF_SETTINGS, false)) {
            prefs.edit().putBoolean(Tour.PREF_SETTINGS, false).apply()
            findViewById<View>(R.id.settings_root).postDelayed({
                if (!isFinishing) showSpotlightTour(Tour.settingsSteps)
            }, 450)
        }
    }

    @Suppress("DEPRECATION")
    private fun applyTheme() {
        val theme = ThemeManager.getActiveTheme(this)
        ThemeManager.applyToRoot(findViewById(R.id.settings_root), theme)
        window.statusBarColor = theme.windowBg
        window.navigationBarColor = theme.windowBg
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val flags = window.decorView.systemUiVisibility
            window.decorView.systemUiVisibility = if (theme.statusBarLightIcons)
                flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            else
                flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
        }
        val trackCsl = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(theme.switchTrackOn, theme.switchTrackOff)
        )
        val thumbCsl = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(theme.switchThumbOn, theme.switchThumbOff)
        )
        listOf(R.id.switch_channel_pill, R.id.switch_pad_instead_of_dpad, R.id.switch_volume_swipe, R.id.switch_brightness_swipe, R.id.switch_keep_screen_on, R.id.switch_lock_buttons)
            .forEach { id ->
                val sw = findViewById<Switch>(id) ?: return@forEach
                sw.trackTintList = trackCsl
                sw.thumbTintList = thumbCsl
            }
        val dp = resources.displayMetrics.density
        val ghostBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 10f * dp
            setColor(0)
            setStroke((1f * dp).toInt(), theme.btnGhostBorder)
        }
        val accentBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 10f * dp
            setColor(theme.btnAccentBg)
        }
        val chevronTint = if (theme.statusBarLightIcons) 0xFFAAAAAA.toInt() else 0xFF555555.toInt()
        findViewById<Button>(R.id.btn_load_apps)
            ?.compoundDrawableTintList = ColorStateList.valueOf(chevronTint)
    }

    private fun openLayouts(tvId: String) = startActivity(android.content.Intent(this, LayoutActivity::class.java)
        .putExtra(LayoutActivity.EXTRA_TV_ID, tvId))

    /** The active TV's choice; the chooser it opens names that TV. */
    private fun refreshLayoutRow() {
        val tv = TvStore.activeId(prefs)
        val visibility = if (tv == null) View.GONE else View.VISIBLE
        findViewById<View>(R.id.divider_remote_layouts).visibility = visibility
        findViewById<View>(R.id.row_remote_layouts).visibility = visibility
        findViewById<TextView>(R.id.tv_current_layout).text = LayoutStore.chosen(prefs, tv).label
        val editing = if (tv != null && ButtonStore.editingOn(prefs)) View.VISIBLE else View.GONE
        findViewById<View>(R.id.divider_edit_remote).visibility = editing
        findViewById<View>(R.id.row_edit_remote).visibility = editing
        findViewById<View>(R.id.divider_lock_buttons).visibility = editing
        findViewById<View>(R.id.row_lock_buttons).visibility = editing
    }

    private fun refreshTvRows() {
        val theme = ThemeManager.getActiveTheme(this)
        val d = resources.displayMetrics.density
        val container = findViewById<android.widget.LinearLayout>(R.id.tvs_container)
        container.removeAllViews()
        val activeId = TvStore.activeId(prefs)
        TvStore.list(prefs).forEach { tv ->
            val row = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding((16 * d).toInt(), 0, (12 * d).toInt(), 0)
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT, (56 * d).toInt())
                isClickable = true; isFocusable = true
                val out = android.util.TypedValue()
                theme.let { getTheme().resolveAttribute(android.R.attr.selectableItemBackground, out, true) }
                setBackgroundResource(out.resourceId)
                setOnClickListener {
                    startActivity(android.content.Intent(this@SettingsActivity, TvDetailActivity::class.java)
                        .putExtra(TvDetailActivity.EXTRA_TV_ID, tv.id))
                }
            }
            val text = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                addView(TextView(this@SettingsActivity).apply {
                    this.text = tv.name; textSize = 15f; setTextColor(theme.primaryText)
                })
                addView(TextView(this@SettingsActivity).apply {
                    this.text = tv.ip.ifBlank { "No address" }; textSize = 12f; setTextColor(theme.secondaryText)
                })
            }
            row.addView(text)
            if (tv.id == activeId) row.addView(TextView(this).apply {
                this.text = "In use"; textSize = 12f; setTextColor(theme.btnAccentBg)
                setPadding(0, 0, (8 * d).toInt(), 0)
            })
            row.addView(android.widget.ImageView(this).apply {
                setImageResource(R.drawable.ic_chevron_right)
                imageTintList = ColorStateList.valueOf(if (theme.statusBarLightIcons) 0xFFAAAAAA.toInt() else 0xFF555555.toInt())
                layoutParams = android.widget.LinearLayout.LayoutParams((16 * d).toInt(), (16 * d).toInt())
            })
            container.addView(row)
            container.addView(rowDivider(theme, 32))
            val layout = LayoutStore.chosen(prefs, tv.id).label
            container.addView(subRow(theme, "Layout", layout, 15f, 52) { openLayouts(tv.id) }
                .apply { contentDescription = "Layout for ${tv.name}, $layout" })
            container.addView(rowDivider(theme, 16))
        }
    }

    /** Layouts bring their own arrows and have no brightness, so these settings say where they apply. */
    private fun refreshFullRemoteNotes() {
        val on = LayoutStore.anyInUse(prefs)
        fun note(text: String) = if (on) "Full remote only. $text" else text
        findViewById<View>(R.id.tv_channel_pill_note).visibility = if (on) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.tv_pad_note).text = note("Replaces the arrows with a pointer pad")
        findViewById<TextView>(R.id.tv_brightness_swipe_note).text = note("Turn off to stop accidental brightness jumps")
    }

    private val tipListener = object : TipListener {
        override fun onOptionsReady(options: List<TipOption>) {
            tipOptions = options
            refreshTipUi()
        }
        override fun onPending(pending: Boolean) {
            tipPending = pending
            refreshTipUi()
        }
        override fun onTipped() {
            prefs.edit().putBoolean(PREF_HAS_TIPPED, true).apply()
            refreshTipUi()
            val anchor = findViewById<View>(R.id.btn_tip)
            anchor.performHapticFeedback(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) android.view.HapticFeedbackConstants.CONFIRM
                else android.view.HapticFeedbackConstants.VIRTUAL_KEY)
        }
        override fun onError() {
            Toast.makeText(this@SettingsActivity, "Couldn't complete the tip. Please try again.", Toast.LENGTH_LONG).show()
        }
    }

    private fun setupTipJar() {
        val jar: TipSource = if (BuildConfig.DEBUG && intent.getBooleanExtra(EXTRA_FAKE_TIP, false))
            FakeTipJar(tipListener) else PlayTipJar(this, tipListener)
        tipJar = jar
        findViewById<View>(R.id.btn_tip).setOnClickListener {
            it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
            showTipSheet(tipOptions) { option -> jar.launch(this, option.productId) }
        }
        refreshTipUi()
        jar.start()
    }

    private fun refreshTipUi() {
        val theme = ThemeManager.getActiveTheme(this)
        val d = resources.displayMetrics.density
        val tipped = prefs.getBoolean(PREF_HAS_TIPPED, false)
        findViewById<View>(R.id.tip_button_wrap).visibility =
            if (tipOptions.isEmpty()) View.GONE else View.VISIBLE
        findViewById<View>(R.id.tip_pending_spinner).visibility = if (tipPending) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.tv_app_status).text = when {
            tipPending -> "Waiting for your tip to go through"
            tipped -> "Version ${BuildConfig.VERSION_NAME} · thanks for the tip!"
            else -> "Version ${BuildConfig.VERSION_NAME} · free, no ads"
        }

        val button = findViewById<View>(R.id.btn_tip)
        val label = findViewById<TextView>(R.id.btn_tip_label)
        val icon = findViewById<android.widget.ImageView>(R.id.btn_tip_icon)
        button.isEnabled = !tipPending
        button.alpha = if (tipPending) 0.5f else 1f
        if (tipped) {
            label.text = "Tip again"
            label.setTextColor(theme.secondaryText)
            label.typeface = android.graphics.Typeface.DEFAULT
            icon.visibility = View.GONE
            button.background = RippleDrawable(
                ColorStateList.valueOf(ColorUtil.withAlpha(theme.primaryText, 0x2A)),
                GradientDrawable().apply {
                    cornerRadius = 10f * d; setColor(0); setStroke((1f * d).toInt(), theme.btnGhostBorder)
                },
                GradientDrawable().apply { cornerRadius = 10f * d; setColor(Color.WHITE) })
        } else {
            label.text = "Leave a tip"
            label.setTextColor(theme.btnAccentText)
            label.typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            icon.visibility = View.VISIBLE
            icon.imageTintList = ColorStateList.valueOf(theme.btnAccentText)
            button.background = RippleDrawable(
                ColorStateList.valueOf(ColorUtil.withAlpha(theme.btnAccentText, 0x2A)),
                GradientDrawable().apply { cornerRadius = 10f * d; setColor(theme.btnAccentBg) },
                GradientDrawable().apply { cornerRadius = 10f * d; setColor(Color.WHITE) })
        }
    }

    override fun onDestroy() {
        tipJar?.close()
        super.onDestroy()
    }

    private fun updateSummary(chosen: List<WebOsClient.TvApp>) {
        tvShortcutsSummary.text = "Tap to add or remove · Long-press to reorder · ${chosen.size}/8 selected"
    }
}
