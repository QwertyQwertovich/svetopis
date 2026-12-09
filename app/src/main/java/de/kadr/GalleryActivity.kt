package de.kadr

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.location.Geocoder
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.format.DateUtils
import android.util.LruCache
import android.util.Size
import android.view.*
import android.widget.*
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

fun ExifInterface.ll(): DoubleArray? {
    val f = FloatArray(2)
    @Suppress("DEPRECATION")
    return if (getLatLong(f)) doubleArrayOf(f[0].toDouble(), f[1].toDouble()) else null
}

/** Exposure values from IFD0 of a DNG (ExifInterface looks for them only in the EXIF IFD). */
class DngInfo(val t: Double, val f: Double, val iso: Int, val focal: Double)

object DngRead {
    fun read(cr: android.content.ContentResolver, u: Uri): DngInfo? = runCatching {
        val d = cr.openInputStream(u)!!.use { s -> s.readNBytes(512 * 1024) }
        val b = java.nio.ByteBuffer.wrap(d).order(if (d[0] == 'I'.code.toByte()) java.nio.ByteOrder.LITTLE_ENDIAN else java.nio.ByteOrder.BIG_ENDIAN)
        val off = b.getInt(4); val n = b.getShort(off).toInt() and 0xFFFF
        var t = 0.0; var f = 0.0; var iso = 0; var fl = 0.0
        for (i in 0 until n) {
            val e = off + 2 + 12 * i
            val tag = b.getShort(e).toInt() and 0xFFFF; val type = b.getShort(e + 2).toInt()
            fun rat(): Double { val o = b.getInt(e + 8); if (o + 8 > d.size) return 0.0
                val num = b.getInt(o).toLong() and 0xFFFFFFFFL; val den = b.getInt(o + 4).toLong() and 0xFFFFFFFFL
                return if (den == 0L) 0.0 else num.toDouble() / den }
            when (tag) {
                33434 -> t = rat()
                33437 -> f = rat()
                37386 -> fl = rat()
                34855 -> iso = if (type == 3) b.getShort(e + 8).toInt() and 0xFFFF else b.getInt(e + 8)
            }
        }
        DngInfo(t, f, iso, fl)
    }.getOrNull()
}

/** One shot: a JPG, a DNG or both with the same base name. */
class ShotItem(val base: String, val date: Long) {
    var jpg: Uri? = null
    var dng: Uri? = null
    var jpgSize = 0L
    var dngSize = 0L
    val main: Uri get() = jpg ?: dng!!
    val all: List<Uri> get() = listOfNotNull(jpg, dng)
    val badge: String get() = when { jpg != null && dng != null -> "RAW+JPG"; dng != null -> "RAW"; else -> "JPG" }
}

object ShotRepo {
    fun load(ctx: Context): List<ShotItem> {
        val map = LinkedHashMap<String, ShotItem>()
        val uri = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        ctx.contentResolver.query(
            uri,
            arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.DATE_ADDED,
                MediaStore.Images.Media.DATE_TAKEN, MediaStore.Images.Media.SIZE),
            "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?", arrayOf(AppSettings.FOLDER + "%"),
            "${MediaStore.Images.Media.DATE_ADDED} DESC, ${MediaStore.Images.Media.DISPLAY_NAME} DESC"
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0); val name = c.getString(1) ?: continue
                val base = name.substringBeforeLast('.')
                val u = ContentUris.withAppendedId(uri, id)
                val taken = c.getLong(3).takeIf { it > 0 } ?: (c.getLong(2) * 1000)
                val it = map.getOrPut(base) { ShotItem(base, taken) }
                if (name.endsWith(".dng", true)) { it.dng = u; it.dngSize = c.getLong(4) } else { it.jpg = u; it.jpgSize = c.getLong(4) }
            }
        }
        return map.values.sortedByDescending { it.date }
    }

    fun thumb(ctx: Context, item: ShotItem, px: Int): Bitmap? {
        for (u in item.all) runCatching { return ctx.contentResolver.loadThumbnail(u, Size(px, px), null) }
        return null
    }
}

class GalleryActivity : Activity() {
    private val io = Executors.newFixedThreadPool(2)
    private val ui = Handler(Looper.getMainLooper())
    private val cache = object : LruCache<String, Bitmap>(28 * 1024 * 1024) {
        override fun sizeOf(k: String, v: Bitmap) = v.byteCount
    }
    private val places = HashMap<String, String>()
    private var items: List<ShotItem> = emptyList()
    private var rows: List<Any> = emptyList() // String header or IntArray of item indexes
    private lateinit var list: ListView
    private lateinit var title: TextView
    private lateinit var viewer: FrameLayout
    private lateinit var big: ImageView
    private lateinit var topInfo: TextView
    private lateinit var card: LinearLayout
    private lateinit var bar: LinearLayout
    private lateinit var verSwitch: LinearLayout
    private lateinit var makeJpgBtn: Chip
    private var cur = -1
    private var showRaw = false
    private var loadToken = 0

    private fun dpi(v: Float) = dp(v).roundToInt()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        root.setOnApplyWindowInsetsListener { v, ins -> v.setPadding(0, ins.systemWindowInsetTop, 0, ins.systemWindowInsetBottom); ins }

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dpi(10f), dpi(8f), dpi(10f), dpi(8f)) }
        top.addView(Chip(this, "←").apply { textSize = 18f; setOnClickListener { finish() } })
        title = TextView(this).apply { setTextColor(Color.WHITE); textSize = 20f; setPadding(dpi(14f), 0, 0, 0) }
        top.addView(title)
        col.addView(top)
        list = ListView(this).apply { divider = null; dividerHeight = 0; selector = android.graphics.drawable.ColorDrawable(0) }
        col.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(col)

        buildViewer(root)
        setContentView(root)
        reload()
    }

    override fun onDestroy() { super.onDestroy(); io.shutdownNow() }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { if (viewer.visibility == View.VISIBLE) closeViewer() else super.onBackPressed() }

    // ---------------- grid grouped by day ----------------

    private fun dayTitle(t: Long): String {
        val c = Calendar.getInstance().apply { timeInMillis = t }
        return when {
            DateUtils.isToday(t) -> "Сегодня"
            DateUtils.isToday(t + DateUtils.DAY_IN_MILLIS) -> "Вчера"
            else -> {
                val now = Calendar.getInstance()
                val pattern = if (c.get(Calendar.YEAR) == now.get(Calendar.YEAR)) "EEEE, d MMMM" else "d MMMM yyyy"
                SimpleDateFormat(pattern, Locale("ru")).format(Date(t)).replaceFirstChar { it.uppercase() }
            }
        }
    }

    private fun dayKey(t: Long) = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date(t))

    private fun reload() {
        items = ShotRepo.load(this)
        title.text = "Снимки · ${items.size}"
        val r = ArrayList<Any>()
        var i = 0
        while (i < items.size) {
            val key = dayKey(items[i].date)
            var j = i
            while (j < items.size && dayKey(items[j].date) == key) j++
            r += "${dayTitle(items[i].date)}|${j - i}"
            var k = i
            while (k < j) { r += IntArray(minOf(3, j - k)) { k + it }; k += 3 }
            i = j
        }
        rows = r
        list.adapter = Adapter()
        if (items.isEmpty()) Toast.makeText(this, "Пока нет снимков", Toast.LENGTH_SHORT).show()
    }

    private inner class Adapter : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(p: Int) = rows[p]
        override fun getItemId(p: Int) = p.toLong()
        override fun getViewTypeCount() = 2
        override fun getItemViewType(p: Int) = if (rows[p] is String) 0 else 1
        override fun isEnabled(p: Int) = false

        override fun getView(p: Int, convert: View?, parent: ViewGroup): View {
            val r = rows[p]
            if (r is String) {
                val (t, n) = r.split('|')
                val tv = (convert as? TextView) ?: TextView(this@GalleryActivity).apply {
                    setTextColor(Color.WHITE); textSize = 16f; typeface = Typeface.DEFAULT_BOLD
                    setPadding(dpi(12f), dpi(18f), dpi(12f), dpi(8f))
                }
                tv.text = android.text.SpannableStringBuilder(t).apply {
                    val s = length; append("   $n")
                    setSpan(android.text.style.ForegroundColorSpan(0xFF888888.toInt()), s, length, 0)
                    setSpan(android.text.style.RelativeSizeSpan(0.8f), s, length, 0)
                }
                return tv
            }
            val idx = r as IntArray
            val size = (parent.width - dpi(6f)) / 3
            val row = (convert as? LinearLayout) ?: LinearLayout(this@GalleryActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                for (k in 0 until 3) addView(tile(), LinearLayout.LayoutParams(size, size).apply { if (k > 0) leftMargin = dpi(3f); bottomMargin = dpi(3f) })
            }
            for (k in 0 until 3) {
                val cell = row.getChildAt(k) as FrameLayout
                if (k >= idx.size) { cell.visibility = View.INVISIBLE; continue }
                cell.visibility = View.VISIBLE
                bindTile(cell, idx[k])
            }
            return row
        }
    }

    private fun tile() = FrameLayout(this).apply {
        addView(ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(0xFF1C1C1C.toInt()) }, FrameLayout.LayoutParams(-1, -1))
        addView(TextView(context).apply {
            setTextColor(Color.BLACK); textSize = 10f; typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply { cornerRadius = dp(6f); setColor(0xDDFFC94A.toInt()) }
            setPadding(dpi(5f), dpi(1f), dpi(5f), dpi(1f))
        }, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply { setMargins(dpi(4f), 0, 0, dpi(4f)) })
    }

    private fun bindTile(cell: FrameLayout, i: Int) {
        val img = cell.getChildAt(0) as ImageView
        val badge = cell.getChildAt(1) as TextView
        val it = items[i]
        badge.text = it.badge
        img.tag = it.base
        cell.setOnClickListener { open(i) }
        val c = cache.get(it.base)
        if (c != null) img.setImageBitmap(c) else {
            img.setImageDrawable(null)
            io.execute {
                val bmp = ShotRepo.thumb(this, it, 320) ?: return@execute
                cache.put(it.base, bmp)
                ui.post { if (img.tag == it.base) img.setImageBitmap(bmp) }
            }
        }
    }

    // ---------------- viewer ----------------

    private fun buildViewer(root: FrameLayout) {
        viewer = FrameLayout(this).apply { setBackgroundColor(Color.BLACK); visibility = View.GONE; isClickable = true }
        big = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        viewer.addView(big, FrameLayout.LayoutParams(-1, -1))

        val topBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dpi(10f), dpi(8f), dpi(10f), dpi(8f))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xCC000000.toInt(), 0x00000000))
        }
        topBox.addView(Chip(this, "←").apply { textSize = 18f; setOnClickListener { closeViewer() } })
        topInfo = TextView(this).apply { setTextColor(Color.WHITE); textSize = 13f; setPadding(dpi(12f), 0, 0, 0) }
        topBox.addView(topInfo, LinearLayout.LayoutParams(0, -2, 1f))
        verSwitch = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply { cornerRadius = dp(18f); setColor(0xFF2A2A2A.toInt()) }
        }
        val jpgC = Chip(this, "JPG").apply { textSize = 13f }
        val rawC = Chip(this, "RAW").apply { textSize = 13f }
        jpgC.setOnClickListener { if (showRaw) { showRaw = false; jpgC.on = true; rawC.on = false; show(cur) } }
        rawC.setOnClickListener { if (!showRaw) { showRaw = true; jpgC.on = false; rawC.on = true; show(cur) } }
        jpgC.on = true
        verSwitch.addView(jpgC); verSwitch.addView(rawC)
        topBox.addView(verSwitch)
        viewer.addView(topBox, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0xF0000000.toInt(), 0xB0000000.toInt(), 0x00000000))
            setPadding(dpi(14f), dpi(28f), dpi(14f), dpi(12f))
        }
        card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        bottom.addView(card)
        bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(0, dpi(12f), 0, 0) }
        fun btn(t: String, f: () -> Unit) = Chip(this, t).apply {
            textSize = 13f; maxLines = 1; setPadding(dpi(6f), dpi(7f), dpi(6f), dpi(7f)); setOnClickListener { f() }
        }.also {
            bar.addView(it, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dpi(3f); rightMargin = dpi(3f) })
        }
        btn("Отправить") { shareMenu() }
        makeJpgBtn = btn("В JPG") { makeJpg() }
        btn("Открыть") { openExternal() }
        btn("Удалить") { delete() }
        bottom.addView(bar)
        viewer.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        val gd = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (abs(vx) > abs(vy) && abs(vx) > 600) { show(cur + if (vx < 0) 1 else -1); return true }
                if (vy > 1200 && abs(vy) > abs(vx)) { closeViewer(); return true }
                return false
            }
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                val v = if (bottom.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                bottom.visibility = v; topBox.visibility = v; return true
            }
        })
        big.setOnTouchListener { _, e -> gd.onTouchEvent(e) }
        root.addView(viewer, FrameLayout.LayoutParams(-1, -1))
    }

    private fun open(pos: Int) { viewer.visibility = View.VISIBLE; show(pos) }
    private fun closeViewer() { viewer.visibility = View.GONE; big.setImageDrawable(null) }

    private fun mb(b: Long) = if (b >= 1048576) "%.1f МБ".format(b / 1048576.0) else "${b / 1024} КБ"

    private fun show(pos: Int) {
        if (pos !in items.indices) return
        cur = pos
        val it = items[pos]
        val both = it.jpg != null && it.dng != null
        verSwitch.visibility = if (both) View.VISIBLE else View.GONE
        val raw = if (both) showRaw else it.jpg == null
        makeJpgBtn.visibility = if (it.jpg == null) View.VISIBLE else View.GONE
        val shown = if (raw) it.dng!! else it.jpg!!
        topInfo.text = "${pos + 1} / ${items.size}" + (if (both) "" else "  ·  ${it.badge}")
        cache.get(it.base)?.let { big.setImageBitmap(it) }
        card.removeAllViews()
        val token = ++loadToken
        val w = resources.displayMetrics.widthPixels * 3 / 2
        io.execute {
            val bmp = runCatching {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, shown)) { d, i, _ ->
                    d.setTargetSampleSize(maxOf(1, maxOf(i.size.width, i.size.height) / (w * 4 / 3)))
                    d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
            }.getOrNull() ?: ShotRepo.thumb(this, it, 1024)
            // a seekable descriptor lets ExifInterface read the TIFF structure of DNG files too
            val ex = runCatching { contentResolver.openFileDescriptor(it.jpg ?: it.dng!!, "r")!!.use { fd -> ExifInterface(fd.fileDescriptor) } }.getOrNull()
            ui.post {
                if (token != loadToken) return@post
                bmp?.let { b -> big.setImageBitmap(b) }
                fillCard(it, ex)
            }
            val ll = ex?.ll()
            if (ll != null) {
                val key = "%.4f,%.4f".format(Locale.US, ll[0], ll[1])
                val place = places[key] ?: runCatching {
                    @Suppress("DEPRECATION")
                    Geocoder(this, Locale("ru")).getFromLocation(ll[0], ll[1], 1)?.firstOrNull()?.let { a ->
                        listOfNotNull(
                            listOfNotNull(a.thoroughfare, a.subThoroughfare).joinToString(" ").ifBlank { null },
                            a.locality ?: a.subAdminArea, a.countryName
                        ).joinToString(", ")
                    }
                }.getOrNull()?.also { places[key] = it }
                if (place != null) ui.post { if (token == loadToken) fillCard(it, ex, place) }
            }
        }
    }

    /** DNGs carry only the real focal length; map this phone's lenses to 35 mm equivalents */
    private fun eqFocal(f: Double): Int = when {
        f <= 0 -> 0
        abs(f - 1.83) < 0.2 -> 18
        abs(f - 8.29) < 0.3 -> 35
        abs(f - 7.48) < 0.3 -> 85
        abs(f - 3.54) < 0.2 -> 24
        else -> (f * 4.2).roundToInt()
    }

    private fun cell(value: String, label: String) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
        addView(TextView(context).apply { text = value; setTextColor(Color.WHITE); textSize = 19f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER })
        addView(TextView(context).apply { text = label; setTextColor(0xFF9A9A9A.toInt()); textSize = 10.5f; gravity = Gravity.CENTER; letterSpacing = 0.05f })
    }

    private fun line(icon: String, text: CharSequence, onClick: (() -> Unit)? = null) = TextView(this).apply {
        this.text = "$icon   $text"; setTextColor(if (onClick != null) 0xFFFFD98A.toInt() else 0xFFE0E0E0.toInt()); textSize = 13.5f
        setPadding(0, dpi(5f), 0, 0)
        onClick?.let { f -> setOnClickListener { f() } }
    }

    private fun fillCard(it: ShotItem, e: ExifInterface?, place: String? = null) {
        card.removeAllViews()
        val grid = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply { cornerRadius = dp(14f); setColor(0x33FFFFFF) }
            setPadding(0, dpi(10f), 0, dpi(10f))
        }
        val dn = if (it.jpg == null) it.dng?.let { u -> DngRead.read(contentResolver, u) } else null
        val t = dn?.t ?: e?.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0) ?: 0.0
        val f = dn?.f ?: e?.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0.0) ?: 0.0
        val iso = dn?.iso ?: e?.getAttributeInt(ExifInterface.TAG_ISO_SPEED_RATINGS, 0) ?: 0
        val focal = dn?.focal ?: e?.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0.0) ?: 0.0
        val f35 = (e?.getAttributeInt(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0) ?: 0).takeIf { x -> x > 0 }
            ?: eqFocal(focal)
        val cells = listOf(
            (if (t > 0) Fmt3.shutter(t) else "—") to "ВЫДЕРЖКА",
            (if (f > 0) "ƒ/%.1f".format(f) else "—") to "ДИАФРАГМА",
            (if (iso > 0) "$iso" else "—") to "ISO",
            (if (f35 > 0) "$f35" else "—") to "ММ (ЭКВ.)"
        )
        for ((v, l) in cells) grid.addView(cell(v, l), LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(grid)

        val dt = SimpleDateFormat("d MMMM yyyy, HH:mm:ss", Locale("ru")).format(Date(it.date))
        card.addView(line("🗓", dt))
        val lens = when { f35 == 0 -> null; f35 < 25 -> "широкий модуль"; f35 < 50 -> "основной модуль"; else -> "телемодуль" }
        val res = e?.let { x ->
            val ww = x.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0); val hh = x.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0)
            if (ww > 0 && hh > 0) "%d×%d · %.1f Мп".format(ww, hh, ww * hh / 1e6) else null
        }
        listOfNotNull(lens, res).joinToString("  ·  ").takeIf { s -> s.isNotEmpty() }?.let { s -> card.addView(line("📷", s)) }
        val files = listOfNotNull(it.jpg?.let { _ -> "JPG ${mb(it.jpgSize)}" }, it.dng?.let { _ -> "RAW ${mb(it.dngSize)}" }).joinToString("  ·  ")
        card.addView(line("💾", files))
        val ll = e?.ll()
        if (ll != null) {
            val txt = (place ?: "%.5f, %.5f".format(Locale.US, ll[0], ll[1])) + "  ›"
            card.addView(line("📍", txt) {
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("geo:${ll[0]},${ll[1]}?q=${ll[0]},${ll[1]}")))
                }.onFailure { Toast.makeText(this, "Нет приложения карт", Toast.LENGTH_SHORT).show() }
            })
        } else card.addView(line("📍", "без геопозиции"))
    }

    // ---------------- actions ----------------

    private fun shareMenu() {
        val it = items.getOrNull(cur) ?: return
        val opts = ArrayList<Pair<String, () -> Unit>>()
        it.jpg?.let { u -> opts += "Фото (JPG, мессенджер может сжать)" to { send(listOf(u), "image/jpeg") } }
        it.jpg?.let { u -> opts += "Файлом: JPG (без сжатия)" to { send(listOf(u), "application/octet-stream") } }
        it.dng?.let { u -> opts += "Файлом: RAW (DNG)" to { send(listOf(u), "application/octet-stream") } }
        if (it.jpg != null && it.dng != null) opts += "Файлами: JPG + RAW" to { send(it.all, "application/octet-stream") }
        AlertDialog.Builder(this).setTitle("Поделиться")
            .setItems(opts.map { o -> o.first }.toTypedArray()) { _, w -> opts[w].second() }.show()
    }

    private fun send(uris: List<Uri>, mime: String) {
        val i = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
            else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        i.type = mime
        val clip = ClipData.newRawUri("", uris[0]); uris.drop(1).forEach { u -> clip.addItem(ClipData.Item(u)) }
        i.clipData = clip
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(i, "Отправить"))
    }

    private fun openExternal() {
        val it = items.getOrNull(cur) ?: return
        val u = if (it.jpg != null && it.dng != null && showRaw) it.dng!! else it.main
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
            .onFailure { Toast.makeText(this, "Нет приложения для этого файла", Toast.LENGTH_SHORT).show() }
    }

    /** Develop the DNG with the system raw decoder and save a JPG next to it. */
    private fun makeJpg() {
        val it = items.getOrNull(cur) ?: return
        val dng = it.dng ?: return
        val dlg = AlertDialog.Builder(this).setMessage("Проявляю RAW…").setCancelable(false).show()
        val q = AppSettings(this).jpegQuality
        val baseName = it.base
        io.execute {
            val r = runCatching {
                val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, dng)) { d, _, _ ->
                    d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
                val ex = contentResolver.openFileDescriptor(dng, "r")!!.use { fd -> ExifInterface(fd.fileDescriptor) }
                val cv = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, "${it.base}.jpg")
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, AppSettings.FOLDER)
                    put(MediaStore.Images.Media.DATE_TAKEN, it.date)
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), cv)!!
                contentResolver.openOutputStream(uri)!!.use { o -> bmp.compress(Bitmap.CompressFormat.JPEG, q, o) }
                // the decoder already rotated the pixels, so the JPG is stored upright
                val extra = HashMap<String, String>()
                DngRead.read(contentResolver, dng)?.let { d ->
                    if (d.t > 0) extra[ExifInterface.TAG_EXPOSURE_TIME] = "%.7f".format(Locale.US, d.t)
                    if (d.f > 0) extra[ExifInterface.TAG_F_NUMBER] = "%.2f".format(Locale.US, d.f)
                    if (d.iso > 0) extra[ExifInterface.TAG_ISO_SPEED_RATINGS] = d.iso.toString()
                    if (d.focal > 0) {
                        extra[ExifInterface.TAG_FOCAL_LENGTH] = "${(d.focal * 1000).roundToInt()}/1000"
                        extra[ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM] = eqFocal(d.focal).toString()
                    }
                }
                val stamp = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(it.date))
                extra[ExifInterface.TAG_DATETIME_ORIGINAL] = stamp; extra[ExifInterface.TAG_DATETIME] = stamp
                extra[ExifInterface.TAG_MAKE] = "nubia"; extra[ExifInterface.TAG_MODEL] = "NX725J"
                ExifTools.copy(ex, contentResolver, uri, ExifInterface.ORIENTATION_NORMAL, extra)
                cv.clear(); cv.put(MediaStore.Images.Media.IS_PENDING, 0)
                contentResolver.update(uri, cv, null, null)
                bmp.recycle()
            }
            ui.post {
                dlg.dismiss()
                r.onFailure { e -> Toast.makeText(this, "Не получилось: ${e.message}", Toast.LENGTH_LONG).show() }
                r.onSuccess {
                    Toast.makeText(this, "JPG сохранён рядом с RAW", Toast.LENGTH_SHORT).show()
                    cache.remove(baseName); reload()
                    show(items.indexOfFirst { x -> x.base == baseName }.coerceAtLeast(0))
                }
            }
        }
    }

    private fun delete() {
        val it = items.getOrNull(cur) ?: return
        val what = if (it.all.size > 1) "оба файла (JPG и RAW)" else "этот снимок"
        AlertDialog.Builder(this).setMessage("Удалить $what?")
            .setPositiveButton("Удалить") { _, _ ->
                try {
                    it.all.forEach { u -> contentResolver.delete(u, null, null) }
                    afterDelete()
                } catch (e: SecurityException) {
                    val req = MediaStore.createDeleteRequest(contentResolver, it.all)
                    startIntentSenderForResult(req.intentSender, 7, null, 0, 0, 0)
                }
            }.setNegativeButton("Отмена", null).show()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(rc: Int, res: Int, data: Intent?) { if (rc == 7 && res == RESULT_OK) afterDelete() }

    private fun afterDelete() {
        val keep = cur
        cache.evictAll(); reload()
        if (items.isEmpty()) closeViewer() else show(keep.coerceAtMost(items.size - 1))
    }
}
