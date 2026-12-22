package de.kadr

import android.content.Context
import android.graphics.*
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

fun Context.dp(v: Float) = v * resources.displayMetrics.density

/** Grid, level and focus marker over the preview. */
class OverlayView(ctx: Context) : View(ctx) {
    var grid = true; set(v) { field = v; invalidate() }
    var level = true; set(v) { field = v; invalidate() }
    var roll = 0f; set(v) { field = v; if (level) invalidate() }
    var pitch = 0f
    private var focusX = -1f; private var focusY = -1f
    var focusColor = Color.WHITE; set(v) { field = v; invalidate() }
    private var focusAt = 0L
    var spotMode = false
    var uiRotation = 0; set(v) { field = v; invalidate() }
    private var flashUntil = 0L
    /** a shot is being taken or saved: spinning ring in the middle, optional text inside (stack progress) */
    private var busy = false
    private var busyText: String? = null
    private var busySince = 0L
    /** 0..1 fills the ring instead of spinning it, with the percent inside when there is no other text; -1 spins */
    var busyProgress: () -> Float = { -1f }
    fun setBusy(on: Boolean, text: String?) {
        if (on && !busy) busySince = System.currentTimeMillis()
        if (on != busy || text != busyText) { busy = on; busyText = text; invalidate() }
    }
    private val ringBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66000000 }
    private val ringTrack = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0x44FFFFFF }
    private val ringArc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0xFFFFC94A.toInt(); strokeCap = Paint.Cap.ROUND }
    private val ringText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textAlign = Paint.Align.CENTER; typeface = android.graphics.Typeface.DEFAULT_BOLD }
    private val ringRect = RectF()

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x66FFFFFF; strokeWidth = ctx.dp(1f)
    }
    private val levelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = ctx.dp(2f); strokeCap = Paint.Cap.ROUND }
    private val focusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = ctx.dp(2f) }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = ctx.dp(13f); setShadowLayer(4f, 0f, 0f, Color.BLACK)
        textAlign = Paint.Align.CENTER
    }

    fun showFocus(x: Float, y: Float) { focusX = x; focusY = y; focusAt = System.currentTimeMillis(); focusColor = Color.WHITE; invalidate() }
    fun hideFocus() { focusX = -1f; invalidate() }
    fun flash() { flashUntil = System.currentTimeMillis() + 120; invalidate(); postInvalidateDelayed(130) }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        drawContent(c, w, h)
        if (busy) {
            val cx = w / 2; val cy = h / 2; val r = context.dp(30f)
            val sw = context.dp(4f)
            ringTrack.strokeWidth = sw; ringArc.strokeWidth = sw
            c.drawCircle(cx, cy, r + sw, ringBg)
            c.drawCircle(cx, cy, r, ringTrack)
            ringRect.set(cx - r, cy - r, cx + r, cy + r)
            val done = busyProgress()
            if (done >= 0f) c.drawArc(ringRect, -90f, done * 360f, false, ringArc)
            else {
                val t = (System.currentTimeMillis() - busySince) % 1100 / 1100f
                c.drawArc(ringRect, t * 360f - 90f, 100f, false, ringArc)
            }
            (busyText ?: if (done >= 0f) "${(done * 100).toInt()}%" else null)?.let { s ->
                ringText.textSize = context.dp(if (s.length > 4) 13f else 15f)
                c.save(); c.rotate(-uiRotation.toFloat(), cx, cy)
                c.drawText(s, cx, cy - (ringText.descent() + ringText.ascent()) / 2, ringText)
                c.restore()
            }
            postInvalidateOnAnimation()
        }
    }

    private fun drawContent(c: Canvas, w: Float, h: Float) {
        if (grid) {
            for (i in 1..2) {
                c.drawLine(w * i / 3, 0f, w * i / 3, h, gridPaint)
                c.drawLine(0f, h * i / 3, w, h * i / 3, gridPaint)
            }
        }
        if (level) {
            // deviation from the nearest multiple of 90°
            var dev = roll
            while (dev > 45) dev -= 90f
            while (dev < -45) dev += 90f
            val ok = abs(dev) < 1f
            levelPaint.color = if (ok) 0xFF5CE07A.toInt() else 0xEEFFFFFF.toInt()
            val cx = w / 2; val cy = h / 2
            val land = uiRotation == 90 || uiRotation == 270
            val len = (if (land) h else w) * 0.22f
            // in landscape the whole level turns with the phone, so it follows the real horizon
            c.save(); c.rotate(-uiRotation.toFloat(), cx, cy)
            c.save()
            c.rotate(-dev, cx, cy)
            c.drawLine(cx - len, cy, cx - len * 0.25f, cy, levelPaint)
            c.drawLine(cx + len * 0.25f, cy, cx + len, cy, levelPaint)
            c.restore()
            // fixed reference ticks
            levelPaint.color = 0x88FFFFFF.toInt()
            c.drawLine(cx - len * 1.15f, cy, cx - len * 1.05f, cy, levelPaint)
            c.drawLine(cx + len * 1.05f, cy, cx + len * 1.15f, cy, levelPaint)
            // flat-lay indicator: pitch close to ±90 means the phone lies flat
            if (abs(abs(pitch) - 90f) < 20f) {
                val off = (abs(pitch) - 90f)
                levelPaint.color = if (abs(off) < 1f) 0xFF5CE07A.toInt() else 0xEEFFFFFF.toInt()
                focusPaint.color = levelPaint.color
                c.drawCircle(cx, cy, context.dp(10f), focusPaint)
            }
            if (!ok) c.drawText("%.1f°".format(dev), cx, cy - context.dp(14f), textPaint)
            c.restore()
        }
        if (focusX >= 0) {
            val age = System.currentTimeMillis() - focusAt
            val s = context.dp(if (spotMode) 26f else 36f) * (if (age < 200) 1.3f - age / 666f else 1f)
            focusPaint.color = focusColor
            c.drawRect(focusX - s, focusY - s, focusX + s, focusY + s, focusPaint)
            if (spotMode) c.drawCircle(focusX, focusY, context.dp(4f), focusPaint)
            if (age < 200) postInvalidateDelayed(16)
        }
        if (System.currentTimeMillis() < flashUntil) c.drawColor(0x99000000.toInt())
    }
}

/** RGB + luminance histogram. */
class HistogramView(ctx: Context) : View(ctx) {
    val r = IntArray(64); val g = IntArray(64); val b = IntArray(64); val l = IntArray(64)
    private val path = Path()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x88FFFFFF.toInt(); style = Paint.Style.FILL }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = ctx.dp(1.2f) }
    private val bg = Paint().apply { color = 0x88000000.toInt() }
    private val clip = Paint().apply { color = 0xFFFF4040.toInt() }
    var clipHigh = false; var clipLow = false

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        c.drawRoundRect(0f, 0f, w, h, context.dp(6f), context.dp(6f), bg)
        var mx = 1
        for (i in 1 until 63) mx = maxOf(mx, l[i], r[i], g[i], b[i])
        fun draw(a: IntArray, p: Paint, filled: Boolean) {
            path.reset(); path.moveTo(0f, h)
            for (i in 0 until 64) {
                val y = h - (minOf(a[i], mx).toFloat() / mx) * (h - 4)
                path.lineTo(w * i / 63f, y)
            }
            path.lineTo(w, h)
            if (filled) { path.close(); c.drawPath(path, p) } else c.drawPath(path, p)
        }
        draw(l, fill, true)
        line.color = 0xCCFF5050.toInt(); draw(r, line, false)
        line.color = 0xCC50FF50.toInt(); draw(g, line, false)
        line.color = 0xCC6090FF.toInt(); draw(b, line, false)
        val cw = context.dp(4f)
        if (clipHigh) c.drawRect(w - cw, 0f, w, h, clip)
        if (clipLow) c.drawRect(0f, 0f, cw, h, clip)
    }
}

/**
 * Editor of the exposure program line. X = shutter (log), Y = ISO (log).
 * Drag points, tap free space to add, long-press a point to delete.
 */
class ProgramCurveView(ctx: Context) : View(ctx) {
    var points: MutableList<PPoint> = mutableListOf(); set(v) { field = v; invalidate() }
    var limits = doubleArrayOf(1 / 8000.0, 30.0, 100.0, 6400.0) // tMin tMax isoMin isoMax of current module (shaded)
    var hard = doubleArrayOf(1 / 16000.0, 30.0, 50.0, 25600.0)  // the line never leaves this
    var onChange: (() -> Unit)? = null
    var marker: PPoint? = null; set(v) { field = v; invalidate() }
    /** selected point (stays selected after the finger lifts), -1 = none */
    var selected = -1; set(v) { field = v; onSelect?.invoke(v); invalidate() }
    var onSelect: ((Int) -> Unit)? = null

    private val xMin = -15.0; private val xMax = 8.6       // log2 seconds: 1/32000 … 6 min
    private val yMin = -0.4; private val yMax = 8.4        // log2(iso/100)

    /** allowed box for point i: between its neighbours and inside what the lens can do */
    fun boundsOf(i: Int): DoubleArray {
        val lo = points.getOrNull(i - 1); val hi = points.getOrNull(i + 1)
        val tLo = max(lo?.t ?: 0.0, hard[0]); val tHi = min(hi?.t ?: 1e9, hard[1])
        val iLo = max(lo?.iso ?: 0.0, hard[2]); val iHi = min(hi?.iso ?: 1e9, hard[3])
        return doubleArrayOf(tLo, max(tLo, tHi), iLo, max(iLo, iHi))
    }

    fun movePoint(i: Int, t: Double, iso: Double) {
        val b = boundsOf(i)
        points[i] = PPoint(t.coerceIn(b[0], b[1]), iso.coerceIn(b[2], b[3]))
        onChange?.invoke(); invalidate()
    }
    private val padL = ctx.dp(44f); private val padB = ctx.dp(28f); private val padT = ctx.dp(10f); private val padR = ctx.dp(12f)

    private val axis = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x44FFFFFF; strokeWidth = ctx.dp(1f) }
    private val evLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x22FFC94A; strokeWidth = ctx.dp(1f) }
    private val evText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66FFC94A; textSize = ctx.dp(9f) }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xAAFFFFFF.toInt(); textSize = ctx.dp(10f) }
    private val lineP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFC94A.toInt(); strokeWidth = ctx.dp(3f); style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFC94A.toInt() }
    private val dotSel = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val shade = Paint().apply { color = 0x55000000 }
    private val markP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF5CE07A.toInt() }
    private val tip = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = ctx.dp(12f); setShadowLayer(4f, 0f, 0f, Color.BLACK) }

    private fun px(t: Double) = (padL + (log2(t) - xMin) / (xMax - xMin) * (width - padL - padR)).toFloat()
    private fun py(iso: Double) = (height - padB - (log2(iso / 100) - yMin) / (yMax - yMin) * (height - padB - padT)).toFloat()
    private fun tAt(x: Float) = 2.0.pow(xMin + (x - padL) / (width - padL - padR) * (xMax - xMin))
    private fun isoAt(y: Float) = 100 * 2.0.pow(yMin + (height - padB - y) / (height - padB - padT) * (yMax - yMin))

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        c.drawColor(0xFF161616.toInt())
        // constant-exposure diagonals every 2 EV
        c.save(); c.clipRect(padL, padT, w - padR, h - padB)
        var ev = -16
        while (ev <= 26) {
            // EV100 = log2(t*iso/100): points (t, iso) with t*iso = 100*2^ev
            val t1 = 2.0.pow(xMin); val i1 = 100 * 2.0.pow(ev.toDouble()) / t1
            val t2 = 2.0.pow(xMax); val i2 = 100 * 2.0.pow(ev.toDouble()) / t2
            c.drawLine(px(t1), py(i1), px(t2), py(i2), evLine)
            ev += 2
        }
        c.restore()
        // area the module cannot do
        c.drawRect(padL, padT, px(limits[0]), h - padB, shade)
        c.drawRect(px(limits[1]), padT, w - padR, h - padB, shade)
        c.drawRect(padL, padT, w - padR, py(limits[3]), shade)
        c.drawRect(padL, py(limits[2]), w - padR, h - padB, shade)
        // axes
        c.drawLine(padL, h - padB, w - padR, h - padB, axis)
        c.drawLine(padL, padT, padL, h - padB, axis)
        label.textAlign = Paint.Align.CENTER
        for (e in listOf(-13, -9, -5, -1, 3, 7)) {
            val t = 2.0.pow(e); val x = px(t)
            c.drawLine(x, h - padB, x, h - padB + context.dp(4f), axis)
            c.drawText(Fmt3.shutter(t), x, h - padB + context.dp(16f), label)
        }
        label.textAlign = Paint.Align.RIGHT
        for (s in 0..8) {
            val iso = 100 * 2.0.pow(s); val y = py(iso)
            c.drawLine(padL - context.dp(4f), y, padL, y, axis)
            c.drawText(Fmt3.iso(iso), padL - context.dp(6f), y + context.dp(4f), label)
        }
        if (points.isEmpty()) return
        val path = Path()
        points.forEachIndexed { i, p -> if (i == 0) path.moveTo(px(p.t), py(p.iso)) else path.lineTo(px(p.t), py(p.iso)) }
        c.drawPath(path, lineP)
        points.forEachIndexed { i, p ->
            c.drawCircle(px(p.t), py(p.iso), context.dp(if (i == selected) 10f else 7f), if (i == selected) dotSel else dot)
        }
        marker?.let { c.drawCircle(px(it.t), py(it.iso), context.dp(6f), markP) }
        if (selected in points.indices) {
            val p = points[selected]
            val txt = "${Fmt3.shutter(p.t)}  ISO ${Fmt3.iso(p.iso)}"
            tip.textAlign = Paint.Align.CENTER
            val half = tip.measureText(txt) / 2 + context.dp(4f)
            c.drawText(txt, (px(p.t)).coerceIn(padL + half, w - half), (py(p.iso) - context.dp(18f)).coerceAtLeast(padT + context.dp(14f)), tip)
        }
    }

    private var drag = -1
    private var downX = 0f; private var downY = 0f; private var moved = false
    private var offX = 0f; private var offY = 0f

    private fun nearest(x: Float, y: Float): Int {
        var best = -1; var bd = context.dp(32f)
        points.forEachIndexed { i, p ->
            val d = kotlin.math.hypot(px(p.t) - x, py(p.iso) - y)
            if (d < bd) { bd = d; best = i }
        }
        return best
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent.requestDisallowInterceptTouchEvent(true)
                downX = e.x; downY = e.y; moved = false
                drag = nearest(e.x, e.y)
                if (drag >= 0) {
                    // keep the grab offset so the point does not jump under the finger
                    offX = px(points[drag].t) - e.x; offY = py(points[drag].iso) - e.y
                    selected = drag
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (abs(e.x - downX) + abs(e.y - downY) > context.dp(6f)) moved = true
                if (drag >= 0 && moved) {
                    movePoint(drag, Fmt3.snapShutter(tAt(e.x + offX)), Fmt3.snapIso(isoAt(e.y + offY)))
                    onSelect?.invoke(drag)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (drag < 0 && !moved && e.actionMasked == MotionEvent.ACTION_UP) selected = -1
                drag = -1
                parent.requestDisallowInterceptTouchEvent(false)
                invalidate()
            }
        }
        return true
    }

    /** new point halfway (in log space) between the selected one and its neighbour */
    fun addAfterSelected() {
        if (points.size < 2) return
        val i = if (selected in 0 until points.size - 1) selected else if (selected == points.size - 1) selected - 1 else points.size / 2 - 1
        val a = points[i]; val b = points[i + 1]
        points.add(i + 1, PPoint(sqrt(a.t * b.t), sqrt(a.iso * b.iso)))
        selected = i + 1
        onChange?.invoke(); invalidate()
    }

    fun deleteSelected() {
        if (points.size <= 2 || selected !in points.indices) return
        points.removeAt(selected)
        selected = selected.coerceAtMost(points.size - 1)
        onChange?.invoke(); invalidate()
    }
}

/** Simple rounded text button. */
class Chip(ctx: Context, text: String) : android.widget.TextView(ctx) {
    init {
        this.text = text
        setTextColor(Color.WHITE)
        textSize = 14f
        gravity = android.view.Gravity.CENTER
        val p = ctx.dp(10f).roundToInt()
        setPadding(p + p / 2, p * 6 / 10, p + p / 2, p * 6 / 10)
        isSelected = false
        refresh()
    }

    var on = false; set(v) { field = v; refresh() }
    var accent = 0xFFFFC94A.toInt()
    var bgAlpha = 255; set(v) { field = v; refresh() }
    /** draws a small corner mark: this button also does something on long press */
    var longPress = false; set(v) { field = v; invalidate() }
    private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val markPath = Path()
    init { refresh() } // after the fields above: bgAlpha must already be 255

    fun refresh() {
        val d = android.graphics.drawable.GradientDrawable()
        d.cornerRadius = context.dp(18f)
        if (on) { d.setColor(accent); setTextColor(Color.BLACK) }
        else { d.setColor(0xFF2A2A2A.toInt()); setTextColor(Color.WHITE) }
        d.alpha = bgAlpha
        background = d
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        if (!longPress) return
        val w = width.toFloat(); val h = height.toFloat(); val s = context.dp(7f); val inset = context.dp(4f)
        markPath.reset()
        markPath.moveTo(w - inset, h - inset - s); markPath.lineTo(w - inset, h - inset); markPath.lineTo(w - inset - s, h - inset); markPath.close()
        markPaint.color = if (on) 0x99000000.toInt() else 0xCCFFC94A.toInt()
        c.drawPath(markPath, markPaint)
    }
}

/**
 * Two-finger zoom/pan for its single child (view transforms, so the child's own touch handling keeps working).
 * One-finger pan only while zoomed. Reports two-finger rotation through onRotate.
 */
class ZoomLayout(ctx: Context) : android.widget.FrameLayout(ctx) {
    var maxScale = 6f
    var onRotate: ((Float) -> Unit)? = null
    var onZoomChanged: ((Boolean) -> Unit)? = null
    private var scale = 1f; private var tx = 0f; private var ty = 0f
    val zoomed get() = scale > 1.02f
    private var lastAngle = Float.NaN
    private var lastX = 0f; private var lastY = 0f
    private var panning = false
    private val sd = android.view.ScaleGestureDetector(ctx, object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: android.view.ScaleGestureDetector): Boolean {
            val ns = (scale * d.scaleFactor).coerceIn(1f, maxScale)
            val k = ns / scale
            // keep the focus point steady
            val fx = d.focusX - width / 2f; val fy = d.focusY - height / 2f
            tx = fx - (fx - tx) * k; ty = fy - (fy - ty) * k
            scale = ns; apply(); return true
        }
    })

    private fun child() = if (childCount > 0) getChildAt(0) else null

    private fun apply() {
        val c = child() ?: return
        val maxX = width * (scale - 1) / 2f; val maxY = height * (scale - 1) / 2f
        tx = tx.coerceIn(-maxX, maxX); ty = ty.coerceIn(-maxY, maxY)
        c.pivotX = width / 2f; c.pivotY = height / 2f
        c.scaleX = scale; c.scaleY = scale; c.translationX = tx; c.translationY = ty
        onZoomChanged?.invoke(zoomed)
    }

    fun reset() { scale = 1f; tx = 0f; ty = 0f; apply() }

    fun toggleZoom(x: Float, y: Float) {
        if (zoomed) reset() else {
            val ns = 2.5f
            val fx = x - width / 2f; val fy = y - height / 2f
            tx = -fx * (ns - 1); ty = -fy * (ns - 1); scale = ns; apply()
        }
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        if (e.pointerCount >= 2) return true
        if (zoomed && e.actionMasked == MotionEvent.ACTION_MOVE && panAllowed &&
            (abs(e.x - lastX) > context.dp(6f) || abs(e.y - lastY) > context.dp(6f))) { panning = true; return true }
        if (e.actionMasked == MotionEvent.ACTION_DOWN) { lastX = e.x; lastY = e.y; panning = false }
        return false
    }

    /** whether one finger pans when zoomed (off in crop mode, where one finger edits the frame) */
    var panAllowed = true

    override fun onTouchEvent(e: MotionEvent): Boolean {
        sd.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> lastAngle = angle(e)
            MotionEvent.ACTION_MOVE -> {
                if (e.pointerCount >= 2) {
                    val a = angle(e)
                    if (!lastAngle.isNaN()) {
                        var d = a - lastAngle
                        if (d > 180) d -= 360; if (d < -180) d += 360
                        onRotate?.invoke(d)
                    }
                    lastAngle = a
                } else if (zoomed && !sd.isInProgress) {
                    tx += e.x - lastX; ty += e.y - lastY; apply()
                }
                lastX = e.x; lastY = e.y
            }
            MotionEvent.ACTION_POINTER_UP -> {
                lastAngle = Float.NaN
                val keep = if (e.actionIndex == 0) 1 else 0
                lastX = e.getX(keep); lastY = e.getY(keep)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { lastAngle = Float.NaN; panning = false }
        }
        return true
    }

    private fun angle(e: MotionEvent) = Math.toDegrees(kotlin.math.atan2((e.getY(1) - e.getY(0)).toDouble(), (e.getX(1) - e.getX(0)).toDouble())).toFloat()
}

/**
 * Horizontal scroll dial ("ruler") for one exposure parameter.
 * In auto mode it follows the camera's value smoothly; dragging it switches to manual
 * at exactly the value it showed, so nothing jumps. The badge on the right toggles auto.
 */
class DialView(ctx: Context, private val title: String, private val hasAuto: Boolean) : View(ctx) {
    var values: DoubleArray = doubleArrayOf(0.0); private set
    var format: (Double) -> String = { it.toString() }
    var isMajor: (Double) -> Boolean = { true }
    var badgeText = ctx.getString(R.string.auto)
    var onManual: ((Double) -> Unit)? = null
    var onAuto: (() -> Unit)? = null
    var auto = hasAuto; private set

    private var pos = 0f          // fractional index shown at the centre
    private var target = 0f
    private var vel = 0f          // index per second while flinging
    private var dragging = false
    private var lastIdx = -1
    private val step = ctx.dp(13f)
    private val leftW = ctx.dp(92f)
    var showBadge = true; set(v) { field = v; invalidate() }
    val isDragging get() = dragging
    private val badgeW get() = if (showBadge) context.dp(62f) else context.dp(6f)
    private val vt by lazy { android.view.VelocityTracker.obtain() }

    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99FFFFFF.toInt(); strokeWidth = ctx.dp(1.2f) }
    private val tickMajor = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; strokeWidth = ctx.dp(1.8f) }
    private val lbl = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCCFFFFFF.toInt(); textSize = ctx.dp(10.5f); textAlign = Paint.Align.CENTER }
    private val titleP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF8A8A8A.toInt(); textSize = ctx.dp(10f); letterSpacing = 0.08f }
    private val valueP = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = ctx.dp(19f); typeface = Typeface.DEFAULT_BOLD }
    private val marker = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = ctx.dp(2.5f); strokeCap = Paint.Cap.ROUND }
    private val badgeBg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val badgeTx = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = ctx.dp(11.5f); textAlign = Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD }
    private val bg = Paint().apply { color = 0xFF141414.toInt() }
    private val fadeL = Paint(); private val fadeR = Paint()
    /** see-through version for use on top of the preview */
    var translucent = false; set(v) { field = v; bg.color = if (v) 0x80000000.toInt() else 0xFF141414.toInt(); invalidate() }

    fun setValues(v: DoubleArray, keep: Double?) {
        values = v
        val i = keep?.let { indexOf(it) } ?: pos.coerceIn(0f, (v.size - 1).toFloat())
        pos = i; target = i; invalidate()
    }

    /** fractional index of a value, interpolated on a log scale when possible */
    private fun indexOf(x: Double): Float {
        if (values.size < 2) return 0f
        val logs = values.first() > 0
        fun f(a: Double) = if (logs) ln(a) else a
        val fx = f(x)
        if (fx <= f(values.first())) return 0f
        if (fx >= f(values.last())) return (values.size - 1).toFloat()
        for (i in 0 until values.size - 1) {
            val a = f(values[i]); val b = f(values[i + 1])
            if (fx in a..b) return (i + (fx - a) / (b - a)).toFloat()
        }
        return 0f
    }

    val current: Double get() = values[pos.roundToInt().coerceIn(0, values.size - 1)]

    /** Follow the automatic value (only while in auto mode and not touched). */
    fun follow(x: Double) {
        if (!auto || dragging) return
        target = indexOf(x)
        postInvalidateOnAnimation()
    }

    fun setManual(x: Double) { auto = false; pos = indexOf(x).roundToInt().toFloat(); target = pos; invalidate() }
    fun setAuto() { if (hasAuto) { auto = true; invalidate() } }
    /** device rotation in landscape: the texts turn upright, the ruler stays */
    var uiRot = 0; set(v) { if (field != v) { field = v; invalidate() } }
    private val land get() = uiRot == 90 || uiRot == 270

    /** text turned by -uiRot around (cx, cy), shrunk to fit maxLen along its own baseline */
    private fun drawUpright(c: Canvas, t: String, cx: Float, cy: Float, p: Paint, maxLen: Float) {
        val oldSize = p.textSize; val oldAlign = p.textAlign
        val w = p.measureText(t)
        if (w > maxLen) p.textSize = oldSize * maxLen / w
        p.textAlign = Paint.Align.CENTER
        val fm = p.fontMetrics
        c.save(); c.rotate(-uiRot.toFloat(), cx, cy)
        c.drawText(t, cx, cy - (fm.ascent + fm.descent) / 2, p)
        c.restore()
        p.textSize = oldSize; p.textAlign = oldAlign
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        // animation
        var again = false
        if (!dragging) {
            if (abs(vel) > 0.01f) {
                pos += vel / 60f; vel *= 0.90f
                if (pos < 0f || pos > values.size - 1) { pos = pos.coerceIn(0f, values.size - 1f); vel = 0f }
                if (abs(vel) < 3f) { vel = 0f; target = pos.roundToInt().toFloat() }
                emitIfChanged()
                again = true
            } else if (abs(target - pos) > 0.002f) {
                pos += (target - pos) * 0.22f; again = true
                if (!auto) emitIfChanged()
            } else pos = target
        }
        c.drawRect(0f, 0f, w, h, bg)
        val rl = leftW; val rr = w - badgeW
        val cx = (rl + rr) / 2
        c.save(); c.clipRect(rl, 0f, rr, h)
        val first = max(0, (pos - (cx - rl) / step).toInt() - 1)
        val last = min(values.size - 1, (pos + (rr - cx) / step).toInt() + 1)
        for (i in first..last) {
            val x = cx + (i - pos) * step
            val major = isMajor(values[i])
            val th = if (major) h * 0.34f else h * 0.2f
            c.drawLine(x, h - th - context.dp(4f), x, h - context.dp(4f), if (major) tickMajor else tick)
            if (major) {
                if (land) drawUpright(c, format(values[i]), x, h * 0.3f, lbl, h * 0.48f)
                else c.drawText(format(values[i]), x, h * 0.4f, lbl)
            }
        }
        c.restore()
        // soft edges of the ruler
        val fw = context.dp(28f)
        fadeL.shader = LinearGradient(rl, 0f, rl + fw, 0f, 0xFF141414.toInt(), 0x00141414, Shader.TileMode.CLAMP)
        fadeR.shader = LinearGradient(rr - fw, 0f, rr, 0f, 0x00141414, 0xFF141414.toInt(), Shader.TileMode.CLAMP)
        if (!translucent) { c.drawRect(rl, 0f, rl + fw, h, fadeL); c.drawRect(rr - fw, 0f, rr, h, fadeR) }
        val accent = if (auto) Color.WHITE else 0xFFFFC94A.toInt()
        marker.color = accent
        c.drawLine(cx, context.dp(5f), cx, h - context.dp(3f), marker)
        // title + value
        valueP.color = accent
        val vt = format(values[pos.roundToInt().coerceIn(0, values.size - 1)])
        if (land) {
            // two upright columns: small title, then the value
            drawUpright(c, title, context.dp(18f), h / 2, titleP, h - context.dp(6f))
            drawUpright(c, vt, context.dp(18f) + (leftW - context.dp(18f)) / 2, h / 2, valueP, h - context.dp(6f))
        } else {
            c.drawText(title, context.dp(12f), h * 0.36f, titleP)
            c.drawText(vt, context.dp(12f), h * 0.8f, valueP)
        }
        if (!showBadge) { if (again) postInvalidateOnAnimation(); return }
        // badge
        val bl = rr + context.dp(8f); val bt = h * 0.22f; val bb = h * 0.78f
        val on = if (hasAuto) auto else abs(current) < 1e-6
        badgeBg.color = if (on) 0xFFFFC94A.toInt() else 0xFF2E2E2E.toInt()
        badgeTx.color = if (on) Color.BLACK else Color.WHITE
        c.drawRoundRect(bl, bt, w - context.dp(8f), bb, h, h, badgeBg)
        if (land) drawUpright(c, badgeText, (bl + w - context.dp(8f)) / 2, (bt + bb) / 2, badgeTx, bb - bt - context.dp(4f))
        else c.drawText(badgeText, (bl + w - context.dp(8f)) / 2, (bt + bb) / 2 + context.dp(4f), badgeTx)
        if (again) postInvalidateOnAnimation()
    }

    private fun emitIfChanged() {
        val i = pos.roundToInt().coerceIn(0, values.size - 1)
        if (i != lastIdx) {
            lastIdx = i
            if (!auto) {
                performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                onManual?.invoke(values[i])
            }
        }
    }

    private var downX = 0f; private var lastX = 0f; private var onBadge = false; private var moved = false

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent.requestDisallowInterceptTouchEvent(true)
                vt.clear(); vt.addMovement(e)
                downX = e.x; lastX = e.x; moved = false; vel = 0f
                onBadge = showBadge && e.x > width - badgeW
                lastIdx = pos.roundToInt()
            }
            MotionEvent.ACTION_MOVE -> {
                vt.addMovement(e)
                if (onBadge) return true
                if (!moved && abs(e.x - downX) > context.dp(4f)) {
                    moved = true; dragging = true
                    if (auto) { auto = false; pos = pos.roundToInt().toFloat(); onManual?.invoke(current) }
                }
                if (moved) {
                    pos = (pos - (e.x - lastX) / step).coerceIn(0f, values.size - 1f)
                    target = pos
                    emitIfChanged(); invalidate()
                }
                lastX = e.x
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                vt.addMovement(e)
                parent.requestDisallowInterceptTouchEvent(false)
                if (onBadge && !moved && e.actionMasked == MotionEvent.ACTION_UP && e.x > width - badgeW) {
                    if (hasAuto) {
                        if (auto) { auto = false; pos = pos.roundToInt().toFloat(); target = pos; onManual?.invoke(current) }
                        else { auto = true; onAuto?.invoke() }
                    } else onAuto?.invoke()
                    performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                } else if (moved) {
                    vt.computeCurrentVelocity(1000)
                    vel = -vt.xVelocity / step
                    if (abs(vel) < 3f) { vel = 0f; target = pos.roundToInt().toFloat() }
                }
                dragging = false
                invalidate()
            }
        }
        return true
    }
}
