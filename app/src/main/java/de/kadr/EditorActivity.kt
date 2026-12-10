package de.kadr

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.*
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.*
import java.util.concurrent.Executors
import kotlin.math.*

/** Adjustment values, all in -1..1 except exposure (EV). */
class Adjust {
    var exposure = 0.0; var contrast = 0.0; var highlights = 0.0; var shadows = 0.0
    var whites = 0.0; var blacks = 0.0
    var temp = 0.0; var tint = 0.0; var saturation = 0.0; var vibrance = 0.0
    var vignette = 0.0
    var rotation = 0 // 0, 90, 180, 270
    var straighten = 0.0 // fine rotation, degrees
    var crop = RectF(0f, 0f, 1f, 1f) // normalised, in the rotated image

    fun isIdentityTone() = exposure == 0.0 && contrast == 0.0 && highlights == 0.0 && shadows == 0.0 &&
        whites == 0.0 && blacks == 0.0 && temp == 0.0 && tint == 0.0 && saturation == 0.0 && vibrance == 0.0 && vignette == 0.0
}

object Develop {
    private fun toLin(c: Double) = if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    private fun toSrgb(l: Double) = if (l <= 0.0031308) l * 12.92 else 1.055 * l.pow(1 / 2.4) - 0.055

    private fun tone(v0: Double, a: Adjust): Double {
        var v = v0
        // soft roll-off instead of hard clipping when exposure pushes past white
        if (v > 0.85) v = 0.85 + 0.15 * (1 - exp(-(v - 0.85) / 0.15))
        fun bump(c: Double, w: Double) = exp(-((v - c) / w).pow(2))
        v += a.shadows * 0.22 * bump(0.22, 0.2) + a.highlights * 0.22 * bump(0.78, 0.2)
        v += a.blacks * 0.1 * bump(0.03, 0.08) + a.whites * 0.1 * bump(0.97, 0.08)
        v -= a.contrast * 0.11 * sin(2 * PI * v.coerceIn(0.0, 1.0))
        return v.coerceIn(0.0, 1.0)
    }

    /** Three 256-entry LUTs (white balance + exposure + tone). */
    fun luts(a: Adjust): Array<IntArray> {
        val k = 2.0.pow(a.exposure)
        val gains = doubleArrayOf(k * (1 + 0.28 * a.temp) * (1 + 0.06 * a.tint), k * (1 - 0.14 * a.tint), k * (1 - 0.28 * a.temp) * (1 + 0.06 * a.tint))
        return Array(3) { ch -> IntArray(256) { i ->
            val l = toLin(i / 255.0) * gains[ch]
            (tone(toSrgb(min(l, 4.0)), a) * 255 + 0.5).toInt().coerceIn(0, 255)
        } }
    }

    /** Applies tone and colour to bmp in place (row by row to keep memory low). */
    fun apply(bmp: Bitmap, a: Adjust) {
        if (a.isIdentityTone()) return
        val (lr, lg, lb) = luts(a)
        val w = bmp.width; val h = bmp.height
        val row = IntArray(w)
        val sat = 1 + a.saturation
        val cx = w / 2.0; val cy = h / 2.0; val maxR2 = cx * cx + cy * cy
        for (y in 0 until h) {
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            val dy2 = (y - cy) * (y - cy)
            for (x in 0 until w) {
                val c = row[x]
                var r = lr[(c shr 16) and 255].toDouble(); var g = lg[(c shr 8) and 255].toDouble(); var b = lb[c and 255].toDouble()
                if (sat != 1.0 || a.vibrance != 0.0) {
                    val yv = 0.299 * r + 0.587 * g + 0.114 * b
                    val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
                    val f = sat * (1 + a.vibrance * (1 - (mx - mn) / 255.0))
                    r = yv + (r - yv) * f; g = yv + (g - yv) * f; b = yv + (b - yv) * f
                }
                if (a.vignette != 0.0) {
                    val d = ((x - cx) * (x - cx) + dy2) / maxR2
                    val m = 1 - a.vignette * 0.75 * d * d
                    r *= m; g *= m; b *= m
                }
                row[x] = (c and -0x1000000) or (r.toInt().coerceIn(0, 255) shl 16) or (g.toInt().coerceIn(0, 255) shl 8) or b.toInt().coerceIn(0, 255)
            }
            bmp.setPixels(row, 0, w, 0, y, w, 1)
        }
    }

    fun rotate(src: Bitmap, deg: Int): Bitmap {
        if (deg == 0) return src
        val m = Matrix().apply { postRotate(deg.toFloat()) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true).copy(Bitmap.Config.ARGB_8888, true)
    }

    /** Rotates by a small angle and scales up just enough that no empty corners show. */
    fun straighten(src: Bitmap, deg: Double): Bitmap {
        if (abs(deg) < 0.05) return src
        val w = src.width.toDouble(); val h = src.height.toDouble()
        val a = Math.toRadians(abs(deg))
        val s = max((w * cos(a) + h * sin(a)) / w, (w * sin(a) + h * cos(a)) / h)
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.translate((w / 2).toFloat(), (h / 2).toFloat())
        c.rotate(deg.toFloat()); c.scale(s.toFloat(), s.toFloat())
        c.translate((-w / 2).toFloat(), (-h / 2).toFloat())
        c.drawBitmap(src, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        return out
    }

    fun crop(src: Bitmap, r: RectF): Bitmap {
        if (r.left <= 0f && r.top <= 0f && r.right >= 1f && r.bottom >= 1f) return src
        val x = (r.left * src.width).roundToInt().coerceIn(0, src.width - 1)
        val y = (r.top * src.height).roundToInt().coerceIn(0, src.height - 1)
        val w = (r.width() * src.width).roundToInt().coerceIn(1, src.width - x)
        val h = (r.height() * src.height).roundToInt().coerceIn(1, src.height - y)
        return Bitmap.createBitmap(src, x, y, w, h).copy(Bitmap.Config.ARGB_8888, true)
    }
}

/** Crop frame drawn over a FIT_CENTER image. */
class CropView(ctx: Context) : View(ctx) {
    var imgW = 1; var imgH = 1
    var rect = RectF(0f, 0f, 1f, 1f)
    var editing = false; set(v) { field = v; invalidate() }
    var aspect = 0f // width/height in pixels, 0 = free
    var onChange: (() -> Unit)? = null
    private val dim = Paint().apply { color = 0x99000000.toInt() }
    private val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = ctx.dp(1.5f) }
    private val thirds = Paint().apply { color = 0x66FFFFFF; strokeWidth = ctx.dp(1f) }
    private val handle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFC94A.toInt(); strokeWidth = ctx.dp(4f); strokeCap = Paint.Cap.ROUND }

    fun disp(): RectF {
        val s = min(width.toFloat() / imgW, height.toFloat() / imgH)
        val w = imgW * s; val h = imgH * s
        return RectF((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
    }

    fun setAspectAndFit(a: Float) {
        aspect = a
        if (a <= 0f) { rect = RectF(0f, 0f, 1f, 1f) } else {
            val imgA = imgW.toFloat() / imgH
            rect = if (a > imgA) { val hh = imgA / a; RectF(0f, (1 - hh) / 2, 1f, (1 + hh) / 2) }
                   else { val ww = a / imgA; RectF((1 - ww) / 2, 0f, (1 + ww) / 2, 1f) }
        }
        invalidate(); onChange?.invoke()
    }

    override fun onDraw(c: Canvas) {
        val d = disp()
        val r = RectF(d.left + rect.left * d.width(), d.top + rect.top * d.height(), d.left + rect.right * d.width(), d.top + rect.bottom * d.height())
        c.drawRect(d.left, d.top, d.right, r.top, dim); c.drawRect(d.left, r.bottom, d.right, d.bottom, dim)
        c.drawRect(d.left, r.top, r.left, r.bottom, dim); c.drawRect(r.right, r.top, d.right, r.bottom, dim)
        if (!editing) return
        c.drawRect(r, frame)
        for (i in 1..2) {
            c.drawLine(r.left + r.width() * i / 3, r.top, r.left + r.width() * i / 3, r.bottom, thirds)
            c.drawLine(r.left, r.top + r.height() * i / 3, r.right, r.top + r.height() * i / 3, thirds)
        }
        val L = context.dp(18f)
        for ((x, y) in listOf(r.left to r.top, r.right to r.top, r.left to r.bottom, r.right to r.bottom)) {
            val sx = if (x == r.left) 1 else -1; val sy = if (y == r.top) 1 else -1
            c.drawLine(x, y, x + sx * L, y, handle); c.drawLine(x, y, x, y + sy * L, handle)
        }
    }

    private var mode = 0 // 0 none, 1 move, 2..5 corners
    private var lx = 0f; private var ly = 0f

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!editing) return false
        val d = disp()
        val nx = (e.x - d.left) / d.width(); val ny = (e.y - d.top) / d.height()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val tol = context.dp(30f) / d.width(); val tolY = context.dp(30f) / d.height()
                mode = when {
                    abs(nx - rect.left) < tol && abs(ny - rect.top) < tolY -> 2
                    abs(nx - rect.right) < tol && abs(ny - rect.top) < tolY -> 3
                    abs(nx - rect.left) < tol && abs(ny - rect.bottom) < tolY -> 4
                    abs(nx - rect.right) < tol && abs(ny - rect.bottom) < tolY -> 5
                    rect.contains(nx, ny) -> 1
                    else -> 0
                }
                lx = nx; ly = ny
            }
            MotionEvent.ACTION_MOVE -> {
                val r = RectF(rect)
                val minW = 0.08f
                when (mode) {
                    1 -> { val dx = (nx - lx).coerceIn(-r.left, 1 - r.right); val dy = (ny - ly).coerceIn(-r.top, 1 - r.bottom); r.offset(dx, dy) }
                    2 -> { r.left = nx.coerceIn(0f, r.right - minW); r.top = ny.coerceIn(0f, r.bottom - minW) }
                    3 -> { r.right = nx.coerceIn(r.left + minW, 1f); r.top = ny.coerceIn(0f, r.bottom - minW) }
                    4 -> { r.left = nx.coerceIn(0f, r.right - minW); r.bottom = ny.coerceIn(r.top + minW, 1f) }
                    5 -> { r.right = nx.coerceIn(r.left + minW, 1f); r.bottom = ny.coerceIn(r.top + minW, 1f) }
                }
                if (aspect > 0f && mode >= 2) {
                    // keep ratio: height follows width (in pixels)
                    val wantH = r.width() * imgW / aspect / imgH
                    if (mode == 2 || mode == 3) r.top = r.bottom - wantH else r.bottom = r.top + wantH
                    if (r.top < 0f || r.bottom > 1f) return true
                }
                rect = r; lx = nx; ly = ny
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { mode = 0; onChange?.invoke() }
        }
        return true
    }
}

class EditorActivity : Activity() {
    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var src: Uri
    private var isDng = false
    private var base = ""
    private var date = 0L
    private var preview: Bitmap? = null      // decoded, upright, small
    private var rotated: Bitmap? = null      // preview after rotation
    private val a = Adjust()
    private lateinit var img: ImageView
    private lateinit var cropView: CropView
    private lateinit var zoomBox: ZoomLayout
    private var straightLabel: TextView? = null
    private var straightSeek: SeekBar? = null
    private lateinit var panel: LinearLayout
    private var renderToken = 0
    private var rendering = false
    private var dirty = false
    private var showOriginal = false

    private fun dpi(v: Float) = dp(v).roundToInt()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setAppTaskName()
        src = Uri.parse(intent.getStringExtra("uri"))
        isDng = intent.getBooleanExtra("dng", false)
        base = intent.getStringExtra("base") ?: "KADR"
        date = intent.getLongExtra("date", System.currentTimeMillis())

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK) }
        root.setOnApplyWindowInsetsListener { v, ins -> v.setPadding(0, ins.systemWindowInsetTop, 0, ins.systemWindowInsetBottom); ins }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dpi(10f), dpi(6f), dpi(10f), dpi(6f)) }
        top.addView(Chip(this, getString(R.string.cancel)).apply { setOnClickListener { finish() } })
        top.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        top.addView(Chip(this, getString(R.string.ed_reset)).apply { setOnClickListener { resetAll() } }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dpi(6f) })
        top.addView(Chip(this, getString(R.string.ed_save)).apply { on = true; setOnClickListener { save() } })
        root.addView(top)

        val stage = FrameLayout(this)
        zoomBox = ZoomLayout(this)
        img = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        stage.addView(img, FrameLayout.LayoutParams(-1, -1))
        cropView = CropView(this).apply { onChange = { } }
        stage.addView(cropView, FrameLayout.LayoutParams(-1, -1))
        // press and hold the picture to compare with the original
        img.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { showOriginal = true; rotated?.let { img.setImageBitmap(it) } }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { showOriginal = false; requestRender() }
            }
            true
        }
        zoomBox.addView(stage, FrameLayout.LayoutParams(-1, -1))
        zoomBox.onRotate = { d -> if (cropView.editing) setStraighten(a.straighten + d) }
        root.addView(zoomBox, LinearLayout.LayoutParams(-1, 0, 1f))

        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(0, dpi(8f), 0, dpi(4f)) }
        val tabChips = ArrayList<Chip>()
        fun tab(t: String, f: () -> Unit) = Chip(this, t).also { c ->
            c.setOnClickListener { tabChips.forEach { it.on = it == c }; f() }
            tabChips += c
            tabs.addView(c, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dpi(4f); rightMargin = dpi(4f) })
        }
        tab(getString(R.string.ed_light)) { showLight() }.on = true
        tab(getString(R.string.ed_color)) { showColor() }
        tab(getString(R.string.ed_crop)) { showCrop() }
        root.addView(tabs)
        panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dpi(14f), 0, dpi(14f), dpi(8f)) }
        val ps = ScrollView(this).apply { addView(panel) }
        root.addView(ps, LinearLayout.LayoutParams(-1, dpi(250f)))
        setContentView(root)
        showLight()

        val load = AlertDialog.Builder(this).setMessage(getString(R.string.ed_loading)).setCancelable(false).show()
        io.execute {
            val bmp = runCatching { PhotoIO.decodeFull(this, src, 1600) }.getOrNull()
            ui.post {
                load.dismiss()
                if (bmp == null) { Toast.makeText(this, getString(R.string.ed_cant_open), Toast.LENGTH_LONG).show(); finish(); return@post }
                preview = bmp; applyRotation()
            }
        }
    }

    override fun onDestroy() { super.onDestroy(); io.shutdown() }

    private fun applyRotation() {
        val p = preview ?: return
        rotated = Develop.rotate(p, a.rotation)
        cropView.imgW = rotated!!.width; cropView.imgH = rotated!!.height
        cropView.rect = RectF(a.crop); cropView.invalidate()
        requestRender()
    }

    private fun requestRender() {
        dirty = true
        if (rendering) return
        val r = rotated ?: return
        rendering = true; dirty = false
        val snap = copyAdjust()
        val st = a.straighten
        io.execute {
            val out = Develop.straighten(r, st).let { b -> if (b === r) r.copy(Bitmap.Config.ARGB_8888, true) else b }
            Develop.apply(out, snap)
            ui.post {
                rendering = false
                if (!showOriginal) img.setImageBitmap(out)
                if (dirty) requestRender()
            }
        }
    }

    private fun copyAdjust() = Adjust().also { c ->
        c.exposure = a.exposure; c.contrast = a.contrast; c.highlights = a.highlights; c.shadows = a.shadows
        c.whites = a.whites; c.blacks = a.blacks; c.temp = a.temp; c.tint = a.tint
        c.saturation = a.saturation; c.vibrance = a.vibrance; c.vignette = a.vignette
    }

    private fun slider(label: String, get: () -> Double, set: (Double) -> Unit, scale: Double = 1.0, fmt: (Double) -> String = { "%+d".format((it * 100).roundToInt()) }) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dpi(6f), 0, 0) }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val name = TextView(this).apply { text = label; setTextColor(Color.WHITE); textSize = 14f }
        val value = TextView(this).apply { setTextColor(0xFFFFC94A.toInt()); textSize = 14f; gravity = Gravity.END }
        head.addView(name, LinearLayout.LayoutParams(0, -2, 1f)); head.addView(value)
        val sb = SeekBar(this).apply { max = 200; progress = (get() / scale * 100).roundToInt() + 100 }
        value.text = fmt(get())
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, u: Boolean) {
                if (!u) return
                val v = (p - 100) / 100.0 * scale
                set(v); value.text = fmt(v); requestRender()
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
        // double tap the label to reset
        name.setOnClickListener(object : View.OnClickListener {
            var last = 0L
            override fun onClick(v: View?) {
                val now = System.currentTimeMillis()
                if (now - last < 350) { set(0.0); sb.progress = 100; value.text = fmt(0.0); requestRender() }
                last = now
            }
        })
        row.addView(head); row.addView(sb)
        panel.addView(row)
    }

    private fun hint(t: String) = panel.addView(TextView(this).apply { text = t; setTextColor(0xFF888888.toInt()); textSize = 12f; setPadding(0, dpi(8f), 0, 0) })

    private fun showLight() {
        panel.removeAllViews(); cropView.editing = false; zoomBox.panAllowed = true
        slider(getString(R.string.ed_exposure), { a.exposure }, { a.exposure = it }, 2.0) { "%+.1f EV".format(it) }
        slider(getString(R.string.ed_contrast), { a.contrast }, { a.contrast = it })
        slider(getString(R.string.ed_highlights), { a.highlights }, { a.highlights = it })
        slider(getString(R.string.ed_shadows), { a.shadows }, { a.shadows = it })
        slider(getString(R.string.ed_whites), { a.whites }, { a.whites = it })
        slider(getString(R.string.ed_blacks), { a.blacks }, { a.blacks = it })
        slider(getString(R.string.ed_vignette), { a.vignette }, { a.vignette = it })
        hint(getString(R.string.ed_hint))
    }

    private fun showColor() {
        panel.removeAllViews(); cropView.editing = false; zoomBox.panAllowed = true
        slider(getString(R.string.ed_temp), { a.temp }, { a.temp = it })
        slider(getString(R.string.ed_tint), { a.tint }, { a.tint = it })
        slider(getString(R.string.ed_vibrance), { a.vibrance }, { a.vibrance = it })
        slider(getString(R.string.ed_saturation), { a.saturation }, { a.saturation = it })
        hint(getString(R.string.ed_hint))
    }

    private fun showCrop() {
        panel.removeAllViews(); cropView.editing = true; zoomBox.panAllowed = false
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val chips = ArrayList<Chip>()
        val r = rotated
        val orig = if (r != null) r.width.toFloat() / r.height else 4f / 3
        val opts = listOf(getString(R.string.ed_free) to 0f, getString(R.string.ed_original) to orig, "1:1" to 1f, "4:5" to 0.8f, "3:2" to 1.5f, "2:3" to 2f / 3, "16:9" to 16f / 9, "9:16" to 9f / 16)
        for ((t, v) in opts) {
            val c = Chip(this, t).apply { on = cropView.aspect == v }
            c.setOnClickListener { chips.forEach { it.on = it == c }; cropView.setAspectAndFit(v); a.crop = RectF(cropView.rect) }
            chips += c
            row.addView(c, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dpi(6f); topMargin = dpi(6f) })
        }
        panel.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(row) })
        val rot = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dpi(12f), 0, 0) }
        rot.addView(Chip(this, "⟲ 90°").apply { setOnClickListener { rotateBy(270) } }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dpi(6f) })
        rot.addView(Chip(this, "⟳ 90°").apply { setOnClickListener { rotateBy(90) } }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dpi(6f) })
        rot.addView(Chip(this, getString(R.string.ed_crop_reset)).apply { setOnClickListener { cropView.setAspectAndFit(0f); a.crop = RectF(0f, 0f, 1f, 1f); chips.forEachIndexed { i, c -> c.on = i == 0 } } })
        panel.addView(rot)
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dpi(12f), 0, 0) }
        head.addView(TextView(this).apply { text = getString(R.string.ed_straighten); setTextColor(Color.WHITE); textSize = 14f }, LinearLayout.LayoutParams(0, -2, 1f))
        straightLabel = TextView(this).apply { setTextColor(0xFFFFC94A.toInt()); textSize = 14f; text = "%+.1f°".format(a.straighten) }
        head.addView(straightLabel)
        panel.addView(head)
        straightSeek = SeekBar(this).apply {
            max = 900; progress = ((a.straighten + 45) * 10).roundToInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, u: Boolean) { if (u) setStraighten(p / 10.0 - 45) }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        panel.addView(straightSeek)
        cropView.onChange = { a.crop = RectF(cropView.rect) }
        hint(getString(R.string.ed_crop_hint))
    }

    private fun setStraighten(v: Double) {
        a.straighten = v.coerceIn(-45.0, 45.0)
        straightLabel?.text = "%+.1f°".format(a.straighten)
        straightSeek?.progress = ((a.straighten + 45) * 10).roundToInt()
        requestRender()
    }

    private fun rotateBy(d: Int) {
        a.rotation = (a.rotation + d) % 360
        a.crop = RectF(0f, 0f, 1f, 1f); cropView.aspect = 0f
        applyRotation()
    }

    private fun resetAll() {
        val rot = a.rotation
        a.exposure = 0.0; a.contrast = 0.0; a.highlights = 0.0; a.shadows = 0.0; a.whites = 0.0; a.blacks = 0.0
        a.temp = 0.0; a.tint = 0.0; a.saturation = 0.0; a.vibrance = 0.0; a.vignette = 0.0
        a.crop = RectF(0f, 0f, 1f, 1f); a.rotation = 0; a.straighten = 0.0
        zoomBox.reset()
        cropView.aspect = 0f
        if (rot != 0) applyRotation() else { cropView.rect = RectF(a.crop); cropView.invalidate(); requestRender() }
        showLight()
    }

    private fun uniqueName(): String {
        val names = HashSet<String>()
        contentResolver.query(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            arrayOf(MediaStore.Images.Media.DISPLAY_NAME), "${MediaStore.Images.Media.DISPLAY_NAME} LIKE ?", arrayOf("${base}_edit%"), null)?.use { c ->
            while (c.moveToNext()) names += c.getString(0)
        }
        var n = 1
        while (true) {
            val nm = if (n == 1) "${base}_edit" else "${base}_edit$n"
            if ("$nm.jpg" !in names) return nm
            n++
        }
    }

    private fun save() {
        val dlg = AlertDialog.Builder(this).setMessage(getString(R.string.ed_saving)).setCancelable(false).show()
        val snap = copyAdjust().also { it.rotation = a.rotation; it.crop = RectF(a.crop); it.straighten = a.straighten }
        io.execute {
            val r = runCatching {
                var full = PhotoIO.decodeFull(this, src)
                full = Develop.rotate(full, snap.rotation)
                full = Develop.straighten(full, snap.straighten)
                full = Develop.crop(full, snap.crop)
                Develop.apply(full, snap)
                val name = uniqueName()
                PhotoIO.saveJpeg(this, full, "$name.jpg", src, isDng, date)
                full.recycle()
                name
            }
            ui.post {
                dlg.dismiss()
                r.onSuccess { name ->
                    Toast.makeText(this, getString(R.string.ed_saved), Toast.LENGTH_SHORT).show()
                    setResult(RESULT_OK, Intent().putExtra("base", name)); finish()
                }.onFailure { e -> Toast.makeText(this, getString(R.string.error_fmt, e.message ?: "?"), Toast.LENGTH_LONG).show() }
            }
        }
    }
}
