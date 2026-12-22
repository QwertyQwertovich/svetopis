package de.kadr

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CaptureResult
import android.media.MediaActionSound
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.*
import android.widget.*
import kotlin.math.*
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var cam: CameraController
    private lateinit var store: ProfileStore
    private lateinit var settings: AppSettings
    private lateinit var profiles: MutableList<Profile>
    private var profIdx = 0
    private val prof get() = profiles[profIdx.coerceIn(0, profiles.size - 1)]

    private lateinit var texture: TextureView
    private lateinit var overlay: OverlayView
    private lateinit var hist: HistogramView
    private lateinit var readout: TextView
    private lateinit var countdown: TextView
    private lateinit var evDial: DialView
    private lateinit var sDial: DialView
    private lateinit var isoDial: DialView
    private lateinit var focusSeek: SeekBar
    private lateinit var thumb: ImageView
    private lateinit var shutterBtn: View
    private lateinit var moduleRow: LinearLayout
    private lateinit var zoomDial: DialView
    private lateinit var vqChip: Chip; private lateinit var stabChip: Chip; private lateinit var micChip: Chip
    private var zoomFromDial = false
    private lateinit var zoomHome: LinearLayout
    private lateinit var profChip: Chip
    private lateinit var recBtn: View
    private lateinit var stackChip: Chip
    private val fmtChips = HashMap<Fmt, Chip>()
    private lateinit var gridChip: Chip; private lateinit var histChip: Chip; private lateinit var levelChip: Chip
    private lateinit var bktChip: Chip; private lateinit var snapChip: Chip; private lateinit var modeChip: Chip
    private lateinit var wbDial: DialView
    private lateinit var segFmt: View
    private lateinit var dialBox: LinearLayout
    private var videoMode = false
    private lateinit var sideReadout: TextView
    private lateinit var previewBox: FrameLayout
    private val rotating = ArrayList<View>()
    private var uiRot = 0
    private var recStart = 0L
    private lateinit var wbChip: Chip; private lateinit var timerChip: Chip; private lateinit var afChip: Chip; private lateinit var meterChip: Chip

    private val ui = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("ui", MODE_PRIVATE) }
    private var fmt = Fmt.JPEG
    private var moduleIdx = 0
    private var deviceRot = 0
    private var timer = 0
    private var wb = Wb.AUTO
    private var metering = Metering.MATRIX
    private var ev = 0.0
    private var manualT: Double? = null
    private var manualIso: Double? = null
    private var tapMeter = false // exposure measured at the tapped point
    private var aeLock = false
    private var spotX = 0.5f; private var spotY = 0.5f
    private var lastUri: Uri? = null
    private var opened = false
    private var shooting = false

    // exposure estimate: log of required t*ISO for the scene
    private var logE = ln(1 / 60.0 * 200)
    private var shot = Shot(1 / 60.0, 200.0)
    private var offStops = 0.0

    private val sound = MediaActionSound()
    private lateinit var sensors: SensorManager
    private lateinit var orient: OrientationEventListener

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setAppTaskName()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        store = ProfileStore(this)
        settings = AppSettings(this)
        profiles = store.load()
        profIdx = store.selected.coerceIn(0, profiles.size - 1)
        fmt = runCatching { Fmt.valueOf(prefs.getString("fmt", "JPEG")!!) }.getOrDefault(Fmt.JPEG)
        moduleIdx = prefs.getInt("module", 0)
        sound.load(MediaActionSound.SHUTTER_CLICK)
        cam = CameraController(this)
        moduleIdx = moduleIdx.coerceIn(0, cam.modules.size - 1)
        buildUi()
        applyProfile(false)
        sensors = getSystemService(SENSOR_SERVICE) as SensorManager
        orient = object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                val r = ((o + 45) / 90 * 90) % 360
                if (r != deviceRot) { deviceRot = r; applyUiRotation() }
            }
        }
        cam.onOpened = { m -> opened = true; onModuleOpened(m) }
        cam.onError = { msg -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
        cam.onFocusState = { st -> onAf(st) }
        cam.onRecState = { on -> onRecState(on) }
        overlay.busyProgress = {
            val st = cam.stackTotal
            // a stack fills by frames taken, then spins while it is merged; a long exposure fills by time
            if (st > 0) { val got = cam.seriesCount.get(); if (got >= st) -1f else got.toFloat() / st } else cam.exposureProgress()
        }
        // no click into the sound of a running video
        cam.onShutter = { if (settings.sound && !cam.recording) sound.play(MediaActionSound.SHUTTER_CLICK); overlay.flash() }
        cam.thumbProvider = { if (texture.isAvailable) texture.getBitmap(192, 256) else null }
        cam.onSaved = { uri, raw, bytes -> onSaved(uri, raw, bytes) }
        cam.shakeOf = { a, b -> shakeBetween(a, b) }
        cam.rollOf = { a, b -> rollBetween(a, b) }
        cam.onStacked = { used, n -> loadLastThumb(); Toast.makeText(this, getString(R.string.stack_done, used, n), Toast.LENGTH_SHORT).show(); updateReadout() }
        cam.onVideoSaved = { Toast.makeText(this, getString(R.string.video_saved), Toast.LENGTH_SHORT).show(); loadLastThumb() }
        val need = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) need += Manifest.permission.CAMERA
        if (settings.geo && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            need += Manifest.permission.ACCESS_FINE_LOCATION; need += Manifest.permission.ACCESS_COARSE_LOCATION
        }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1)
        if (settings.autoUpdate) Updater.check(this, true)
        if (!prefs.getBoolean("lpHint", false)) {
            prefs.edit().putBoolean("lpHint", true).apply()
            ui.postDelayed({ Toast.makeText(this, getString(R.string.lp_hint), Toast.LENGTH_LONG).show() }, 1500)
        }
    }

    override fun onRequestPermissionsResult(rc: Int, p: Array<out String>, r: IntArray) {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) openCamera()
        else Toast.makeText(this, getString(R.string.need_camera), Toast.LENGTH_LONG).show()
        startLocation()
    }

    override fun onResume() {
        super.onResume()
        profiles = store.load()
        profIdx = store.selected.coerceIn(0, profiles.size - 1)
        if (!profiles[profIdx].visible) { profIdx = profiles.indexOfFirst { it.visible }.coerceAtLeast(0); store.selected = profIdx }
        cam.setJpeg(settings.jpegQuality, settings.noise, settings.sharp)
        cam.fixRawColor = settings.fixRaw
        cam.maxJpegBytes = settings.maxJpegMb * 1024L * 1024L
        cam.artist = settings.author.takeIf { it.isNotBlank() }
        cam.watermark = settings.watermark
        cam.videoQuality = settings.videoQuality
        cam.videoStab = prefs.getBoolean("stab", true)
        cam.photoOis = prefs.getBoolean("ois", true)
        startLocation()
        buildProfileRow(); applyProfile(false); restoreShooting()
        loadLastThumb()
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        sensors.getDefaultSensor(Sensor.TYPE_GRAVITY)?.let {
            sensors.registerListener(gravity, it, SensorManager.SENSOR_DELAY_UI)
        }
        sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let {
            sensors.registerListener(compass, it, SensorManager.SENSOR_DELAY_UI)
        }
        sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let { sensors.registerListener(gyro, it, 5000) }
        orient.enable()
        if (texture.isAvailable) openCamera()
        ui.post(meterLoop)
    }

    override fun onPause() {
        super.onPause()
        saveShooting()
        sensors.unregisterListener(gravity)
        sensors.unregisterListener(compass)
        sensors.unregisterListener(gyro)
        stopLocation()
        orient.disable()
        ui.removeCallbacks(meterLoop)
        cam.stopHold()
        cam.close(); opened = false
    }

    override fun onDestroy() { super.onDestroy(); cam.release(); sound.release() }

    private var probing = false

    private fun openCamera() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        if (intent.getBooleanExtra("stackdebug", false)) cam.stackDebug = true
        intent.getStringExtra("probe")?.let { id ->
            if (probing) return
            probing = true; intent.removeExtra("probe")
            Toast.makeText(this, "probe $id…", Toast.LENGTH_SHORT).show()
            Probe.run(this, id) { r -> ui.post { probing = false; Toast.makeText(this, "probe done", Toast.LENGTH_LONG).show(); openCamera() } }
            return
        }
        val st = texture.surfaceTexture ?: return
        opened = false
        cam.open(cam.modules[moduleIdx], st)
    }

    private val gravity = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val x = e.values[0]; val y = e.values[1]; val z = e.values[2]
            overlay.pitch = Math.toDegrees(atan2(z.toDouble(), sqrt((x * x + y * y).toDouble()))).toFloat()
            overlay.roll = Math.toDegrees(atan2(-x.toDouble(), y.toDouble())).toFloat()
        }
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    }

    private val rotM = FloatArray(9)
    /** Compass direction the back camera looks at: the device -Z axis projected on the ground. */
    private val compass = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            SensorManager.getRotationMatrixFromVector(rotM, e.values)
            var east = -rotM[2].toDouble(); var north = -rotM[5].toDouble()
            if (cam.module.front) { east = -east; north = -north }
            if (hypot(east, north) < 0.25) { cam.heading = Double.NaN; return } // pointing straight up or down
            var deg = Math.toDegrees(atan2(east, north))
            val loc = cam.location
            if (loc != null) {
                deg += android.hardware.GeomagneticField(loc.latitude.toFloat(), loc.longitude.toFloat(), loc.altitude.toFloat(), System.currentTimeMillis()).declination
                cam.headingTrue = true
            } else cam.headingTrue = false
            cam.heading = ((deg % 360) + 360) % 360
        }
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    }

    /** Landscape: icons and texts turn with the phone, the exposure line moves to the long edge. */
    private fun applyUiRotation() {
        val target = -deviceRot.toFloat()
        uiRot = deviceRot
        val all = rotating
        for (v in all) {
            // only square-ish views turn; text chips would be clipped
            val w = v.width; val h = v.height
            val square = (w > 0 && h > 0 && maxOf(w, h).toFloat() / minOf(w, h) < 1.35f) || v === hist || v === countdown
            var from = v.rotation % 360; var to = if (square) target else 0f
            while (to - from > 180) to -= 360
            while (to - from < -180) to += 360
            v.rotation = from
            v.animate().rotation(to).setDuration(220).start()
        }
        val land = deviceRot == 90 || deviceRot == 270
        readout.visibility = if (land) View.INVISIBLE else View.VISIBLE
        sideReadout.visibility = if (land) View.VISIBLE else View.GONE
        sideReadout.rotation = target
        sideReadout.post {
            val off = previewBox.width / 2f - sideReadout.height / 2f - dp(10f)
            sideReadout.translationX = if (deviceRot == 90) off else -off
        }
        overlay.uiRotation = deviceRot
        for (d in listOf(sDial, isoDial, evDial, wbDial, zoomDial)) d.uiRot = deviceRot
    }

    // ------------------------------------------------------------------ UI

    private fun dpi(v: Float) = dp(v).roundToInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK) }
        root.setOnApplyWindowInsetsListener { v, ins ->
            v.setPadding(0, ins.systemWindowInsetTop, 0, ins.systemWindowInsetBottom); ins
        }

        // ---- top bar
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dpi(8f), dpi(8f), dpi(8f), dpi(14f))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x99000000.toInt(), 0x00000000))
        }
        val seg = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply { cornerRadius = dp(18f); setColor(0xFF2A2A2A.toInt()) }
        }
        for (f in Fmt.values()) {
            val c = Chip(this, f.label).apply { setOnClickListener { setFormat(f, true) } }
            fmtChips[f] = c; seg.addView(c)
        }
        top.addView(seg)
        segFmt = seg
        top.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        gridChip = Chip(this, "#").apply { setOnClickListener { on = !on; this@MainActivity.overlay.grid = on; prefs.edit().putBoolean("grid", on).apply() } }
        histChip = Chip(this, "▟").apply { setOnClickListener { on = !on; hist.visibility = if (on) View.VISIBLE else View.GONE; prefs.edit().putBoolean("hist", on).apply() } }
        levelChip = Chip(this, "⊖").apply { setOnClickListener { on = !on; this@MainActivity.overlay.level = on; prefs.edit().putBoolean("level", on).apply() } }
        for (c in listOf(gridChip, histChip, levelChip)) {
            top.addView(c, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dpi(6f) })
        }

        // ---- preview
        val sw = resources.displayMetrics.widthPixels
        val pv = FrameLayout(this)
        texture = TextureView(this)
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) { openCamera() }
            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
        }
        pv.addView(texture, FrameLayout.LayoutParams(-1, -1))
        overlay = OverlayView(this)
        pv.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        hist = HistogramView(this)
        pv.addView(hist, FrameLayout.LayoutParams(dpi(132f), dpi(72f)).apply { leftMargin = dpi(8f); topMargin = dpi(62f) })
        countdown = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 96f; gravity = Gravity.CENTER; setShadowLayer(12f, 0f, 0f, Color.BLACK)
        }
        pv.addView(countdown, FrameLayout.LayoutParams(-1, -1))
        pv.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        previewBox = pv
        sideReadout = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 15f; setShadowLayer(6f, 0f, 0f, Color.BLACK)
            typeface = android.graphics.Typeface.MONOSPACE; visibility = View.GONE; maxLines = 1
        }
        pv.addView(sideReadout, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        val bottomOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        focusSeek = SeekBar(this).apply {
            max = 1000; visibility = View.GONE
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, u: Boolean) { if (u) cam.manualFocus(focusFromSeek(p)) }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        bottomOverlay.addView(focusSeek, LinearLayout.LayoutParams(-1, dpi(36f)))
        readout = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 15f; gravity = Gravity.CENTER
            setShadowLayer(6f, 0f, 0f, Color.BLACK); typeface = android.graphics.Typeface.MONOSPACE
            setPadding(0, dpi(2f), 0, dpi(4f))
        }
        bottomOverlay.addView(readout)
        moduleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        cam.modules.forEachIndexed { i, m ->
            val c = Chip(this, m.label).apply { setOnClickListener { switchModule(i) }; textSize = 13f }
            moduleRow.addView(c, LinearLayout.LayoutParams(-2, dpi(36f)).apply { leftMargin = dpi(3f); rightMargin = dpi(3f) })
        }
        wbDial = DialView(this, getString(R.string.dial_wb), true).apply {
            format = { "${it.toInt()}K" }
            isMajor = { it.toInt() % 1000 == 0 }
            setValues(DoubleArray(81) { 2000.0 + it * 100 }, 5500.0)
            onManual = { v -> cam.setKelvin(v.toInt()); refreshChips() }
            onAuto = { cam.setKelvin(null); refreshChips() }
            visibility = View.GONE
            alpha = 0.92f
        }
        bottomOverlay.addView(wbDial, LinearLayout.LayoutParams(-1, dpi(46f)).apply { bottomMargin = dpi(6f) })
        zoomDial = DialView(this, getString(R.string.dial_zoom), false).apply {
            translucent = true
            badgeText = "1×"
            format = { z -> if (z < 9.95) String.format(Locale.US, "%.1f×", z) else "${z.roundToInt()}×" }
            isMajor = { z -> abs(log2(z) - log2(z).roundToInt()) < 0.02 }
            onManual = { v -> zoomFromDial = true; setZoom(v.toFloat()); zoomFromDial = false }
            onAuto = { setZoom(1f) }
        }
        bottomOverlay.addView(zoomDial, LinearLayout.LayoutParams(-1, dpi(40f)).apply { bottomMargin = dpi(6f) })
        zoomHome = bottomOverlay
        pv.addView(bottomOverlay, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        val side = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.END }
        afChip = Chip(this, "").apply { setOnClickListener { cycleFocus() } }
        meterChip = Chip(this, "").apply { setOnClickListener {
            tapMeter = false
            metering = Metering.values()[(metering.ordinal + 1) % Metering.values().size]
            Toast.makeText(this@MainActivity, when (metering) {
                Metering.MATRIX -> getString(R.string.meter_matrix_hint)
                Metering.CENTER -> getString(R.string.meter_center_hint)
                Metering.SPOT -> getString(R.string.meter_spot_hint)
                Metering.HIGHLIGHT -> getString(R.string.meter_hl_hint)
            }, Toast.LENGTH_SHORT).show()
            refreshChips()
        } }
        wbChip = Chip(this, "").apply {
            setOnClickListener {
                if (cam.wbKelvin != null) { cam.setKelvin(null); wbDial.setAuto(); wbDial.visibility = View.GONE; refreshChips() }
                else setWb(Wb.values()[(wb.ordinal + 1) % Wb.values().size])
            }
            longPress = true
            setOnLongClickListener {
                wbDial.visibility = if (wbDial.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); true
            }
        }
        bktChip = Chip(this, "").apply {
            setOnClickListener { prefs.edit().putBoolean("bkt", !prefs.getBoolean("bkt", false)).apply(); refreshChips() }
            longPress = true
            setOnLongClickListener { askBracket(); true }
        }
        snapChip = Chip(this, "📷").apply { setOnClickListener { cam.snapshot(deviceRot) } }
        vqChip = Chip(this, "").apply { setOnClickListener {
            if (cam.recording) return@setOnClickListener
            var q = (settings.videoQuality + 1) % 3
            if (q == 1 && !cam.module.has60) q = 2 // 60 fps is not offered to apps on every lens
            settings.videoQuality = q
            cam.videoQuality = settings.videoQuality
            refreshChips(); openCamera()
        } }
        stabChip = Chip(this, getString(R.string.stab_short)).apply {
            setOnClickListener {
                if (cam.recording) return@setOnClickListener
                val key = if (videoMode) "stab" else "ois"
                prefs.edit().putBoolean(key, !prefs.getBoolean(key, true)).apply()
                cam.videoStab = prefs.getBoolean("stab", true); cam.photoOis = prefs.getBoolean("ois", true)
                refreshChips()
                // the phone takes video stabilisation when the session is made, a later request may be ignored
                if (videoMode) openCamera() else cam.refresh()
            }
            longPress = true
            setOnLongClickListener { if (!videoMode && !cam.recording) askStab(); true }
        }
        stackChip = Chip(this, getString(R.string.stack_short)).apply {
            setOnClickListener {
                val on = !prefs.getBoolean("stack", false)
                prefs.edit().putBoolean("stack", on).apply()
                if (on && !prefs.getBoolean("stackHint", false)) {
                    prefs.edit().putBoolean("stackHint", true).apply()
                    android.app.AlertDialog.Builder(this@MainActivity).setTitle(getString(R.string.stack_short))
                        .setMessage(getString(R.string.stack_hint)).setPositiveButton("OK", null).show()
                }
                refreshChips()
            }
            longPress = true
            setOnLongClickListener { askStack(); true }
        }
        profChip = Chip(this, "").apply {
            setOnClickListener { nextProfile() }
            longPress = true
            setOnLongClickListener { profileMenu(); true }
        }
        micChip = Chip(this, getString(R.string.mic_short)).apply { setOnClickListener {
            if (cam.recording) return@setOnClickListener
            prefs.edit().putBoolean("mic", !prefs.getBoolean("mic", true)).apply(); refreshChips()
        } }
        timerChip = Chip(this, "").apply {
            setOnClickListener { timer = when (timer) { 0 -> 3; 3 -> 10; else -> 0 }; refreshChips() }
            longPress = true
            setOnLongClickListener { askTimer(); true }
        }
        for (c in listOf(afChip, meterChip, wbChip, timerChip, bktChip, profChip, stackChip, vqChip, stabChip, micChip, snapChip)) {
            // small squares: they turn with the phone like the other round buttons
            c.bgAlpha = 180; c.maxLines = 2
            c.setPadding(dpi(3f), dpi(3f), dpi(3f), dpi(3f))
            c.setAutoSizeTextTypeUniformWithConfiguration(6, 11, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            side.addView(c, LinearLayout.LayoutParams(dpi(40f), dpi(40f)).apply { bottomMargin = dpi(5f) })
        }
        snapChip.setAutoSizeTextTypeUniformWithConfiguration(14, 20, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        for (c in listOf(afChip, meterChip, wbChip, timerChip, bktChip, profChip, stackChip, stabChip, micChip, snapChip)) c.maxLines = 1 // no word splitting
        pv.addView(side, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.TOP).apply { topMargin = dpi(62f); rightMargin = dpi(8f) })

        val gd = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent): Boolean { tapPreview(e.x, e.y); return true }
            override fun onDoubleTap(e: MotionEvent): Boolean { resetFocus(); return true }
            override fun onLongPress(e: MotionEvent) {
                aeLock = !aeLock
                overlay.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                updateReadout()
            }
        })
        val sgd = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean { setZoom(cam.userZoom * d.scaleFactor); return true }
        })
        overlay.setOnTouchListener { _, e ->
            sgd.onTouchEvent(e)
            if (sgd.isInProgress || e.pointerCount > 1) true else gd.onTouchEvent(e)
        }
        root.addView(pv, LinearLayout.LayoutParams(sw, sw * 4 / 3))

        // ---- controls
        val ctl = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }

        evDial = DialView(this, getString(R.string.dial_ev), false).apply {
            badgeText = "0"
            format = { Fmt3.ev(it) }
            isMajor = { abs(it - it.roundToInt()) < 1e-6 }
            setValues(DoubleArray(19) { (it - 9) / 3.0 }, 0.0)
            onManual = { v -> ev = v; cam.evComp = v; if (videoMode) cam.refresh(); recompute() }
            onAuto = { ev = 0.0; cam.evComp = 0.0; setManual(0.0); if (videoMode) cam.refresh(); recompute() }
        }
        sDial = DialView(this, getString(R.string.lbl_shutter), true).apply {
            format = { Fmt3.shutter(it) }
            isMajor = { abs(log2(it) - log2(it).roundToInt()) < 0.02 }
            onManual = { v -> manualT = v; recompute() }
            onAuto = { manualT = null; recompute() }
        }
        isoDial = DialView(this, "ISO", true).apply {
            format = { Fmt3.iso(it) }
            isMajor = { abs(log2(it / 100) - log2(it / 100).roundToInt()) < 0.02 }
            onManual = { v -> manualIso = v; recompute() }
            onAuto = { manualIso = null; recompute() }
        }
        dialBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (d in listOf(sDial, isoDial, evDial)) {
            dialBox.addView(d, LinearLayout.LayoutParams(-1, dpi(44f)).apply { topMargin = dpi(2f) })
        }
        ctl.addView(dialBox)

        ctl.addView(moduleRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(8f) })

        val bottom = FrameLayout(this)
        thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply { cornerRadius = dp(10f); setColor(0xFF2A2A2A.toInt()) }
            clipToOutline = true
            setOnClickListener { openLast() }
        }
        bottom.addView(thumb, FrameLayout.LayoutParams(dpi(56f), dpi(56f), Gravity.CENTER_VERTICAL or Gravity.START).apply { leftMargin = dpi(24f) })
        shutterBtn = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(Color.WHITE); setStroke(dpi(5f), 0xFF777777.toInt())
            }
        }
        setupShutter()
        bottom.addView(shutterBtn, FrameLayout.LayoutParams(dpi(76f), dpi(76f), Gravity.CENTER))
        val edit = Chip(this, "⚙").apply { textSize = 20f; setPadding(0, 0, 0, 0); setOnClickListener { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) } }
        recBtn = View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xFFE53935.toInt()); setStroke(dpi(3f), 0xFF777777.toInt()) }
            contentDescription = getString(R.string.photo_video)
            setOnClickListener { togglePhotoVideo() }
        }
        // between the thumbnail and the shutter
        bottom.addView(recBtn, FrameLayout.LayoutParams(dpi(38f), dpi(38f), Gravity.CENTER).apply { rightMargin = dpi(69f) })
        modeChip = Chip(this, "").apply { textSize = 20f; setPadding(0, 0, 0, 0); setOnClickListener { setVideoMode(!videoMode) } }
        val rightRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        rightRow.addView(modeChip, LinearLayout.LayoutParams(dpi(52f), dpi(52f)).apply { rightMargin = dpi(10f) })
        rightRow.addView(edit, LinearLayout.LayoutParams(dpi(52f), dpi(52f)))
        bottom.addView(rightRow, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_VERTICAL or Gravity.END).apply { rightMargin = dpi(16f) })
        ctl.addView(bottom, LinearLayout.LayoutParams(-1, 0, 1f))

        root.addView(ctl, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        root.post { applyUiRotation(); refreshZoom() }

        gridChip.on = prefs.getBoolean("grid", true); overlay.grid = gridChip.on
        histChip.on = prefs.getBoolean("hist", true); hist.visibility = if (histChip.on) View.VISIBLE else View.GONE
        levelChip.on = prefs.getBoolean("level", true); overlay.level = levelChip.on
        setFormat(fmt, false)
        refreshModules()
        buildProfileRow()
        rotating.clear()
        rotating += fmtChips.values; rotating += listOf(gridChip, histChip, levelChip, afChip, meterChip, wbChip, timerChip, bktChip, profChip, stackChip, vqChip, stabChip, micChip, snapChip, thumb, modeChip, edit, hist, countdown)
        for (i in 0 until moduleRow.childCount) rotating += moduleRow.getChildAt(i)
    }

    private fun buildProfileRow() {
        if (!::profChip.isInitialized) return
        profChip.text = prof.displayName(this)
    }

    private fun selectProfile(i: Int) { profIdx = i; store.selected = i; buildProfileRow(); applyProfile(true) }

    /** tap: next shown profile */
    private fun nextProfile() {
        val shown = profiles.indices.filter { profiles[it].visible }
        if (shown.isEmpty()) return
        selectProfile(shown[(shown.indexOf(profIdx) + 1) % shown.size])
    }

    /** long press: pick, edit or add a profile */
    private fun profileMenu() {
        val shown = profiles.indices.filter { profiles[it].visible }
        val items = shown.map { (if (it == profIdx) "● " else "○ ") + profiles[it].displayName(this) } +
            listOf("✎ " + getString(R.string.edit) + ": " + prof.displayName(this), getString(R.string.add_profile))
        android.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.s_profiles))
            .setItems(items.toTypedArray()) { _, w ->
                when {
                    w < shown.size -> selectProfile(shown[w])
                    w == shown.size -> editProfile(profIdx)
                    else -> editProfile(-1)
                }
            }.show()
    }

    private fun editProfile(i: Int) {
        startActivity(Intent(this, ProfileEditorActivity::class.java)
            .putExtra("index", i)
            .putExtra("limits", cam.module.let { doubleArrayOf(it.tMin, it.tMax, it.isoMin, it.isoMax) })
            // a profile serves every lens: the line may not leave what the widest one can do
            .putExtra("hard", cam.modules.filter { !it.front }.let { ms ->
                val b = ms.map { it.allowBoost }; ms.forEach { it.allowBoost = true }
                val r = doubleArrayOf(max(ms.minOf { it.tMin }, 1 / 16000.0), ms.maxOf { it.tMax }, ms.minOf { it.isoMin }, ms.maxOf { it.isoMax })
                ms.forEachIndexed { i, m -> m.allowBoost = b[i] }; r
            }))
    }

    /** what the profile set and the user then changed; kept across restarts while the profile stays the same */
    private fun profSig() = prof.let { "$profIdx|${it.displayName(this)}|${it.points}|${it.ev}|${it.metering}|${it.wb}" }

    private fun saveShooting() {
        if (!::readout.isInitialized) return
        prefs.edit()
            .putString("st_sig", profSig())
            .putFloat("st_ev", ev.toFloat())
            .putFloat("st_t", (manualT ?: -1.0).toFloat())
            .putFloat("st_iso", (manualIso ?: -1.0).toFloat())
            .putString("st_meter", metering.name)
            .putString("st_wb", wb.name)
            .putInt("st_k", cam.wbKelvin ?: -1)
            .putInt("st_timer", timer)
            .putFloat("st_zoom", cam.userZoom)
            .apply()
    }

    private fun restoreShooting() {
        if (!::readout.isInitialized || prefs.getString("st_sig", null) != profSig()) return
        ev = prefs.getFloat("st_ev", 0f).toDouble(); cam.evComp = ev; evDial.setManual(ev)
        metering = runCatching { Metering.valueOf(prefs.getString("st_meter", "")!!) }.getOrDefault(metering)
        runCatching { Wb.valueOf(prefs.getString("st_wb", "")!!) }.getOrNull()?.let { setWb(it) }
        prefs.getInt("st_k", -1).takeIf { it > 0 }?.let { k -> cam.setKelvin(k); wbDial.setManual(k.toDouble()) }
        timer = prefs.getInt("st_timer", 0)
        manualT = prefs.getFloat("st_t", -1f).takeIf { it > 0 }?.toDouble()
        manualIso = prefs.getFloat("st_iso", -1f).takeIf { it > 0 }?.toDouble()
        refreshDials(); refreshChips(); recompute()
        setZoom(prefs.getFloat("st_zoom", 1f))
    }

    private fun applyProfile(fromTap: Boolean) {
        if (!::readout.isInitialized) return
        val p = prof
        ev = p.ev
        metering = p.metering
        setWb(p.wb)
        p.format?.let { setFormat(it, false) }
        manualT = null; manualIso = null
        evDial.setManual(ev); sDial.setAuto(); isoDial.setAuto()
        refreshChips(); recompute()
        if (fromTap) Toast.makeText(this, getString(R.string.profile_toast, p.displayName(this)), Toast.LENGTH_SHORT).show()
    }

    private fun setFormat(f: Fmt, save: Boolean) {
        fmt = f
        fmtChips.forEach { (k, c) -> c.on = k == f }
        if (save) prefs.edit().putString("fmt", f.name).apply()
        if (::zoomDial.isInitialized) { if (f == Fmt.RAW) setZoom(1f) else refreshZoom() }
        if (::isoDial.isInitialized) { refreshDials(); recompute() }
    }

    /** digital zoom: crops JPG and video; a DNG always keeps the whole sensor, so plain RAW has none */
    private fun setZoom(z: Float) {
        val max = cam.module.userZoomMax
        val nz = if (!zoomAllowed()) 1f else z.coerceIn(1f, max)
        if (abs(nz - cam.userZoom) >= 0.005f) { cam.userZoom = nz; cam.refresh() }
        if (!zoomFromDial) zoomDial.setManual(nz.toDouble())
        refreshZoom()
    }

    private var zoomValuesFor: Module? = null

    private fun zoomAllowed() = videoMode || fmt != Fmt.RAW

    private fun refreshZoom() {
        val m = cam.module
        if (zoomValuesFor !== m) {
            zoomValuesFor = m
            val n = (6 * log2(m.userZoomMax.toDouble())).roundToInt().coerceAtLeast(1)
            zoomDial.setValues(DoubleArray(n + 1) { 2.0.pow(it / 6.0) }, cam.userZoom.toDouble())
        }
        zoomDial.visibility = if (zoomAllowed() && m.userZoomMax > 1.05f) View.VISIBLE else View.INVISIBLE
    }

    private fun setWb(w: Wb) { wb = w; cam.setWb(w.mode); if (::wbChip.isInitialized) refreshChips() }

    private fun refreshChips() {
        wbChip.text = cam.wbKelvin?.let { "${it}K" } ?: wb.label(this)
        wbChip.on = cam.wbKelvin != null
        val bkt = prefs.getBoolean("bkt", false)
        bktChip.text = if (bkt) "BKT ${prefs.getInt("bktN", 3)}×±${Fmt3.ev(prefs.getFloat("bktS", 1f).toDouble()).trimStart('+')}" else "BKT"
        bktChip.on = bkt
        bktChip.visibility = if (videoMode) View.GONE else View.VISIBLE
        snapChip.visibility = if (videoMode) View.VISIBLE else View.GONE
        for (c in listOf(vqChip, micChip)) c.visibility = snapChip.visibility
        stabChip.visibility = View.VISIBLE
        vqChip.text = when (settings.videoQuality) { 0 -> "4K\n30"; 1 -> if (cam.module.has60) "1080\n60" else "1080\n30"; else -> "1080\n30" }
        stabChip.on = prefs.getBoolean(if (videoMode) "stab" else "ois", true)
        stabChip.longPress = !videoMode
        recBtn.visibility = if (videoMode) View.GONE else View.VISIBLE
        micChip.on = prefs.getBoolean("mic", true)
        meterChip.visibility = if (videoMode) View.GONE else View.VISIBLE
        profChip.visibility = if (videoMode) View.GONE else View.VISIBLE
        stackChip.visibility = profChip.visibility
        stackChip.on = prefs.getBoolean("stack", false)
        modeChip.text = if (videoMode) "📷" else "🎬"
        timerChip.text = if (timer == 0) getString(R.string.timer_off) else getString(R.string.timer_s, timer)
        afChip.text = when {
            cam.isManualFocus -> "MF"
            afLocked -> "AF●"
            else -> "AF-C"
        }
        meterChip.text = if (tapMeter) getString(R.string.tap_meter) else metering.label(this)
        overlay.spotMode = metering == Metering.SPOT || tapMeter
        updateReadout()
    }

    private fun refreshModules() {
        for (i in 0 until moduleRow.childCount) (moduleRow.getChildAt(i) as Chip).on = i == moduleIdx
    }

    private fun switchModule(i: Int) {
        if (i == moduleIdx || shooting) return
        if (cam.photoVideo) { Toast.makeText(this, getString(R.string.rec_no_switch), Toast.LENGTH_SHORT).show(); return }
        moduleIdx = i
        prefs.edit().putInt("module", i).apply()
        refreshModules()
        afLocked = false; focusSeek.visibility = View.GONE; overlay.hideFocus()
        spotX = 0.5f; spotY = 0.5f; tapMeter = false
        cam.userZoom = 1f
        openCamera()
        refreshZoom()
    }

    /** keeps the preview's proportions when the stream is not exactly the shape of the view (crops instead of stretching) */
    private fun fitPreview() {
        val ps = cam.previewSize ?: return
        val vw = texture.width.toFloat(); val vh = texture.height.toFloat()
        if (vw <= 0 || vh <= 0) { texture.post { fitPreview() }; return }
        val buf = min(ps.width, ps.height).toFloat() / max(ps.width, ps.height) // portrait width / height
        val view = vw / vh
        val mx = android.graphics.Matrix()
        if (buf > view) mx.setScale(buf / view, 1f, vw / 2, vh / 2) else mx.setScale(1f, view / buf, vw / 2, vh / 2)
        texture.setTransform(mx)
    }

    private fun onModuleOpened(m: Module) {
        fitPreview()
        refreshDials(); refreshChips()
        if (!videoMode && fmt != Fmt.JPEG && !cam.rawAvailable) Toast.makeText(this, getString(R.string.raw_unavailable), Toast.LENGTH_SHORT).show()
        cam.setPreviewExposure(shot)
    }

    // ------------------------------------------------------------------ focus

    private var afLocked = false

    private fun tapPreview(x: Float, y: Float) {
        val nx = x / overlay.width; val ny = y / overlay.height
        spotX = nx; spotY = ny
        tapMeter = true; aeLock = false
        overlay.showFocus(x, y)
        if (!cam.isManualFocus) { cam.tapFocus(nx, ny); afLocked = true; refreshChips() }
    }

    private fun resetFocus() {
        afLocked = false; spotX = 0.5f; spotY = 0.5f; tapMeter = false
        overlay.hideFocus(); focusSeek.visibility = View.GONE
        cam.continuousFocus(); refreshChips()
    }

    private fun cycleFocus() {
        when {
            cam.isManualFocus -> resetFocus()
            else -> {
                val m = cam.module
                if (m.minFocus <= 0f) { Toast.makeText(this, getString(R.string.fixed_focus), Toast.LENGTH_SHORT).show(); return }
                focusSeek.visibility = View.VISIBLE
                focusSeek.progress = seekFromFocus(cam.lastFocusDistance)
                cam.manualFocus(cam.lastFocusDistance)
                overlay.hideFocus(); afLocked = false
                refreshChips()
            }
        }
    }

    // slider left = infinity, right = closest; quadratic so far distances get more room
    private fun focusFromSeek(p: Int): Float { val s = p / 1000f; return s * s * cam.module.minFocus }
    private fun seekFromFocus(d: Float): Int = (sqrt((d / max(cam.module.minFocus, 0.01f)).coerceIn(0f, 1f)) * 1000).toInt()

    private fun onAf(st: Int) {
        if (!afLocked) return
        overlay.focusColor = when (st) {
            CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> 0xFF5CE07A.toInt()
            CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> 0xFFFF5050.toInt()
            else -> Color.WHITE
        }
    }

    // ------------------------------------------------------------------ exposure controls

    private fun shutterStops(): List<Double> {
        val m = cam.module
        val l = ArrayList<Double>()
        var e = ceil(log2(m.tMin) * 3) / 3
        while (2.0.pow(e) <= m.tMax * 1.01) { l += 2.0.pow(e); e += 1.0 / 3 }
        return l
    }

    private fun isoStops(): List<Double> {
        val m = cam.module
        val l = ArrayList<Double>()
        var s = ceil(log2(m.isoMin / 100) * 3) / 3
        while (100 * 2.0.pow(s) <= m.isoMax * 1.01) { l += 100 * 2.0.pow(s); s += 1.0 / 3 }
        return l
    }

    private fun refreshDials() {
        sDial.setValues(shutterStops().toDoubleArray(), manualT ?: shot.t)
        isoDial.setValues(isoStops().toDoubleArray(), manualIso ?: shot.iso)
        manualT?.let { sDial.setManual(it) }
        manualIso?.let { isoDial.setManual(it) }
    }

    private fun askTimer() {
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(if (timer > 0) timer.toString() else ""); hint = getString(R.string.seconds)
            setSelection(text.length)
        }
        android.app.AlertDialog.Builder(this).setTitle(getString(R.string.timer_title)).setView(input)
            .setPositiveButton("OK") { _, _ ->
                timer = input.text.toString().toIntOrNull()?.coerceIn(0, 3600) ?: 0
                refreshChips()
            }.setNegativeButton(getString(R.string.cancel), null).show()
        input.requestFocus()
    }

    // ------------------------------------------------------------------ metering

    private val lin = DoubleArray(256) { val c = it / 255.0; if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4) }
    private var meterBmp: Bitmap? = null
    private var px = IntArray(0)

    private val meterLoop = object : Runnable {
        override fun run() {
            ui.postDelayed(this, 120)
            if (!opened || !texture.isAvailable) return
            if (videoMode) { updateReadout(); return }
            // stills in between upset the preview frames: hold the exposure until the series is saved
            if (shooting || cam.busy > 0) { updateReadout(); return }
            val ts = texture.surfaceTexture?.timestamp ?: return
            if (ts == lastFrameTs) return
            val frameShot = cam.shotForFrame(ts) ?: return
            lastFrameTs = ts
            val w = 72; val h = 96
            val bmp = meterBmp ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { meterBmp = it }
            texture.getBitmap(bmp)
            if (px.size != w * h) px = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            meter(px, w, h, frameShot)
        }
    }

    private var lastFrameTs = 0L
    /** share of the metering frame at white: decides HDR frames in a stack */
    private var lastClip = 0f
    /** stops the brightest part of the planned shot lies above white (0 = nothing clips) */
    private var hdrStops = 0

    // gyro ring buffer: angular speed by sensor timestamp (same clock as camera frames)
    private val gyT = LongArray(1024); private val gyW = FloatArray(1024); private val gyZ = FloatArray(1024); private var gyN = 0
    private val gyro = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val x = e.values[0]; val y = e.values[1]; val z = e.values[2]
            synchronized(gyT) { val i = gyN % gyT.size; gyT[i] = e.timestamp; gyW[i] = sqrt(x * x + y * y + z * z); gyZ[i] = z; gyN++ }
        }
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    }

    /**
     * Typical angular speed of the hand (rad/s), null without gyro: the median over 1.2 … 0.4 s before now,
     * so the jolt of pressing the button does not count.
     */
    private fun handRate(): Double? = synchronized(gyT) {
        if (gyN < 20) return null
        val now = gyT[(gyN - 1 + gyT.size) % gyT.size]
        val v = ArrayList<Float>()
        for (k in 0 until min(gyN, gyT.size)) {
            val i = (gyN - 1 - k + gyT.size * 2) % gyT.size
            val t = gyT[i]
            if (t < now - 1_200_000_000L) break
            if (t <= now - 400_000_000L) v += gyW[i]
        }
        if (v.size < 10) null else { v.sort(); v[v.size / 2].toDouble() }
    }

    /** signed turn about the phone's Z axis (= the lens axis) from t0 to t1, radians; null without samples */
    private fun rollBetween(t0: Long, t1: Long): Double? = synchronized(gyT) {
        if (t1 == t0) return 0.0
        val a = min(t0, t1); val b = max(t0, t1)
        var sum = 0.0; var n = 0; var prevT = 0L
        val count = min(gyN, gyT.size)
        for (k in count - 1 downTo 0) {                       // oldest to newest
            val i = (gyN - 1 - k + gyT.size * 2) % gyT.size
            val t = gyT[i]
            if (t >= a && t <= b && prevT != 0L) { sum += gyZ[i] * (t - prevT) / 1e9; n++ }
            prevT = t
        }
        if (n < 2) null else if (t1 >= t0) sum else -sum
    }

    /** radians turned between two timestamps; null when the gyro has no samples there */
    private fun shakeBetween(t0: Long, t1: Long): Double? = synchronized(gyT) {
        var sum = 0.0; var n = 0
        val count = min(gyN, gyT.size)
        for (k in 0 until count) {
            val i = (gyN - 1 - k + gyT.size * 2) % gyT.size
            val t = gyT[i]
            if (t < t0 - 5_000_000) break
            if (t <= t1 + 5_000_000) { sum += gyW[i]; n++ }
        }
        if (n < 2) null else sum / n * (t1 - t0) / 1e9
    }
    private val METER_MAX = 0.42
    /** stops of EV the meter cannot show in the preview; they go onto the shot only */
    private fun extraEv() = max(0.0, log2(0.18 * 2.0.pow(ev) / METER_MAX))

    private fun meter(p: IntArray, w: Int, h: Int, prev: Shot) {
        val r = hist.r; val g = hist.g; val b = hist.b; val l = hist.l
        r.fill(0); g.fill(0); b.fill(0); l.fill(0)
        var sw = 0.0; var sy = 0.0
        var hi = 0; var lo = 0
        val sx = spotX * w; val syy = spotY * h
        for (y in 0 until h) for (x in 0 until w) {
            val c = p[y * w + x]
            val cr = (c shr 16) and 255; val cg = (c shr 8) and 255; val cb = c and 255
            val luma = (cr * 54 + cg * 183 + cb * 19) shr 8
            r[cr shr 2]++; g[cg shr 2]++; b[cb shr 2]++; l[luma shr 2]++
            if (luma >= 250) hi++
            if (luma <= 3) lo++
            val wt = if (tapMeter) {
                val dx = (x - sx) / w; val dy = (y - syy) / h
                exp(-(dx * dx + dy * dy) / 0.004)
            } else when (metering) {
                Metering.MATRIX, Metering.HIGHLIGHT -> {
                    val dx = (x - w / 2.0) / w; val dy = (y - h / 2.0) / h
                    1.0 + 1.5 * exp(-(dx * dx + dy * dy) * 6)
                }
                Metering.CENTER -> {
                    val dx = (x - w / 2.0) / w; val dy = (y - h / 2.0) / h
                    exp(-(dx * dx + dy * dy) * 18)
                }
                Metering.SPOT -> {
                    val dx = (x - sx) / w; val dy = (y - syy) / h
                    if (dx * dx + dy * dy < 0.0035) 1.0 else 0.0
                }
            }
            if (wt > 0) {
                val yl = 0.2126 * lin[cr] + 0.7152 * lin[cg] + 0.0722 * lin[cb]
                sw += wt; sy += wt * yl
            }
        }
        hist.clipHigh = hi > w * h / 100; hist.clipLow = lo > w * h / 50
        // how much the planned shot would clip: the preview may run darker than the shot (EV beyond the meter, caps)
        run {
            val ratio = (shot.t * shot.iso) / max(prev.t * prev.iso, 1e-9)
            val total = w * h; var acc = 0; var bin = 63
            // brightest 1 %: small lamps stay white anyway, it is not worth the noise of the whole frame
            while (bin > 0 && acc + l[bin] < total / 100) { acc += l[bin]; bin-- }
            val top = lin[(bin * 4 + 2).coerceIn(0, 255)] * ratio * (if (hi > total / 50) 2.0 else 1.0)
            hdrStops = if (top <= 0.9) 0 else ceil(log2(top / 0.9)).toInt().coerceIn(1, 2)
            lastClip = hi.toFloat() / total
        }
        if (hist.visibility == View.VISIBLE) hist.invalidate()
        if (aeLock || sw <= 0) { updateReadout(); return }
        val meas = max(sy / sw, 0.0005)
        // Matrix: protect highlights a bit when many pixels clip
        val clipBias = if (!tapMeter && metering == Metering.MATRIX && hi > w * h / 20) -0.5 else 0.0
        // the meter only aims at a brightness the preview can show; EV beyond that is added to the shot
        // (recompute), otherwise a clipped frame and an unreachable target make it swing up and down
        val target = min(0.18 * 2.0.pow(ev + clipBias), METER_MAX)
        var stops = log2(target / meas)
        if (meas > 0.85) stops = min(stops, -1.0) // saturated: walk down fast
        if (metering == Metering.HIGHLIGHT && !tapMeter) {
            // keep the brightest 0.5% of the frame just under white
            val total = w * h; var acc = 0; var bin = 63
            while (bin > 0 && acc + l[bin] < total / 200) { acc += l[bin]; bin-- }
            val pLuma = (bin * 4 + 2).coerceIn(1, 255)
            val stopsHi = if (hi > total / 250) -0.6 else log2(lin[232] / lin[pLuma])
            stops = min(stops, stopsHi + ev)
        }
        stops = stops.coerceIn(-3.0, 3.0)
        val needLog = ln(prev.t * prev.iso) + stops * ln(2.0)
        val diff = needLog - logE
        // dead band of ~1/5 stop, then a damped step: the frame's real exposure is known, so no overshoot
        if (abs(diff) > 0.14) {
            logE += diff * 0.6
            recompute()
        } else updateReadout()
    }

    /** From the scene estimate decide the capture settings and drive the preview with them. */
    private fun recompute() {
        val m = cam.module
        val extra = if (manualT != null && manualIso != null) 0.0 else extraEv()
        val e = exp(logE) * 2.0.pow(extra)
        val mt = manualT; val mi = manualIso
        val pts = Program.clampTo(prof.points, m.tMin, m.tMax, m.isoMin, m.isoMax)
        val res: Pair<PPoint, Double> = when {
            mt != null && mi != null -> PPoint(mt, mi) to log2(e / (mt * mi))
            mt != null -> {
                val lo = max(pts.first().iso, m.isoMin); val hi = min(pts.last().iso, m.isoMax)
                val iso = (e / mt).coerceIn(lo, hi)
                PPoint(mt, iso) to log2(e / (mt * iso))
            }
            mi != null -> {
                val lo = pts.first().t; val hi = pts.last().t
                val t = (e / mi).coerceIn(lo, hi)
                PPoint(t, mi) to log2(e / (t * mi))
            }
            else -> Program.solve(pts, e)
        }
        shot = Shot(res.first.t, res.first.iso)
        offStops = res.second
        // the preview stays at the exposure the meter works with
        var pi = shot.iso / 2.0.pow(extra); var pt = shot.t
        if (pi < m.isoMin) { pt *= pi / m.isoMin; pi = m.isoMin }
        cam.setPreviewExposure(Shot(pt, pi))
        if (manualT == null) sDial.follow(shot.t)
        if (manualIso == null) isoDial.follow(shot.iso)
        updateReadout()
    }

    private fun updateReadout() {
        if (!::readout.isInitialized) return
        if (videoMode) {
            val v = cam.videoShot
            val q = "${if (cam.videoSize.width >= 3840) "4K" else "${cam.videoSize.height}p"} ${cam.videoFps}"
            val t = if (cam.recording) {
                val sec = (System.currentTimeMillis() - recStart) / 1000
                "● %02d:%02d   ".format(sec / 60, sec % 60)
            } else ""
            readout.text = t + q + (v?.let { "   ${Fmt3.shutter(it.t)}  ISO ${Fmt3.iso(it.iso)}" } ?: "") + (if (ev != 0.0) "   EV${Fmt3.ev(ev)}" else "")
            readout.setTextColor(if (cam.recording) 0xFFFF5050.toInt() else Color.WHITE)
            sideReadout.text = readout.text; sideReadout.setTextColor(readout.currentTextColor)
            overlay.setBusy(cam.busy > 0, null)
            return
        }
        val sb = StringBuilder()
        if (cam.photoVideo) { val sec = cam.recMs / 1000; sb.append("● %02d:%02d   ".format(sec / 60, sec % 60)) }
        sb.append(Fmt3.shutter(shot.t)).append("   ISO ").append(Fmt3.iso(shot.iso))
        if (ev != 0.0) sb.append("   EV").append(Fmt3.ev(ev))
        if (abs(offStops) >= 0.3) sb.append("   ").append(if (offStops > 0) getString(R.string.dark) + " " else getString(R.string.bright) + " ").append(Fmt3.ev(-offStops))
        if (aeLock) sb.append("   AE-L")
        val busy = cam.busy
        val st = cam.stackTotal
        overlay.setBusy(busy > 0, if (st > 0) { val got = cam.seriesCount.get(); if (got >= st) "…" else "${got + 1}/$st" } else null)
        if (shooting) sb.append("   ● ").append(cam.seriesCount.get())
        else if (busy > 0) sb.append("   ⏳").append(busy)
        readout.text = sb
        sideReadout.text = sb
        readout.setTextColor(if (abs(offStops) >= 0.3 || cam.photoVideo) 0xFFFF7070.toInt() else Color.WHITE)
        sideReadout.setTextColor(readout.currentTextColor)
    }

    // ------------------------------------------------------------------ shooting

    private var pressAt = 0L
    private val holdStart = Runnable {
        if (timer == 0 && cam.canShootBesideVideo(fmt)) {
            shooting = true
            cam.seriesCount.set(0); cam.startHold(shot, fmt, deviceRot)
            shutterBtn.scaleX = 0.85f; shutterBtn.scaleY = 0.85f
        }
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun setupShutter() {
        shutterBtn.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    pressAt = System.currentTimeMillis()
                    v.alpha = 0.7f
                    if (!videoMode) ui.postDelayed(holdStart, 450)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.alpha = 1f; v.scaleX = 1f; v.scaleY = 1f
                    ui.removeCallbacks(holdStart)
                    if (shooting) { cam.stopHold(); shooting = false }
                    else if (e.actionMasked == MotionEvent.ACTION_UP) shoot()
                }
            }
            true
        }
    }

    private fun shoot() {
        if (!opened) return
        if (videoMode) { toggleRecording(); return }
        if (timer > 0) {
            var left = timer
            val tick = object : Runnable {
                override fun run() {
                    if (left == 0) { countdown.text = ""; fire(); return }
                    countdown.text = "$left"; left--
                    ui.postDelayed(this, 1000)
                }
            }
            ui.post(tick)
        } else if (shot.t >= LONG_EXPOSURE) {
            // let the phone settle after the finger leaves the button
            ui.postDelayed({ fire() }, 300)
        } else fire()
    }

    /** Stab on a lens that may not have (or not obey) its own stabiliser: long handheld shots go through the stack */
    private fun softStab() = prefs.getBoolean("ois", true) && prefs.getBoolean("stabSoft", !IS_NUBIA)

    private fun askStab() {
        val items = arrayOf(getString(R.string.off), getString(R.string.stab_lens), getString(R.string.stab_lens_soft))
        val cur = if (!prefs.getBoolean("ois", true)) 0 else if (softStab()) 2 else 1
        android.app.AlertDialog.Builder(this).setTitle(getString(R.string.stab_short))
            .setSingleChoiceItems(items, cur) { d, w ->
                prefs.edit().putBoolean("ois", w > 0).apply()
                if (w > 0) prefs.edit().putBoolean("stabSoft", w == 2).apply()
                cam.photoOis = w > 0
                cam.refresh(); refreshChips(); d.dismiss()
                if (w == 2) Toast.makeText(this, getString(R.string.stab_soft_hint), Toast.LENGTH_LONG).show()
            }.show()
    }

    private data class StackPlan(val frame: Shot, val n: Int, val extra: Double, val nShort: Int = 0, val gain: Float = 1f)

    /**
     * HDR the way HDR+ does it: when the shot would clip, every frame is exposed that many stops darker so the
     * highlights stay below white, more frames make up for the darker shadows, and BaselineExposure brings the
     * brightness back. No mixing of different exposures, so nothing to misplace around bright light.
     */
    private fun StackPlan.withHdr(): StackPlan {
        if (!prefs.getBoolean("stackHdr", true) || hdrStops == 0) return this
        val m = cam.module
        val k = (1 shl hdrStops).toDouble()
        var t = frame.t / k; var iso = frame.iso
        if (t < m.tMin) { iso = max(m.isoMin, iso * t / m.tMin); t = m.tMin }
        val gotK = frame.t * frame.iso / (t * iso)
        val more = min(STACK_MAX, max(n, min((n * k).toInt(), max(prefs.getInt("stackAutoMax", 24) * 2, prefs.getInt("stackAutoMax", 24)))))
        // darker frames: more of them, so the series still gathers the same light
        val nn = if (prefs.getInt("stackN", 0) > 0) min(STACK_MAX, (n * gotK).roundToInt()) else more
        return copy(frame = Shot(t, iso), n = nn, extra = extra + log2(gotK))
    }

    /** frames for a handheld stack, or null when the shutter is short enough for one frame */
    /** [soft]: the stack stands in for a stabiliser, so the Stack menu does not count and a tripod shoots one real frame */
    private fun stackPlan(soft: Boolean = false): StackPlan? {
        val m = cam.module
        val t = shot.t; val iso = shot.iso
        val zoom = if (zoomAllowed()) cam.userZoom else 1f
        val eq = (m.eqFocal * zoom).coerceAtLeast(10f)
        // frame length from the hand's own shake: blur within ~1.2 px; OIS takes a good part of it
        val rate = handRate()
        if (soft && rate != null && rate < 0.004) return null
        val pixAngle = 34.6 / eq / m.activeArray.width()
        // elsewhere a listed stabiliser may do nothing for this app: do not lean on it
        val ois = IS_NUBIA && m.listsOis && prefs.getBoolean("ois", true)
        val sharpT = if (rate != null) (2.0 * pixAngle * (if (ois) 3.0 else 1.0) / max(rate, 0.003)).coerceIn(1 / 60.0, 1 / 8.0)
            else (1.5 / eq).coerceIn(1 / 60.0, 1 / 20.0)
        // a frame must reach its brightness within the sensor's own ISO: shorter ones get pushed digitally and
        // turn noisy. Noise costs more than a little blur, so the sharp length may be stretched up to 4x for that.
        val brightT = t * iso / m.isoRange.upper
        val safe = max(sharpT, min(brightT, sharpT * 4)).coerceAtMost(1 / 4.0)
        val setN = if (soft) 0 else prefs.getInt("stackN", 0); val setT = if (soft) 0.0 else prefs.getFloat("stackT", 0f).toDouble()
        if (setN == 0 && setT == 0.0 && t <= safe * 1.25) return null
        val tf0 = if (setT > 0) setT else min(safe, t / max(setN, 1))
        val autoMax = prefs.getInt("stackAutoMax", 24)
        val n = if (setN > 0) setN else ceil(t / tf0).toInt().coerceIn(2, autoMax)
        val tf = if (setT > 0) setT else min(tf0, t / n).coerceAtLeast(m.tMin)
        // every frame as bright as the wanted shot through real (analog) ISO: pushing low-ISO frames
        // later by BaselineExposure lifts their read noise and the shadows get dirty
        var isoF = t * iso / tf
        isoF = isoF.coerceIn(m.isoMin, m.isoRange.upper.toDouble())
        val extra = log2(t * iso / (tf * isoF)).coerceAtLeast(0.0)
        return StackPlan(Shot(tf, isoF), n, extra).let { if (soft) it else it.withHdr() }
    }

    private fun askStack() {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dpi(18f), dpi(8f), dpi(18f), 0) }
        /** a row of choices; the last chip of a row with [custom] asks for any value and shows it */
        fun row(title: String, labels: List<String>, sel: Int, custom: ((Chip) -> Unit)? = null, pick: (Int) -> Unit) {
            col.addView(TextView(this).apply { text = title; setTextColor(Color.WHITE); textSize = 15f; setPadding(0, dpi(10f), 0, dpi(6f)) })
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val chips = labels.mapIndexed { i, l -> Chip(this, l).apply { textSize = 13f; on = i == sel } }
            chips.forEachIndexed { i, c ->
                c.setOnClickListener {
                    if (custom != null && i == chips.size - 1) custom(c)
                    chips.forEachIndexed { j, o -> o.on = j == i }
                    if (custom == null || i < chips.size - 1) pick(i)
                }
                r.addView(c, LinearLayout.LayoutParams(-2, dpi(36f)).apply { rightMargin = dpi(6f) })
            }
            col.addView(HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false; addView(r)
                post { chips.getOrNull(sel)?.let { c -> smoothScrollTo(max(0, c.left - dpi(20f)), 0) } }
            })
        }
        fun ask(chip: Chip, initial: String, parse: (String) -> String?) {
            val input = EditText(this).apply { setText(initial); hint = getString(R.string.stack_custom_hint); setSelection(text.length) }
            android.app.AlertDialog.Builder(this).setMessage(getString(R.string.stack_custom_hint)).setView(input)
                .setPositiveButton("OK") { _, _ -> parse(input.text.toString().trim())?.let { chip.text = it } }
                .setNegativeButton(getString(R.string.cancel), null).show()
        }
        val auto = getString(R.string.auto)
        // frames
        val ns = listOf(0, 8, 16, 32, 64, 100, 200)
        val curN = prefs.getInt("stackN", 0)
        val nSel = ns.indexOf(curN).let { if (it >= 0) it else ns.size }
        row(getString(R.string.stack_frames), ns.map { if (it == 0) auto else "$it" } + (if (nSel == ns.size) "$curN" else "…"), nSel,
            custom = { c -> ask(c, if (curN > 0) "$curN" else "") { t -> t.toIntOrNull()?.coerceIn(2, STACK_MAX)?.also { prefs.edit().putInt("stackN", it).apply() }?.toString() } }) {
            prefs.edit().putInt("stackN", ns[it]).apply()
        }
        // shutter of one frame
        val ts = listOf(0.0, 1 / 8.0, 1 / 15.0, 1 / 30.0, 1 / 60.0, 1 / 125.0)
        val curT = prefs.getFloat("stackT", 0f).toDouble()
        val tSel = ts.indexOfFirst { abs(it - curT) < 1e-4 }.let { if (it >= 0) it else ts.size }
        row(getString(R.string.stack_frame_t), ts.map { if (it == 0.0) auto else Fmt3.shutter(it) } + (if (tSel == ts.size) Fmt3.shutter(curT) else "…"), tSel,
            custom = { c -> ask(c, if (curT > 0) Fmt3.shutter(curT) else "1/20") { t ->
                val v = if (t.startsWith("1/")) t.removePrefix("1/").toDoubleOrNull()?.takeIf { it > 0 }?.let { 1 / it } else t.replace(',', '.').toDoubleOrNull()
                v?.coerceIn(cam.module.tMin, 30.0)?.also { prefs.edit().putFloat("stackT", it.toFloat()).apply() }?.let { Fmt3.shutter(it) }
            } }) {
            prefs.edit().putFloat("stackT", ts[it].toFloat()).apply()
        }
        // limit for the automatic choice
        val am = listOf(16, 24, 48, 100, STACK_MAX)
        row(getString(R.string.stack_auto_max), am.map { if (it == STACK_MAX) getString(R.string.stack_all) else "$it" }, am.indexOf(prefs.getInt("stackAutoMax", 24)).coerceAtLeast(0)) {
            prefs.edit().putInt("stackAutoMax", am[it]).apply()
        }
        row(getString(R.string.stack_hdr), listOf(auto, getString(R.string.off)), if (prefs.getBoolean("stackHdr", true)) 0 else 1) {
            prefs.edit().putBoolean("stackHdr", it == 0).apply()
        }
        row(getString(R.string.dn_title), listOf(getString(R.string.off), getString(R.string.dn_colour), getString(R.string.dn_luma), getString(R.string.dn_strong)),
            prefs.getInt("stackDn", Denoise.COLOUR)) { prefs.edit().putInt("stackDn", it).apply() }
        col.addView(TextView(this).apply { text = getString(R.string.stack_manual_hint); setTextColor(0xFF999999.toInt()); textSize = 12f; setPadding(0, dpi(10f), 0, 0) })
        android.app.AlertDialog.Builder(this).setTitle(getString(R.string.stack_short)).setView(ScrollView(this).apply { addView(col) })
            .setPositiveButton("OK") { _, _ -> prefs.edit().putBoolean("stack", true).apply(); refreshChips() }.show()
    }

    private fun fire() {
        val asked = prefs.getBoolean("stack", false)
        // the merge works on the whole RAW frame: no stand-in for zoomed shots or bursts
        val soft = !asked && softStab() && prof.burst <= 1 && (cam.userZoom < 1.05f || fmt == Fmt.RAW)
        if (!prefs.getBoolean("bkt", false) && (asked || soft) && cam.rawAvailable) stackPlan(soft)?.let { p ->
            Toast.makeText(this, getString(R.string.stack_hold, p.n + p.nShort) + if (p.nShort > 0) " · HDR" else "", Toast.LENGTH_SHORT).show()
            cam.captureStack(p.frame, p.n, p.extra, fmt, deviceRot, p.nShort, p.gain, prefs.getInt("stackDn", Denoise.COLOUR))
            return
        }
        if (prefs.getBoolean("bkt", false))
            cam.captureBracket(shot, fmt, prefs.getInt("bktN", 3), prefs.getFloat("bktS", 1f).toDouble(), deviceRot)
        else cam.capture(shot, fmt, prof.burst.coerceIn(1, 20), deviceRot)
    }

    // ------------------------------------------------------------------ video / bracketing

    private fun setVideoMode(on: Boolean) {
        if (cam.recording) return
        if (on && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 3)
        videoMode = on
        cam.videoMode = on
        cam.videoQuality = settings.videoQuality
        cam.evComp = ev
        segFmt.visibility = if (on) View.INVISIBLE else View.VISIBLE
        // video has free room under the EV dial; in photo mode the zoom ruler sits on the preview
        (zoomDial.parent as? ViewGroup)?.removeView(zoomDial)
        if (on) { zoomDial.translucent = false; dialBox.addView(zoomDial, LinearLayout.LayoutParams(-1, dpi(44f)).apply { topMargin = dpi(2f) }) }
        else { zoomDial.translucent = true; zoomHome.addView(zoomDial, LinearLayout.LayoutParams(-1, dpi(40f)).apply { bottomMargin = dpi(6f) }) }
        sDial.visibility = if (on) View.GONE else View.VISIBLE
        isoDial.visibility = if (on) View.GONE else View.VISIBLE
        val pv = texture.parent as FrameLayout
        val h = pv.height.takeIf { it > 0 } ?: (resources.displayMetrics.widthPixels * 4 / 3)
        texture.layoutParams = if (on) FrameLayout.LayoutParams(h * 9 / 16, -1, Gravity.CENTER_HORIZONTAL) else FrameLayout.LayoutParams(-1, -1)
        (shutterBtn.background as GradientDrawable).setColor(if (on) 0xFFE53935.toInt() else Color.WHITE)
        refreshChips()
        shutterBtn.post { applyUiRotation() } // chips that just appeared need their size first
        refreshZoom()
        openCamera()
    }

    private val recTick = object : Runnable { override fun run() { if (cam.recording) { updateReadout(); ui.postDelayed(this, 500) } } }

    private fun togglePhotoVideo() {
        if (videoMode || shooting) return
        if (cam.photoVideo) { cam.stopRecording(); return }
        if (cam.busy > 0 || !opened) return
        val may = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val mic = prefs.getBoolean("mic", true)
        if (mic && !may) { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 3); return }
        cam.startPhotoVideo(deviceRot, mic, settings.author.takeIf { it.isNotBlank() },
            fmt != Fmt.JPEG || prefs.getBoolean("stack", false) || softStab())
    }

    private fun onRecState(on: Boolean) {
        if (videoMode) return
        (recBtn.background as GradientDrawable).apply {
            if (on) { shape = GradientDrawable.RECTANGLE; cornerRadius = dp(9f) } else shape = GradientDrawable.OVAL
        }
        updateReadout()
    }

    private fun toggleRecording() {
        if (cam.recording) {
            cam.stopRecording()
            (shutterBtn.background as GradientDrawable).cornerRadius = dp(38f)
            shutterBtn.background.let { (it as GradientDrawable).shape = GradientDrawable.OVAL }
            ui.postDelayed({ updateReadout() }, 300)
        } else {
            val audio = prefs.getBoolean("mic", true) && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            cam.startRecording(deviceRot, audio, settings.author.takeIf { it.isNotBlank() })
            recStart = System.currentTimeMillis()
            (shutterBtn.background as GradientDrawable).apply { shape = GradientDrawable.RECTANGLE; cornerRadius = dp(14f) }
            ui.postDelayed(recTick, 300)
        }
    }

    private fun askBracket() {
        val counts = intArrayOf(3, 5, 7)
        val steps = floatArrayOf(1 / 3f, 2 / 3f, 1f, 1.5f, 2f)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dpi(20f), dpi(10f), dpi(20f), 0) }
        var n = prefs.getInt("bktN", 3); var st = prefs.getFloat("bktS", 1f)
        fun row(items: List<String>, sel: Int, pick: (Int) -> Unit): View {
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val cs = ArrayList<Chip>()
            items.forEachIndexed { i, t ->
                val c = Chip(this, t).apply { on = i == sel; setOnClickListener { cs.forEachIndexed { j, x -> x.on = j == i }; pick(i) } }
                cs += c; r.addView(c, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dpi(6f) })
            }
            return HorizontalScrollView(this).apply { addView(r) }
        }
        col.addView(TextView(this).apply { text = getString(R.string.bkt_frames); setTextColor(Color.WHITE) })
        col.addView(row(counts.map { "$it" }, counts.indexOf(n).coerceAtLeast(0)) { n = counts[it] })
        col.addView(TextView(this).apply { text = getString(R.string.bkt_step); setTextColor(Color.WHITE); setPadding(0, dpi(12f), 0, 0) })
        col.addView(row(steps.map { "±" + Fmt3.ev(it.toDouble()).trimStart('+') + " EV" }, steps.indexOfFirst { abs(it - st) < 0.01f }.coerceAtLeast(0)) { st = steps[it] })
        android.app.AlertDialog.Builder(this).setTitle(getString(R.string.bkt_title)).setView(col)
            .setPositiveButton("OK") { _, _ -> prefs.edit().putInt("bktN", n).putFloat("bktS", st).putBoolean("bkt", true).apply(); refreshChips() }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    override fun onKeyDown(code: Int, e: KeyEvent): Boolean {
        if (code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_CAMERA) {
            if (e.repeatCount == 0) shoot()
            return true
        }
        return super.onKeyDown(code, e)
    }

    private fun onSaved(uri: Uri, raw: Boolean, bytes: ByteArray?) {
        if (bytes != null) {
            val o = BitmapFactory.Options().apply { inSampleSize = 16 }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)?.let { bmp ->
                val m = android.graphics.Matrix()
                val rot = when (android.media.ExifInterface(java.io.ByteArrayInputStream(bytes))
                    .getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) {
                    6 -> 90; 3 -> 180; 8 -> 270; else -> 0
                }
                m.postRotate(rot.toFloat())
                thumb.setImageBitmap(Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true))
            }
            lastUri = uri
        } else {
            if (fmt == Fmt.RAW) { thumb.setImageBitmap(texture.getBitmap(120, 160)); lastUri = uri }
        }
        updateReadout()
    }

    // ------------------------------------------------------------------ location

    private val locMgr by lazy { getSystemService(LOCATION_SERVICE) as android.location.LocationManager }
    private val locListener = android.location.LocationListener { l -> cam.location = better(cam.location, l) }
    private var locOn = false

    private fun better(old: android.location.Location?, n: android.location.Location): android.location.Location {
        if (old == null) return n
        val newer = n.time - old.time > 30_000
        return if (newer || n.accuracy <= old.accuracy * 1.5f) n else old
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun startLocation() {
        if (locOn) return
        if (!settings.geo) { cam.location = null; return }
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        for (p in listOf(android.location.LocationManager.GPS_PROVIDER, android.location.LocationManager.NETWORK_PROVIDER)) {
            runCatching {
                if (locMgr.isProviderEnabled(p)) {
                    locMgr.getLastKnownLocation(p)?.let { l -> if (System.currentTimeMillis() - l.time < 10 * 60_000) cam.location = better(cam.location, l) }
                    locMgr.requestLocationUpdates(p, 3000L, 5f, locListener, Looper.getMainLooper())
                }
            }
        }
        locOn = true
    }

    private fun stopLocation() { if (locOn) { runCatching { locMgr.removeUpdates(locListener) }; locOn = false } }

    private fun openLast() { startActivity(Intent(this, GalleryActivity::class.java)) }

    private fun loadLastThumb() {
        Thread {
            val bmp = runCatching { ShotRepo.load(this).firstOrNull()?.let { ShotRepo.thumb(this, it, 200) } }.getOrNull()
            if (bmp != null) ui.post { thumb.setImageBitmap(bmp) }
        }.start()
    }
}
