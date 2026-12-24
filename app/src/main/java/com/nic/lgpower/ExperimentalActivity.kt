package com.nic.lgpower

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/** Settings > Experimental features: the switch for Remote layouts and, while on, each TV's choice. */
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

        val sw = findViewById<Switch>(R.id.switch_remote_layouts)
        sw.tintFor(theme)
        sw.isChecked = LayoutStore.featureOn(prefs)
        makeRowToggle(sw)
        sw.setOnCheckedChangeListener { _, on ->
            LayoutStore.setFeatureOn(prefs, on)
            refresh()
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val theme = ThemeManager.getActiveTheme(this)
        val rows = findViewById<LinearLayout>(R.id.layout_rows)
        rows.removeAllViews()
        if (LayoutStore.featureOn(prefs)) {
            val tvs = TvStore.list(prefs)
            tvs.forEach { tv ->
                rows.addView(rowDivider(theme, 32))
                val label = if (tvs.size == 1) "Layout for ${tv.name}" else tv.name
                rows.addView(subRow(theme, label, LayoutStore.chosen(prefs, tv.id).label, 17f, 60) {
                    startActivity(Intent(this, LayoutActivity::class.java).putExtra(LayoutActivity.EXTRA_TV_ID, tv.id))
                })
            }
        }
        val note = findViewById<TextView>(R.id.tv_switched_off)
        val text = LayoutStore.switchedOffNote(prefs)
        note.text = text
        note.visibility = if (text == null) View.GONE else View.VISIBLE
    }
}
