package de.kadr

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.*
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.*

/** Where a shot was taken; heading is the compass direction of the camera, NaN if unknown. */
data class GeoPoint(val lat: Double, val lon: Double, val heading: Double = Double.NaN)

/** Cached GPS positions of the app's shots (reading EXIF of every file each time would be slow). */
object GeoIndex {
    private fun sp(c: Context) = c.getSharedPreferences("geo", Context.MODE_PRIVATE)

    fun cached(c: Context, it: ShotItem): GeoPoint? {
        val v = sp(c).getString(it.base, null) ?: return null
        if (v == "-") return null
        val p = v.split(',')
        return GeoPoint(p[0].toDouble(), p[1].toDouble(), p.getOrNull(2)?.toDoubleOrNull() ?: Double.NaN)
    }

    fun known(c: Context, it: ShotItem) = sp(c).contains(it.base)

    fun read(c: Context, it: ShotItem): GeoPoint? {
        val g = runCatching { if (it.isVideo) readVideo(c, it.video!!) else readPhoto(c, it.jpg ?: it.dng!!) }.getOrNull()
        sp(c).edit().putString(it.base, g?.let { p -> "${p.lat},${p.lon},${p.heading}" } ?: "-").apply()
        return g
    }

    fun readPhoto(c: Context, u: Uri): GeoPoint? = c.contentResolver.openFileDescriptor(u, "r")!!.use { fd ->
        val e = ExifInterface(fd.fileDescriptor)
        val ll = e.ll() ?: return null
        GeoPoint(ll[0], ll[1], e.getAttributeDouble(ExifInterface.TAG_GPS_IMG_DIRECTION, Double.NaN))
    }

    private fun readVideo(c: Context, u: Uri): GeoPoint? {
        val mr = android.media.MediaMetadataRetriever()
        try {
            mr.setDataSource(c, u)
            val l = mr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_LOCATION) ?: return null
            val m = Regex("([+-][0-9.]+)([+-][0-9.]+)").find(l) ?: return null
            return GeoPoint(m.groupValues[1].toDouble(), m.groupValues[2].toDouble())
        } finally { mr.release() }
    }

    fun headingName(c: Context, deg: Double): String {
        val names = c.getString(R.string.compass).split(',')
        return names[(((deg % 360) + 360) % 360 / 45).roundToInt() % 8]
    }
}

/** OSM tiles, memory + disk cache. */
class TileCache(private val ctx: Context, private val onLoaded: () -> Unit) {
    private val mem = object : LruCache<String, Bitmap>(40 * 1024 * 1024) { override fun sizeOf(k: String, v: Bitmap) = v.byteCount }
    private val loading = ConcurrentHashMap.newKeySet<String>()
    private val failed = ConcurrentHashMap<String, Long>()
    private val pool = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())
    private val dir = File(ctx.cacheDir, "tiles")

    fun get(z: Int, x: Int, y: Int): Bitmap? {
        val key = "$z/$x/$y"
        mem.get(key)?.let { return it }
        if (key in loading || (failed[key] ?: 0) > System.currentTimeMillis()) return null
        loading += key
        pool.execute {
            try {
                val f = File(dir, "$key.png")
                val bytes = if (f.exists() && System.currentTimeMillis() - f.lastModified() < 30L * 86400_000) f.readBytes() else {
                    val c = URL("https://tile.openstreetmap.org/$key.png").openConnection() as HttpURLConnection
                    // the OSM tile policy asks for an identifying User-Agent
                    c.setRequestProperty("User-Agent", "Svetopis/${Updater.currentVersion(ctx)} (+https://github.com/${Updater.REPO})")
                    c.connectTimeout = 10000; c.readTimeout = 15000
                    val b = c.inputStream.use { it.readBytes() }
                    f.parentFile?.mkdirs(); f.writeBytes(b); b
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { mem.put(key, it) }
                main.post(onLoaded)
            } catch (e: Exception) {
                failed[key] = System.currentTimeMillis() + 15000
            } finally { loading -= key }
        }
        return null
    }

    fun shutdown() = pool.shutdownNow()
}

class MapMarker(val point: GeoPoint, val index: Int, var thumb: Bitmap? = null)

/** Minimal slippy map: drag, pinch, double-tap zoom, photo markers with clustering. */
class MapView(ctx: Context) : View(ctx) {
    private val tiles = TileCache(ctx) { invalidate() }
    var zoom = 3.0; private set
    private var cx = 0.5; private var cy = 0.5 // centre in world units 0..1
    var markers: List<MapMarker> = emptyList(); set(v) { field = v; invalidate() }
    var showHeading = false
    var onMarker: ((MapMarker) -> Unit)? = null
    private val ts = 256.0
    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val bg = Paint().apply { color = 0xFFE8E4DA.toInt() }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = ctx.dp(3f) }
    private val pin = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFF7A3D.toInt() }
    private val badge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFC94A.toInt() }
    private val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = ctx.dp(12f); textAlign = Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD }
    private val cone = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66FF7A3D }
    private val attr = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF333333.toInt(); textSize = ctx.dp(10f) }
    private val attrBg = Paint().apply { color = 0xB3FFFFFF.toInt() }
    private val clip = Path()

    fun shutdown() = tiles.shutdown()

    private fun wx(lon: Double) = (lon + 180) / 360
    private fun wy(lat: Double): Double { val r = Math.toRadians(lat.coerceIn(-85.0, 85.0)); return (1 - ln(tan(r) + 1 / cos(r)) / PI) / 2 }
    private fun worldPx() = ts * 2.0.pow(zoom)

    fun center(lat: Double, lon: Double, z: Double) { cx = wx(lon); cy = wy(lat); zoom = z.coerceIn(2.0, 19.0); invalidate() }

    fun fit(points: List<GeoPoint>) {
        if (points.isEmpty()) return
        if (points.size == 1) { center(points[0].lat, points[0].lon, 15.0); return }
        val xs = points.map { wx(it.lon) }; val ys = points.map { wy(it.lat) }
        cx = (xs.min() + xs.max()) / 2; cy = (ys.min() + ys.max()) / 2
        val span = max(xs.max() - xs.min(), (ys.max() - ys.min()) * width / max(height, 1)).coerceAtLeast(1e-6)
        zoom = log2(max(width, 1) * 0.75 / (span * ts)).coerceIn(2.0, 16.0)
        invalidate()
    }

    private fun screen(p: GeoPoint): PointF {
        val w = worldPx()
        return PointF(((wx(p.lon) - cx) * w + width / 2).toFloat(), ((wy(p.lat) - cy) * w + height / 2).toFloat())
    }

    override fun onDraw(c: Canvas) {
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bg)
        val zi = floor(zoom).toInt().coerceIn(0, 19)
        val n = 1 shl zi
        val scaleT = 2.0.pow(zoom - zi)
        val size = ts * scaleT
        val worldN = size * n
        val left = cx * worldN - width / 2.0; val top = cy * worldN - height / 2.0
        val x0 = floor(left / size).toInt(); val y0 = floor(top / size).toInt()
        val x1 = floor((left + width) / size).toInt(); val y1 = floor((top + height) / size).toInt()
        val dst = RectF()
        for (ty in y0..y1) for (tx in x0..x1) {
            if (ty < 0 || ty >= n) continue
            val wxT = ((tx % n) + n) % n
            val sx = (tx * size - left).toFloat(); val sy = (ty * size - top).toFloat()
            dst.set(sx, sy, sx + size.toFloat() + 0.5f, sy + size.toFloat() + 0.5f)
            val b = tiles.get(zi, wxT, ty)
            if (b != null) c.drawBitmap(b, null, dst, tilePaint) else {
                // fall back to a scaled parent tile while loading
                if (zi > 0) tiles.get(zi - 1, wxT / 2, ty / 2)?.let { pb ->
                    val src = Rect((wxT % 2) * 128, (ty % 2) * 128, (wxT % 2) * 128 + 128, (ty % 2) * 128 + 128)
                    c.drawBitmap(pb, src, dst, tilePaint)
                }
            }
        }
        drawMarkers(c)
        val t = "© OpenStreetMap"
        val tw = attr.measureText(t)
        c.drawRect(width - tw - context.dp(10f), height - context.dp(18f), width.toFloat(), height.toFloat(), attrBg)
        c.drawText(t, width - tw - context.dp(5f), height - context.dp(5f), attr)
    }

    private class Cluster(val m: MapMarker, var count: Int, val x: Float, val y: Float)
    private var clusters: List<Cluster> = emptyList()

    private fun drawMarkers(c: Canvas) {
        val cell = context.dp(64f)
        val map = LinkedHashMap<Long, Cluster>()
        for (m in markers) {
            val p = screen(m.point)
            if (p.x < -cell || p.y < -cell || p.x > width + cell || p.y > height + cell) continue
            val key = (floor(p.x / cell).toLong() shl 32) or (floor(p.y / cell).toLong() and 0xffffffffL)
            val e = map[key]
            if (e == null) map[key] = Cluster(m, 1, p.x, p.y) else e.count++
        }
        clusters = map.values.toList()
        val r = context.dp(24f)
        for (cl in clusters) {
            val m = cl.m
            if (showHeading && !m.point.heading.isNaN()) {
                val len = context.dp(90f)
                val a = Math.toRadians(m.point.heading - 90)
                val path = Path()
                path.moveTo(cl.x, cl.y)
                path.arcTo(RectF(cl.x - len, cl.y - len, cl.x + len, cl.y + len), Math.toDegrees(a).toFloat() - 25f, 50f)
                path.close()
                c.drawPath(path, cone)
            }
            val th = m.thumb
            if (th != null) {
                clip.reset(); clip.addCircle(cl.x, cl.y, r, Path.Direction.CW)
                c.save(); c.clipPath(clip)
                val s = max(2 * r / th.width, 2 * r / th.height)
                val w = th.width * s; val h = th.height * s
                c.drawBitmap(th, null, RectF(cl.x - w / 2, cl.y - h / 2, cl.x + w / 2, cl.y + h / 2), tilePaint)
                c.restore()
            } else c.drawCircle(cl.x, cl.y, r * 0.55f, pin)
            c.drawCircle(cl.x, cl.y, if (th != null) r else r * 0.55f, ring)
            if (cl.count > 1) {
                val bx = cl.x + r * 0.75f; val by = cl.y - r * 0.75f
                c.drawCircle(bx, by, context.dp(11f), badge)
                c.drawText("${cl.count}", bx, by + context.dp(4f), badgeText)
            }
        }
    }

    // ---- gestures ----
    private val sg = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean { zoomAt(d.focusX, d.focusY, log2(d.scaleFactor.toDouble())); return true }
    })
    private val gd = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            val w = worldPx(); cx += dx / w; cy = (cy + dy / w).coerceIn(0.0, 1.0); invalidate(); return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean { zoomAt(e.x, e.y, 1.0); return true }
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            val r = context.dp(30f)
            val hit = clusters.minByOrNull { hypot(it.x - e.x, it.y - e.y) }?.takeIf { hypot(it.x - e.x, it.y - e.y) < r } ?: return false
            if (hit.count > 1 && zoom < 18) zoomAt(hit.x, hit.y, 2.0) else onMarker?.invoke(hit.m)
            return true
        }
    })

    private fun zoomAt(fx: Float, fy: Float, dz: Double) {
        val nz = (zoom + dz).coerceIn(2.0, 19.0)
        val w0 = worldPx()
        val px = cx + (fx - width / 2) / w0; val py = cy + (fy - height / 2) / w0
        zoom = nz
        val w1 = worldPx()
        cx = px - (fx - width / 2) / w1; cy = (py - (fy - height / 2) / w1).coerceIn(0.0, 1.0)
        invalidate()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        sg.onTouchEvent(e)
        if (!sg.isInProgress) gd.onTouchEvent(e)
        return true
    }
}

/** Map screen: either all geotagged shots (mode "all") or one point with its heading. */
class MapActivity : Activity() {
    private lateinit var map: MapView
    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())

    private fun dpi(v: Float) = dp(v).roundToInt()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setAppTaskName()
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        root.setOnApplyWindowInsetsListener { v, ins -> v.setPadding(0, ins.systemWindowInsetTop, 0, ins.systemWindowInsetBottom); ins }
        map = MapView(this)
        root.addView(map, FrameLayout.LayoutParams(-1, -1))
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dpi(10f), dpi(8f), dpi(10f), dpi(8f))
        }
        top.addView(Chip(this, "←").apply { textSize = 18f; setOnClickListener { finish() } })
        val title = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 15f; setPadding(dpi(12f), dpi(6f), dpi(12f), dpi(6f))
            background = GradientDrawable().apply { cornerRadius = dp(16f); setColor(0xCC000000.toInt()) }
        }
        top.addView(title, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dpi(8f) })
        root.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        setContentView(root)

        if (intent.getStringExtra("mode") == "point") {
            val lat = intent.getDoubleExtra("lat", 0.0); val lon = intent.getDoubleExtra("lon", 0.0)
            val hd = intent.getDoubleExtra("heading", Double.NaN)
            title.text = intent.getStringExtra("title") ?: "%.5f, %.5f".format(Locale.US, lat, lon)
            map.showHeading = true
            map.markers = listOf(MapMarker(GeoPoint(lat, lon, hd), 0))
            map.post { map.center(lat, lon, 16.0) }
            val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(dpi(10f), 0, dpi(10f), dpi(14f)) }
            bar.addView(Chip(this, getString(R.string.map_other_app)).apply {
                on = true
                setOnClickListener {
                    val i = Intent(Intent.ACTION_VIEW, Uri.parse("geo:$lat,$lon?q=$lat,$lon"))
                    runCatching { startActivity(Intent.createChooser(i, getString(R.string.map_other_app))) }
                }
            }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dpi(8f) })
            bar.addView(Chip(this, "openstreetmap.org").apply {
                setOnClickListener {
                    val u = "https://www.openstreetmap.org/?mlat=%.6f&mlon=%.6f#map=17/%.6f/%.6f".format(Locale.US, lat, lon, lat, lon)
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u))) }
                }
            })
            root.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { bottomMargin = dpi(18f) })
            return
        }

        // all shots
        title.text = getString(R.string.map_title)
        map.onMarker = { m -> setResult(RESULT_OK, Intent().putExtra("base", items[m.index].base)); finish() }
        io.execute {
            val list = ShotRepo.load(this)
            items = list
            val ms = ArrayList<MapMarker>()
            var done = 0
            for ((i, it) in list.withIndex()) {
                val g = if (GeoIndex.known(this, it)) GeoIndex.cached(this, it) else GeoIndex.read(this, it)
                if (g != null) ms += MapMarker(g, i)
                if (++done % 25 == 0) { val n = done; ui.post { title.text = getString(R.string.map_scanning, n, list.size) } }
            }
            ui.post {
                title.text = getString(R.string.map_count, ms.size)
                map.markers = ms
                map.fit(ms.map { it.point })
                if (ms.isEmpty()) Toast.makeText(this, getString(R.string.map_none), Toast.LENGTH_LONG).show()
            }
            for (m in ms) {
                val t = ShotRepo.thumb(this, list[m.index], 128) ?: continue
                m.thumb = t
                ui.post { map.invalidate() }
            }
        }
    }

    private var items: List<ShotItem> = emptyList()

    override fun onDestroy() { super.onDestroy(); io.shutdownNow(); map.shutdown() }
}
