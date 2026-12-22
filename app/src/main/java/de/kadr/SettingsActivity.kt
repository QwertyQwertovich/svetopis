package de.kadr

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.*
import kotlin.math.roundToInt

class SettingsActivity : Activity() {
    private lateinit var store: ProfileStore
    private lateinit var settings: AppSettings
    private lateinit var list: MutableList<Profile>
    private lateinit var profBox: LinearLayout

    private fun dpi(v: Float) = dp(v).roundToInt()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setAppTaskName()
        store = ProfileStore(this)
        settings = AppSettings(this)
        val scroll = ScrollView(this).apply { setBackgroundColor(0xFF0E0E0E.toInt()) }
        scroll.setOnApplyWindowInsetsListener { v, ins -> v.setPadding(0, ins.systemWindowInsetTop, 0, ins.systemWindowInsetBottom); ins }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dpi(16f), dpi(8f), dpi(16f), dpi(28f)) }
        scroll.addView(col)

        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(Chip(this, "←").apply { textSize = 18f; setOnClickListener { finish() } })
        top.addView(TextView(this).apply { text = getString(R.string.settings); setTextColor(Color.WHITE); textSize = 24f; setPadding(dpi(14f), 0, 0, 0) })
        col.addView(top)

        col.addView(header(getString(R.string.s_profiles)))
        col.addView(note(getString(R.string.s_profiles_hint)))
        profBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(profBox)
        col.addView(Chip(this, getString(R.string.s_new_profile)).apply {
            accent = 0xFF5CE07A.toInt(); on = true
            setOnClickListener { startActivity(Intent(this@SettingsActivity, ProfileEditorActivity::class.java).putExtra("index", -1)) }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(8f) })

        col.addView(header("JPEG"))
        val qLabel = TextView(this).apply { setTextColor(Color.WHITE); textSize = 15f }
        fun qText() { qLabel.text = getString(R.string.s_quality_fmt, settings.jpegQuality) + when {
            settings.jpegQuality >= 98 -> getString(R.string.q_lossless)
            settings.jpegQuality >= 90 -> getString(R.string.q_high)
            settings.jpegQuality >= 80 -> getString(R.string.q_mid)
            else -> getString(R.string.q_small)
        } }
        qText()
        col.addView(qLabel)
        col.addView(SeekBar(this).apply {
            max = 30; progress = settings.jpegQuality - 70
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, v: Int, u: Boolean) { settings.jpegQuality = 70 + v; qText() }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        })
        col.addView(sub(getString(R.string.s_nr)))
        col.addView(choice(listOf(getString(R.string.off), getString(R.string.nr_fast), getString(R.string.nr_strong)), settings.noise) { settings.noise = it })
        col.addView(note(getString(R.string.s_nr_hint)))
        col.addView(sub(getString(R.string.s_sharp)))
        col.addView(choice(listOf(getString(R.string.off), getString(R.string.sharp_normal), getString(R.string.sharp_high)), settings.sharp) { settings.sharp = it })
        col.addView(sub(getString(R.string.s_maxsize)))
        val sizes = listOf(0, 10, 5, 3, 2, 1)
        col.addView(choice(sizes.map { if (it == 0) getString(R.string.no_limit) else getString(R.string.mb_int, it) }, sizes.indexOf(settings.maxJpegMb).coerceAtLeast(0)) {
            settings.maxJpegMb = sizes[it]
        })
        col.addView(note(getString(R.string.s_maxsize_hint)))
        col.addView(note(getString(R.string.s_jpg_only_hint)))

        col.addView(header("RAW (DNG)"))
        col.addView(switch(getString(R.string.s_fixraw), settings.fixRaw) { settings.fixRaw = it })
        col.addView(note(getString(R.string.s_fixraw_hint)))

        col.addView(header(getString(R.string.s_video)))
        col.addView(choice(listOf(getString(R.string.vq_4k), getString(R.string.vq_1080_60), getString(R.string.vq_1080_30)), settings.videoQuality) { settings.videoQuality = it })
        col.addView(note(getString(R.string.s_video_hint)))

        col.addView(header(getString(R.string.s_author)))
        col.addView(EditText(this).apply {
            setText(settings.author); hint = getString(R.string.author_hint); setTextColor(Color.WHITE); setHintTextColor(0xFF777777.toInt())
            setSingleLine(); textSize = 16f
            addTextChangedListener(object : android.text.TextWatcher {
                override fun afterTextChanged(e: android.text.Editable?) { settings.author = e.toString() }
                override fun beforeTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
                override fun onTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
            })
        })
        col.addView(note(getString(R.string.s_author_hint)))
        col.addView(switch(getString(R.string.s_watermark), settings.watermark) { settings.watermark = it })
        col.addView(note(getString(R.string.s_watermark_hint)))

        col.addView(header(getString(R.string.s_other)))
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            col.addView(sub(getString(R.string.s_language)))
            val tags = listOf("", "en", "ru", "uk", "de", "fr", "es", "it", "pt", "pl", "tr", "zh", "ja")
            val names = listOf(getString(R.string.lang_system), "English", "Русский", "Українська", "Deutsch", "Français", "Español",
                "Italiano", "Português", "Polski", "Türkçe", "中文", "日本語")
            val lm = getSystemService(android.app.LocaleManager::class.java)
            val cur = lm.applicationLocales.toLanguageTags().substringBefore('-')
            col.addView(choice(names, tags.indexOf(cur).coerceAtLeast(0)) { i ->
                lm.applicationLocales = if (i == 0) android.os.LocaleList.getEmptyLocaleList() else android.os.LocaleList.forLanguageTags(tags[i])
            })
        }
        col.addView(switch(getString(R.string.s_sound), settings.sound) { settings.sound = it })
        col.addView(switch(getString(R.string.s_geo), settings.geo) {
            settings.geo = it
            if (it && checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                requestPermissions(arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION), 2)
        })
        col.addView(note(getString(R.string.s_geo_hint)))

        col.addView(header(getString(R.string.s_updates)))
        col.addView(note(getString(R.string.s_updates_hint, Updater.currentVersion(this), Updater.REPO)))
        col.addView(switch(getString(R.string.s_autoupdate), settings.autoUpdate) { settings.autoUpdate = it })
        col.addView(Chip(this, getString(R.string.s_check)).apply { setOnClickListener { Updater.check(this@SettingsActivity, false) } },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(6f) })
        col.addView(note(getString(R.string.s_folder_hint, AppSettings.FOLDER)))

        col.addView(header(getString(R.string.s_about)))
        col.addView(TextView(this).apply {
            text = getString(R.string.about_text, Updater.currentVersion(this@SettingsActivity))
            setTextColor(Color.WHITE); textSize = 15f; setPadding(0, dpi(4f), 0, dpi(6f))
        })
        col.addView(Chip(this, "github.com/${Updater.REPO}").apply {
            setOnClickListener { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://github.com/${Updater.REPO}"))) }
        }, LinearLayout.LayoutParams(-1, -2))

        col.addView(Chip(this, getString(R.string.cam_info)).apply { setOnClickListener { showCameraInfo() } },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(6f) })

        setContentView(scroll)
    }

    /** what this phone's lenses give to apps: plain text to send along with a bug report */
    private fun showCameraInfo() {
        val cam = CameraController(this)
        val text = runCatching { cam.describe() }.getOrElse { it.toString() }
        cam.release()
        val tv = TextView(this).apply {
            this.text = text; textSize = 12f; typeface = android.graphics.Typeface.MONOSPACE; setTextIsSelectable(true)
            setPadding(dpi(20f), dpi(10f), dpi(20f), 0)
        }
        android.app.AlertDialog.Builder(this).setTitle(getString(R.string.cam_info))
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton(getString(R.string.copy)) { _, _ ->
                getSystemService(android.content.ClipboardManager::class.java)
                    .setPrimaryClip(android.content.ClipData.newPlainText("camera", text))
            }.setNegativeButton("OK", null).show()
    }

    override fun onResume() {
        super.onResume()
        list = store.load()
        buildProfiles()
    }

    private fun buildProfiles() {
        profBox.removeAllViews()
        list.forEachIndexed { i, p ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dpi(4f), 0, dpi(4f))
            }
            val cb = CheckBox(this).apply {
                text = p.displayName(this@SettingsActivity); setTextColor(Color.WHITE); textSize = 16f; isChecked = p.visible
                setOnCheckedChangeListener { v, on ->
                    if (!on && list.count { it.visible } <= 1) {
                        v.isChecked = true
                        Toast.makeText(this@SettingsActivity, getString(R.string.one_visible), Toast.LENGTH_SHORT).show()
                        return@setOnCheckedChangeListener
                    }
                    p.visible = on; save()
                }
            }
            row.addView(cb, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(small("↑") { if (i > 0) { list.add(i - 1, list.removeAt(i)); fixSel(i, i - 1); save(); buildProfiles() } })
            row.addView(small("↓") { if (i < list.size - 1) { list.add(i + 1, list.removeAt(i)); fixSel(i, i + 1); save(); buildProfiles() } })
            row.addView(small("✎") {
                startActivity(Intent(this, ProfileEditorActivity::class.java).putExtra("index", i))
            })
            profBox.addView(row)
        }
    }

    private fun fixSel(from: Int, to: Int) {
        val sel = store.selected
        store.selected = when (sel) { from -> to; to -> from; else -> sel }
    }

    private fun save() {
        store.save(list)
        if (!list[store.selected.coerceIn(0, list.size - 1)].visible)
            store.selected = list.indexOfFirst { it.visible }.coerceAtLeast(0)
    }

    private fun small(t: String, onClick: () -> Unit) = Chip(this, t).apply {
        textSize = 15f; setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dpi(6f) }
    }

    private fun header(t: String) = TextView(this).apply {
        text = t; setTextColor(0xFFFFC94A.toInt()); textSize = 18f; setPadding(0, dpi(22f), 0, dpi(4f))
        typeface = android.graphics.Typeface.DEFAULT_BOLD
    }
    private fun sub(t: String) = TextView(this).apply { text = t; setTextColor(Color.WHITE); textSize = 15f; setPadding(0, dpi(10f), 0, dpi(4f)) }
    private fun note(t: String) = TextView(this).apply { text = t; setTextColor(0xFF999999.toInt()); textSize = 13f; setPadding(0, dpi(4f), 0, dpi(4f)) }

    private fun switch(t: String, v: Boolean, onSet: (Boolean) -> Unit) = Switch(this).apply {
        text = t; setTextColor(Color.WHITE); textSize = 16f; isChecked = v
        setPadding(0, dpi(6f), 0, dpi(6f))
        setOnCheckedChangeListener { _, on -> onSet(on) }
    }

    private fun choice(items: List<String>, sel: Int, onPick: (Int) -> Unit): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val chips = ArrayList<Chip>()
        items.forEachIndexed { i, s ->
            val c = Chip(this, s).apply { on = i == sel }
            c.setOnClickListener { chips.forEachIndexed { j, cc -> cc.on = j == i }; onPick(i) }
            chips += c
            row.addView(c, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dpi(6f) })
        }
        return HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(row) }
    }
}
