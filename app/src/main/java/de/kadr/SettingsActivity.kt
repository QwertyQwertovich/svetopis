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
        store = ProfileStore(this)
        settings = AppSettings(this)
        val scroll = ScrollView(this).apply { setBackgroundColor(0xFF0E0E0E.toInt()) }
        scroll.setOnApplyWindowInsetsListener { v, ins -> v.setPadding(0, ins.systemWindowInsetTop, 0, ins.systemWindowInsetBottom); ins }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dpi(16f), dpi(8f), dpi(16f), dpi(28f)) }
        scroll.addView(col)

        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(Chip(this, "←").apply { textSize = 18f; setOnClickListener { finish() } })
        top.addView(TextView(this).apply { text = "Настройки"; setTextColor(Color.WHITE); textSize = 24f; setPadding(dpi(14f), 0, 0, 0) })
        col.addView(top)

        col.addView(header("Профили"))
        col.addView(note("Галочка — профиль показан на главном экране. Снятые галочки просто прячут профиль, он не удаляется. Стрелки меняют порядок."))
        profBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(profBox)
        col.addView(Chip(this, "＋ Новый профиль").apply {
            accent = 0xFF5CE07A.toInt(); on = true
            setOnClickListener { startActivity(Intent(this@SettingsActivity, ProfileEditorActivity::class.java).putExtra("index", -1)) }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(8f) })

        col.addView(header("JPEG"))
        val qLabel = TextView(this).apply { setTextColor(Color.WHITE); textSize = 15f }
        fun qText() { qLabel.text = "Качество сжатия: ${settings.jpegQuality}" + when {
            settings.jpegQuality >= 98 -> " (почти без потерь, большие файлы)"
            settings.jpegQuality >= 90 -> " (высокое)"
            settings.jpegQuality >= 80 -> " (среднее)"
            else -> " (маленькие файлы)"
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
        col.addView(sub("Шумоподавление"))
        col.addView(choice(listOf("Выкл", "Быстрое", "Сильное"), settings.noise) { settings.noise = it })
        col.addView(note("«Выкл» оставляет зерно, но сохраняет мелкие детали; «Сильное» даёт гладкую картинку и может замыливать текстуры."))
        col.addView(sub("Резкость"))
        col.addView(choice(listOf("Выкл", "Обычная", "Высокая"), settings.sharp) { settings.sharp = it })
        col.addView(sub("Максимальный размер файла JPG"))
        val sizes = listOf(0, 10, 5, 3, 2, 1)
        col.addView(choice(sizes.map { if (it == 0) "Без огранич." else "$it МБ" }, sizes.indexOf(settings.maxJpegMb).coerceAtLeast(0)) {
            settings.maxJpegMb = sizes[it]
        })
        col.addView(note("Если снимок больше лимита, он пересжимается: сначала снижается качество, потом при необходимости разрешение. EXIF и геометка сохраняются."))
        col.addView(note("Эти настройки влияют только на JPG. RAW всегда сохраняется без обработки, его размер (~24 МБ) уменьшить нельзя."))

        col.addView(header("RAW (DNG)"))
        col.addView(switch("Исправлять цвет Nubia", settings.fixRaw) { settings.fixRaw = it })
        col.addView(note("Прошивка записывает в DNG ошибочную калибровку (тег CameraCalibration1 = баланс белого), из-за чего ползунок температуры в Lightroom работает криво. С этой галочкой тег сразу пишется правильным — профиль «Nubia NX725J (fixed)» для новых снимков больше не нужен, но и не мешает."))

        col.addView(header("Прочее"))
        col.addView(switch("Звук затвора", settings.sound) { settings.sound = it })
        col.addView(switch("Сохранять геопозицию", settings.geo) {
            settings.geo = it
            if (it && checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                requestPermissions(arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION), 2)
        })
        col.addView(note("Координаты записываются в JPG и DNG; в галерее видно место съёмки."))

        col.addView(header("Обновления"))
        col.addView(note("Установлена версия ${Updater.currentVersion(this)}. Новые версии берутся из github.com/${Updater.REPO}."))
        col.addView(switch("Проверять при запуске", settings.autoUpdate) { settings.autoUpdate = it })
        col.addView(Chip(this, "Проверить обновления").apply { setOnClickListener { Updater.check(this@SettingsActivity, false) } },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(6f) })
        col.addView(note("Снимки сохраняются в память телефона: ${AppSettings.FOLDER} (видны в любой галерее). Галерея этого приложения — тап по миниатюре слева от кнопки спуска."))

        setContentView(scroll)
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
                text = p.name; setTextColor(Color.WHITE); textSize = 16f; isChecked = p.visible
                setOnCheckedChangeListener { v, on ->
                    if (!on && list.count { it.visible } <= 1) {
                        v.isChecked = true
                        Toast.makeText(this@SettingsActivity, "Хотя бы один профиль должен быть виден", Toast.LENGTH_SHORT).show()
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
