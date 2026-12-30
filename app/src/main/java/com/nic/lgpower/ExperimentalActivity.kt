package com.nic.lgpower

import android.os.Bundle
import android.view.View
import android.widget.Switch
import androidx.appcompat.app.AppCompatActivity

/** Settings > Experimental features. */
class ExperimentalActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("webos", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_experimental)
        val theme = ThemeManager.getActiveTheme(this)
        val root = findViewById<View>(R.id.experimental_root)
        SystemBars.applyTo(this, root, theme.windowBg)
        ThemeManager.applyToRoot(root, theme)
        applySystemBarColors(theme)

        val sw = findViewById<Switch>(R.id.switch_edit_buttons)
        sw.tintFor(theme)
        sw.isChecked = ButtonStore.editingOn(prefs)
        makeRowToggle(sw)
        sw.setOnCheckedChangeListener { _, on -> ButtonStore.setEditingOn(prefs, on) }
        findViewById<View>(R.id.row_edit_buttons).visibility = if (EDIT_BUTTONS_READY) View.VISIBLE else View.GONE
    }

    companion object {
        /** Off until there is an editor, so no build shows a switch that does nothing. */
        private const val EDIT_BUTTONS_READY = false

        /** Without a single feature on the page, Settings leaves its row out. */
        const val hasFeatures = EDIT_BUTTONS_READY
    }
}
