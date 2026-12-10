package de.kadr

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.*
import kotlin.math.roundToInt

class ProfileEditorActivity : Activity() {
    private lateinit var store: ProfileStore
    private lateinit var list: MutableList<Profile>
    private var index = -1
    private lateinit var p: Profile
    private lateinit var curve: ProgramCurveView
    private lateinit var summary: TextView
    private lateinit var bounds: TextView

    private fun dpi(v: Float) = dp(v).roundToInt()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        store = ProfileStore(this)
        list = store.load()
        index = intent.getIntExtra("index", -1)
        p = if (index in list.indices) list[index].copyDeep()
            else Presets.all(this)[0].copy(name = getString(R.string.new_profile_fmt, list.size + 1)).copyDeep()

        val scroll = ScrollView(this).apply { setBackgroundColor(0xFF0E0E0E.toInt()) }
        scroll.setOnApplyWindowInsetsListener { v, ins -> v.setPadding(0, ins.systemWindowInsetTop, 0, ins.systemWindowInsetBottom); ins }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dpi(14f), dpi(10f), dpi(14f), dpi(24f)) }
        scroll.addView(col)

        val name = EditText(this).apply {
            setText(p.displayName(this@ProfileEditorActivity)); setTextColor(Color.WHITE); textSize = 22f; inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(); hint = getString(R.string.name_hint)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun afterTextChanged(s: android.text.Editable?) {
                    val t = s.toString().ifBlank { getString(R.string.profile_default) }
                    if (t != p.displayName(this@ProfileEditorActivity)) { p.name = t; p.preset = null }
                }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        col.addView(name)

        col.addView(header(getString(R.string.pe_program)))
        col.addView(note(getString(R.string.pe_program_hint)))
        curve = ProgramCurveView(this)
        curve.points = p.points
        intent.getDoubleArrayExtra("limits")?.let { curve.limits = it }
        curve.onChange = { refreshSummary() }
        col.addView(curve, LinearLayout.LayoutParams(-1, dpi(320f)))
        bounds = TextView(this).apply { setTextColor(0xFFFFC94A.toInt()); textSize = 14f; setPadding(0, dpi(6f), 0, 0) }
        col.addView(bounds)
        summary = TextView(this).apply { setTextColor(0xFFBBBBBB.toInt()); textSize = 13f; setPadding(0, dpi(4f), 0, 0) }
        col.addView(summary)

        col.addView(note(getString(R.string.pe_templates)))
        val presetRow = flow()
        for (pr in Presets.all(this)) presetRow.addView(chip(pr.name) {
            p.points = pr.points.toMutableList(); curve.points = p.points; refreshSummary()
        })
        presetRow.addView(chip(getString(R.string.pe_shutter_prio)) {
            val a = p.points.first(); val z = p.points.last()
            p.points = mutableListOf(a, PPoint(a.t, z.iso), z); curve.points = p.points; refreshSummary()
        })
        presetRow.addView(chip(getString(R.string.pe_iso_prio)) {
            val a = p.points.first(); val z = p.points.last()
            p.points = mutableListOf(a, PPoint(z.t, a.iso), z); curve.points = p.points; refreshSummary()
        })
        col.addView(presetRow)

        col.addView(header(getString(R.string.pe_ev)))
        val evLabel = TextView(this).apply { setTextColor(Color.WHITE); textSize = 15f }
        val evSeek = SeekBar(this).apply {
            max = 18; progress = (p.ev * 3).roundToInt() + 9
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, v: Int, u: Boolean) { p.ev = (v - 9) / 3.0; evLabel.text = "EV " + Fmt3.ev(p.ev) }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        evLabel.text = "EV " + Fmt3.ev(p.ev)
        col.addView(evLabel); col.addView(evSeek)

        col.addView(header(getString(R.string.pe_metering)))
        col.addView(choice(Metering.values().map { it.label(this) }, p.metering.ordinal) { p.metering = Metering.values()[it] })
        col.addView(header(getString(R.string.pe_wb)))
        col.addView(choice(Wb.values().map { it.label(this) }, p.wb.ordinal) { p.wb = Wb.values()[it] })
        col.addView(header(getString(R.string.pe_format)))
        col.addView(choice(listOf(getString(R.string.pe_keep)) + Fmt.values().map { it.label }, (p.format?.ordinal ?: -1) + 1) {
            p.format = if (it == 0) null else Fmt.values()[it - 1]
        })

        col.addView(header(getString(R.string.pe_burst)))
        col.addView(note(getString(R.string.pe_burst_hint)))
        col.addView(choice(listOf("1", "3", "5", "10"), listOf(1, 3, 5, 10).indexOf(p.burst).coerceAtLeast(0)) {
            p.burst = listOf(1, 3, 5, 10)[it]
        })

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dpi(22f), 0, 0) }
        actions.addView(chip(getString(R.string.save), true) { save() }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dpi(6f) })
        actions.addView(chip(getString(R.string.cancel)) { finish() }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dpi(6f) })
        if (index in list.indices) {
            actions.addView(chip(getString(R.string.copy)) {
                list.add(p.copyDeep().also { it.name = it.name + " 2" }); store.save(list); store.selected = list.size - 1; finish()
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dpi(6f) })
            actions.addView(chip(getString(R.string.delete)) {
                if (list.size <= 1) return@chip
                AlertDialog.Builder(this).setMessage(getString(R.string.delete_profile_q, p.displayName(this)))
                    .setPositiveButton(getString(R.string.delete)) { _, _ ->
                        list.removeAt(index); store.save(list); store.selected = 0; finish()
                    }.setNegativeButton(getString(R.string.no), null).show()
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        col.addView(actions)
        setContentView(scroll)
        refreshSummary()
    }

    private fun save() {
        Program.normalize(p.points)
        if (index in list.indices) list[index] = p else { list.add(p); store.selected = list.size - 1 }
        store.save(list)
        finish()
    }

    private fun refreshSummary() {
        val pts = p.points
        val a = pts.first(); val z = pts.last()
        bounds.text = getString(R.string.pe_bounds, Fmt3.shutter(a.t), Fmt3.shutter(z.t), Fmt3.iso(a.iso), Fmt3.iso(z.iso))
        summary.text = buildString {
            for (i in 0 until pts.size - 1) {
                val s = pts[i]; val e = pts[i + 1]
                val dt = kotlin.math.log2(e.t / s.t); val di = kotlin.math.log2(e.iso / s.iso)
                val what = when {
                    dt < 0.05 && di < 0.05 -> "—"
                    di < 0.05 -> getString(R.string.seg_shutter)
                    dt < 0.05 -> getString(R.string.seg_iso)
                    else -> getString(R.string.seg_both, (dt / (dt + di) * 100).roundToInt())
                }
                append("${i + 1}. ${Fmt3.shutter(s.t)}·${Fmt3.iso(s.iso)} → ${Fmt3.shutter(e.t)}·${Fmt3.iso(e.iso)}: $what\n")
            }
        }.trimEnd()
    }

    private fun header(t: String) = TextView(this).apply {
        text = t; setTextColor(Color.WHITE); textSize = 17f; setPadding(0, dpi(18f), 0, dpi(4f))
        typeface = android.graphics.Typeface.DEFAULT_BOLD
    }

    private fun note(t: String) = TextView(this).apply {
        text = t; setTextColor(0xFF999999.toInt()); textSize = 13f; setPadding(0, dpi(2f), 0, dpi(6f))
    }

    private fun flow(): LinearLayout {
        // simple wrapping row made of stacked horizontal scrolls
        return LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also { it.tag = "flow" }
    }

    private fun chip(t: String, accent: Boolean = false, onClick: () -> Unit) = Chip(this, t).apply {
        on = accent
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(5f) }
    }

    private fun choice(items: List<String>, sel: Int, onPick: (Int) -> Unit): View {
        val hs = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val chips = ArrayList<Chip>()
        items.forEachIndexed { i, s ->
            val c = Chip(this, s).apply { on = i == sel }
            c.setOnClickListener { chips.forEachIndexed { j, cc -> cc.on = j == i }; onPick(i) }
            chips += c
            row.addView(c, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dpi(6f) })
        }
        hs.addView(row)
        return hs
    }
}
