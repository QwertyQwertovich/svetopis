package de.kadr

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.MeteringRectangle
import android.media.ExifInterface
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import android.view.Surface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

class Module(
    val id: String,
    val label: String,
    val chars: CameraCharacteristics,
    val front: Boolean,
    val macro: Boolean,
    val eqFocal: Int,
) {
    val tRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)!!
    val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)!!
    val tMin get() = tRange.lower / 1e9
    val tMax get() = min(tRange.upper / 1e9, 30.0)
    val isoMin get() = isoRange.lower.toDouble()
    val isoMax get() = isoRange.upper.toDouble()
    val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    val activeArray: Rect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)!!
    val hasRaw = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)!!
        .contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
    val aperture = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 0f
    val zoom: Float get() = if (macro) 2f else 1f
}

data class Shot(val t: Double, val iso: Double)

class CameraController(private val ctx: Context) {
    companion object { const val TAG = "Kadr" }

    private val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("cam").apply { start() }
    val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private val saver = Executors.newSingleThreadExecutor()

    var debugIds = ""
    val modules: List<Module> = buildModules()

    var module: Module = modules.first(); private set
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var previewSurface: Surface? = null
    var previewSize = Size(1440, 1080); private set

    // ---- state of the repeating request ----
    @Volatile var previewShot = Shot(1 / 60.0, 200.0); private set
    private var awb = 1
    private var nr = 1
    private var jpegQuality = 95
    private var edge = 1
    var fixRawColor = true
    @Volatile var location: android.location.Location? = null
    @Volatile var maxJpegBytes = 0L
    /** returns a small preview bitmap (display orientation) for DNG thumbnails; called on the main thread */
    var thumbProvider: (() -> android.graphics.Bitmap?)? = null
    private var afMode = CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
    private var afRegion: Array<MeteringRectangle>? = null
    private var focusDistance = 0f

    // ---- callbacks to UI ----
    var onOpened: ((Module) -> Unit)? = null
    var onError: ((String) -> Unit)? = null
    var onFocusState: ((Int) -> Unit)? = null
    var onSaved: ((Uri, Boolean, ByteArray?) -> Unit)? = null
    var onShutter: (() -> Unit)? = null
    @Volatile var lastFocusDistance = 0f

    private fun buildModules(): List<Module> {
        val list = ArrayList<Module>()
        val ids = LinkedHashSet<String>(mgr.cameraIdList.toList())
        // Vendor apps hide auxiliary sensors from the public list; try physical ids of logical cameras and plain numbers.
        for (id in mgr.cameraIdList) runCatching {
            ids += mgr.getCameraCharacteristics(id).physicalCameraIds
        }
        for (n in 0..9) runCatching { mgr.getCameraCharacteristics(n.toString()); ids += n.toString() }
        debugIds = "public=${mgr.cameraIdList.toList()} all=$ids"
        for (id in ids) {
            val c = mgr.getCameraCharacteristics(id)
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: continue
            if (caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)) continue
            if (!caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)) continue
            val front = c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
            val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 4f
            val pa = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)!!
            val ps = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)!!
            // Physical size reported by some HALs is too small; derive from 35 mm guess both ways
            val diag = sqrt(ps.width * ps.width + ps.height * ps.height)
            var eq = (f * 43.27f / diag).toInt()
            if (pa.width > 0 && eq in 20..30 && f < 2.5f) eq = 18 // ultrawide on this phone reports a cropped sensor size
            list += Module(id, if (front) "Фронт" else "${eq}мм", c, front, false, eq)
        }
        val back = list.filter { !it.front }.sortedBy { it.eqFocal }.toMutableList()
        // Macro: the ultrawide focuses closest; use it with a 2x crop
        val macroBase = back.filter { it.minFocus >= 10f }.maxByOrNull { it.minFocus }
        val result = ArrayList<Module>(back)
        if (macroBase != null) {
            result += Module(macroBase.id, "Макро", macroBase.chars, false, true, macroBase.eqFocal * 2)
        }
        result += list.filter { it.front }
        return result
    }

    // ---------------- open / close ----------------

    @SuppressLint("MissingPermission")
    fun open(m: Module, texture: SurfaceTexture) {
        handler.post {
            closeInternal()
            module = m
            val map = m.chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
            val prev = map.getOutputSizes(SurfaceTexture::class.java)
                .filter { abs(it.width * 3 - it.height * 4) < 8 && it.width <= 1920 }
                .maxByOrNull { it.width } ?: map.getOutputSizes(SurfaceTexture::class.java).first()
            previewSize = prev
            texture.setDefaultBufferSize(prev.width, prev.height)
            previewSurface = Surface(texture)
            val jpg = map.getOutputSizes(ImageFormat.JPEG)
                .filter { abs(it.width * 3 - it.height * 4) < 16 }
                .maxByOrNull { it.width.toLong() * it.height } ?: map.getOutputSizes(ImageFormat.JPEG).first()
            jpegReader = ImageReader.newInstance(jpg.width, jpg.height, ImageFormat.JPEG, 8).also {
                it.setOnImageAvailableListener({ r -> onImage(r, false) }, handler)
            }
            if (m.hasRaw) {
                val raw = map.getOutputSizes(ImageFormat.RAW_SENSOR).maxByOrNull { it.width.toLong() * it.height }
                if (raw != null) rawReader = ImageReader.newInstance(raw.width, raw.height, ImageFormat.RAW_SENSOR, 6).also {
                    it.setOnImageAvailableListener({ r -> onImage(r, true) }, handler)
                }
            }
            afMode = CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            afRegion = null
            try {
                mgr.openCamera(m.id, object : CameraDevice.StateCallback() {
                    override fun onOpened(d: CameraDevice) { device = d; createSession() }
                    override fun onDisconnected(d: CameraDevice) { d.close(); device = null }
                    override fun onError(d: CameraDevice, e: Int) {
                        d.close(); device = null; main.post { onError?.invoke("Камера: ошибка $e") }
                    }
                }, handler)
            } catch (e: Exception) {
                main.post { onError?.invoke("Не открыть камеру: ${e.message}") }
            }
        }
    }

    private fun createSession() {
        val d = device ?: return
        val outs = listOfNotNull(previewSurface, jpegReader?.surface, rawReader?.surface)
        @Suppress("DEPRECATION")
        d.createCaptureSession(outs, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                session = s
                updatePreview()
                main.post { onOpened?.invoke(module) }
            }
            override fun onConfigureFailed(s: CameraCaptureSession) {
                if (rawReader != null) { // retry without RAW
                    rawReader?.close(); rawReader = null; createSession()
                } else main.post { onError?.invoke("Сессия камеры не настроилась") }
            }
        }, handler)
    }

    fun close() { handler.post { closeInternal() } }

    private fun closeInternal() {
        try { session?.close() } catch (_: Exception) {}
        session = null
        device?.close(); device = null
        jpegReader?.close(); jpegReader = null
        rawReader?.close(); rawReader = null
        previewSurface?.release(); previewSurface = null
        pending.clear(); pendingRaw.values.forEach { it.close() }; pendingRaw.clear()
        inFlight.set(0)
    }

    fun release() { close(); handler.post { thread.quitSafely() } }

    val rawAvailable get() = rawReader != null

    // ---------------- preview ----------------

    private fun fillCommon(b: CaptureRequest.Builder, shot: Shot, still: Boolean) {
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
        val t = (shot.t * 1e9).toLong().coerceIn(module.tRange.lower, module.tRange.upper)
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, t)
        b.set(CaptureRequest.SENSOR_SENSITIVITY, shot.iso.toInt().coerceIn(module.isoRange.lower, module.isoRange.upper))
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, if (still) t else max(t, 33_333_333L))
        b.set(CaptureRequest.CONTROL_AWB_MODE, awb)
        b.set(CaptureRequest.CONTROL_AF_MODE, afMode)
        if (afMode == CaptureRequest.CONTROL_AF_MODE_OFF) b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focusDistance)
        afRegion?.let { b.set(CaptureRequest.CONTROL_AF_REGIONS, it) }
        if (Build.VERSION.SDK_INT >= 30) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, module.zoom)
        val ois = module.chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        if (ois != null && ois.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON))
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
            res.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { lastFocusDistance = it }
            val ts = res.get(CaptureResult.SENSOR_TIMESTAMP)
            val et = res.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val iso = res.get(CaptureResult.SENSOR_SENSITIVITY)
            if (ts != null && et != null && iso != null) {
                // the ISP may add digital gain on top of the sensor ISO
                val boost = (res.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100) / 100.0
                synchronized(frameShots) {
                    frameShots[ts] = Shot(et / 1e9, iso * boost)
                    while (frameShots.size > 40) frameShots.remove(frameShots.keys.first())
                }
            }
            val st = res.get(CaptureResult.CONTROL_AF_STATE) ?: return
            if (st != lastAf) { lastAf = st; main.post { onFocusState?.invoke(st) } }
        }
    }
    private var lastAf = -1
    private val frameShots = LinkedHashMap<Long, Shot>()

    /** Exposure that produced the preview frame with this timestamp (null if unknown yet). */
    fun shotForFrame(ts: Long): Shot? = synchronized(frameShots) {
        frameShots[ts] ?: frameShots.entries.minByOrNull { abs(it.key - ts) }?.takeIf { abs(it.key - ts) < 3_000_000 }?.value
    }

    /** Sets what the preview shows. Long shutters are shortened and made up with ISO so the preview stays live. */
    fun setPreviewExposure(target: Shot) {
        var t = target.t; var iso = target.iso
        val cap = 1 / 20.0
        if (t > cap) { iso *= t / cap; t = cap }
        iso = iso.coerceIn(module.isoMin, module.isoMax)
        t = t.coerceIn(module.tMin, module.tMax)
        val s = Shot(t, iso)
        if (abs(s.t - previewShot.t) / s.t < 0.01 && abs(s.iso - previewShot.iso) / s.iso < 0.01) return
        previewShot = s
        handler.post { updatePreview() }
    }

    fun setWb(mode: Int) { awb = mode; handler.post { updatePreview() } }
    fun setJpeg(quality: Int, noise: Int, sharp: Int) { jpegQuality = quality; nr = noise; edge = sharp }

    private fun updatePreview() {
        val s = session ?: return; val d = device ?: return
        try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(previewSurface!!)
            fillCommon(b, previewShot, false)
            s.setRepeatingRequest(b.build(), previewCallback, handler)
        } catch (e: Exception) { Log.w(TAG, "preview", e) }
    }

    // ---------------- focus ----------------

    /** nx, ny are 0..1 in the portrait preview. */
    fun tapFocus(nx: Float, ny: Float) {
        handler.post {
            val s = session ?: return@post; val d = device ?: return@post
            val a = module.activeArray
            // portrait view -> sensor coordinates
            val (sx, sy) = if (module.front) Pair(1 - ny, 1 - nx) else when (module.sensorOrientation) {
                270 -> Pair(1 - ny, nx)
                else -> Pair(ny, 1 - nx)
            }
            val w = (a.width() * 0.08f).toInt(); val h = (a.height() * 0.08f).toInt()
            val cx = (sx * a.width()).toInt(); val cy = (sy * a.height()).toInt()
            val r = Rect(max(0, cx - w), max(0, cy - h), min(a.width(), cx + w), min(a.height(), cy + h))
            afRegion = arrayOf(MeteringRectangle(r, MeteringRectangle.METERING_WEIGHT_MAX - 1))
            afMode = CaptureRequest.CONTROL_AF_MODE_AUTO
            try {
                s.stopRepeating()
                val c = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                c.addTarget(previewSurface!!)
                fillCommon(c, previewShot, false)
                c.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
                s.capture(c.build(), null, handler)
                c.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                s.capture(c.build(), previewCallback, handler)
                updatePreview()
            } catch (e: Exception) { Log.w(TAG, "af", e) }
        }
    }

    fun continuousFocus() {
        handler.post {
            afMode = CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            afRegion = null
            val s = session ?: return@post; val d = device ?: return@post
            try {
                val c = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                c.addTarget(previewSurface!!)
                fillCommon(c, previewShot, false)
                c.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
                s.capture(c.build(), null, handler)
            } catch (_: Exception) {}
            updatePreview()
        }
    }

    /** diopters, 0 = infinity, module.minFocus = closest */
    fun manualFocus(diopters: Float) {
        afMode = CaptureRequest.CONTROL_AF_MODE_OFF
        focusDistance = diopters
        afRegion = null
        handler.post { updatePreview() }
    }

    val isManualFocus get() = afMode == CaptureRequest.CONTROL_AF_MODE_OFF

    // ---------------- capture ----------------

    private data class Tag(val base: String, val raw: Boolean, val jpeg: Boolean, val exifOrientation: Int, val first: Boolean, val loc: android.location.Location?)
    private class Pending(val tag: Tag) { var result: TotalCaptureResult? = null; var rawDone = false; var jpegDone = false; @Volatile var thumb: android.graphics.Bitmap? = null }

    private fun finish(ts: Long, p: Pending) {
        if ((!p.tag.raw || p.rawDone) && (!p.tag.jpeg || p.jpegDone)) pending.remove(ts)
    }

    private val pending = ConcurrentHashMap<Long, Pending>()       // by sensor timestamp
    private val pendingRaw = ConcurrentHashMap<Long, Image>()
    private val inFlight = AtomicInteger(0)
    private val seq = AtomicInteger(0)
    @Volatile private var holding = false
    private var holdShot: Shot? = null
    private var holdFmt = Fmt.JPEG
    private var holdRot = 0

    val busy get() = inFlight.get()

    private fun makeTag(fmt: Fmt, deviceRot: Int, first: Boolean): Tag {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val base = "KADR_${stamp}_${"%03d".format(seq.incrementAndGet() % 1000)}"
        val wantRaw = fmt != Fmt.JPEG && rawReader != null
        val wantJpeg = fmt != Fmt.RAW || rawReader == null
        val total = rotation(deviceRot)
        val exif = when (total) {
            90 -> ExifInterface.ORIENTATION_ROTATE_90
            180 -> ExifInterface.ORIENTATION_ROTATE_180
            270 -> ExifInterface.ORIENTATION_ROTATE_270
            else -> ExifInterface.ORIENTATION_NORMAL
        }
        return Tag(base, wantRaw, wantJpeg, exif, first, location)
    }

    private fun rotation(deviceRot: Int) =
        if (module.front) (module.sensorOrientation - deviceRot + 360) % 360
        else (module.sensorOrientation + deviceRot) % 360

    private fun buildStill(shot: Shot, tag: Tag, deviceRot: Int): CaptureRequest? {
        val d = device ?: return null
        val b = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        if (tag.jpeg) b.addTarget(jpegReader!!.surface)
        if (tag.raw) b.addTarget(rawReader!!.surface)
        fillCommon(b, shot, true)
        b.set(CaptureRequest.JPEG_ORIENTATION, rotation(deviceRot))
        tag.loc?.let { b.set(CaptureRequest.JPEG_GPS_LOCATION, it) }
        b.set(CaptureRequest.JPEG_QUALITY, jpegQuality.coerceIn(50, 100).toByte())
        b.set(CaptureRequest.NOISE_REDUCTION_MODE, when (nr) {
            0 -> CaptureRequest.NOISE_REDUCTION_MODE_OFF
            2 -> CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
            else -> CaptureRequest.NOISE_REDUCTION_MODE_FAST
        })
        b.set(CaptureRequest.EDGE_MODE, when (edge) {
            0 -> CaptureRequest.EDGE_MODE_OFF
            2 -> CaptureRequest.EDGE_MODE_HIGH_QUALITY
            else -> CaptureRequest.EDGE_MODE_FAST
        })
        if (tag.raw) b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
        b.setTag(tag)
        return b.build()
    }

    private val stillCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureStarted(s: CameraCaptureSession, r: CaptureRequest, ts: Long, fn: Long) {
            val tag = r.tag as? Tag ?: return
            val pp = Pending(tag)
            pending[ts] = pp
            if (tag.raw) main.post { pp.thumb = runCatching { sensorThumb(thumbProvider?.invoke()) }.getOrNull() }
            if (tag.first) main.post { onShutter?.invoke() }
        }
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
            val ts = res.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            val p = pending[ts] ?: return
            p.result = res
            pendingRaw.remove(ts)?.let { saveRaw(it, p) }
            if (holding) handler.post { continueHold() }
        }
        override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
            val tag = r.tag as? Tag ?: return
            if (tag.raw) inFlight.decrementAndGet()
            if (tag.jpeg) inFlight.decrementAndGet()
            main.post { onError?.invoke("Кадр не снят (${f.reason})") }
        }
    }

    fun capture(shot: Shot, fmt: Fmt, count: Int, deviceRot: Int) {
        handler.post {
            val s = session ?: return@post
            val list = ArrayList<CaptureRequest>()
            for (i in 0 until count) {
                val tag = makeTag(fmt, deviceRot, i == 0)
                val req = buildStill(shot, tag, deviceRot) ?: return@post
                if (tag.raw) inFlight.incrementAndGet()
                if (tag.jpeg) inFlight.incrementAndGet()
                list += req
            }
            try {
                if (list.size == 1) s.capture(list[0], stillCallback, handler)
                else s.captureBurst(list, stillCallback, handler)
            } catch (e: Exception) {
                inFlight.set(0)
                main.post { onError?.invoke("Съёмка: ${e.message}") }
            }
        }
    }

    /** Continuous shooting while the button is held. */
    fun startHold(shot: Shot, fmt: Fmt, deviceRot: Int) {
        handler.post {
            holding = true; holdShot = shot; holdFmt = fmt; holdRot = deviceRot
            continueHold(first = true)
        }
    }

    fun updateHoldShot(shot: Shot) { holdShot = shot }
    fun stopHold() { holding = false }

    private fun continueHold(first: Boolean = false) {
        if (!holding) return
        val s = session ?: return
        val perShot = (if (holdFmt != Fmt.JPEG && rawReader != null) 1 else 0) + (if (holdFmt != Fmt.RAW || rawReader == null) 1 else 0)
        val limit = if (holdFmt == Fmt.JPEG) 6 else 4
        if (inFlight.get() + perShot > limit) return // continue when an image is saved
        val tag = makeTag(holdFmt, holdRot, first)
        val req = buildStill(holdShot!!, tag, holdRot) ?: return
        inFlight.addAndGet(perShot)
        try { s.capture(req, stillCallback, handler) } catch (_: Exception) { holding = false }
    }

    private fun onImage(r: ImageReader, raw: Boolean) {
        val img = try { r.acquireNextImage() } catch (e: Exception) { null } ?: return
        val ts = img.timestamp
        if (raw) {
            val p = pending[ts]
            if (p?.result != null) saveRaw(img, p) else pendingRaw[ts] = img
        } else {
            val p = pending[ts]
            val base = p?.tag?.base ?: "KADR_${System.currentTimeMillis()}"
            val buf = img.planes[0].buffer
            val bytes = ByteArray(buf.remaining()); buf.get(bytes)
            img.close()
            if (p != null) { p.jpegDone = true; finish(ts, p) }
            val limit = maxJpegBytes; val q = jpegQuality
            saver.execute {
                var data = bytes
                var shrunk = false
                if (limit > 0 && bytes.size > limit) runCatching {
                    data = ExifTools.shrink(bytes, limit, q); shrunk = data !== bytes
                }.onFailure { Log.e(TAG, "shrink", it) }
                val uri = write("$base.jpg", "image/jpeg") { it.write(data) }
                if (uri != null && shrunk) runCatching { ExifTools.copy(ExifTools.read(bytes), ctx.contentResolver, uri) }
                done()
                if (uri != null) main.post { onSaved?.invoke(uri, false, bytes) }
            }
        }
    }

    private fun saveRaw(img: Image, p: Pending) {
        val res = p.result!!
        p.rawDone = true; finish(img.timestamp, p)
        val chars = module.chars
        saver.execute {
            try {
                val dng = DngCreator(chars, res)
                dng.setOrientation(p.tag.exifOrientation)
                p.thumb?.let { runCatching { dng.setThumbnail(it) } }
                p.tag.loc?.let { runCatching { dng.setLocation(it) } }
                val bos = java.io.ByteArrayOutputStream(img.width * img.height * 2 + 1_000_000)
                dng.writeImage(bos, img)
                dng.close()
                img.close()
                val bytes = bos.toByteArray()
                if (fixRawColor) DngFix.fixCalibration(bytes)
                val uri = write("${p.tag.base}.dng", "image/x-adobe-dng") { it.write(bytes) }
                if (uri != null) main.post { onSaved?.invoke(uri, true, null) }
            } catch (e: Exception) {
                Log.e(TAG, "dng", e)
                main.post { onError?.invoke("DNG: ${e.message}") }
            } finally {
                img.close()
                done()
            }
        }
    }

    /** preview (display orientation) -> sensor orientation, max 256 px as DngCreator requires */
    private fun sensorThumb(src: android.graphics.Bitmap?): android.graphics.Bitmap? {
        src ?: return null
        val m = android.graphics.Matrix()
        if (module.front) { m.postScale(-1f, 1f); m.postRotate(module.sensorOrientation.toFloat()) }
        else m.postRotate(-module.sensorOrientation.toFloat())
        val r = android.graphics.Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        val k = 256f / max(r.width, r.height)
        return if (k < 1f) android.graphics.Bitmap.createScaledBitmap(r, (r.width * k).toInt(), (r.height * k).toInt(), true) else r
    }

    private fun done() {
        inFlight.decrementAndGet()
        if (holding) handler.post { continueHold() }
    }

    private fun write(name: String, mime: String, body: (java.io.OutputStream) -> Unit): Uri? {
        val cr = ctx.contentResolver
        val cv = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Kadr")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = cr.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), cv) ?: return null
        return try {
            cr.openOutputStream(uri)!!.use { body(it) }
            cv.clear(); cv.put(MediaStore.Images.Media.IS_PENDING, 0)
            cr.update(uri, cv, null, null)
            uri
        } catch (e: Exception) {
            Log.e(TAG, "write", e)
            cr.delete(uri, null, null)
            null
        }
    }

    /** Horizontal field of view in degrees (for info line). */
    fun fov(m: Module): Int {
        val ps = m.chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)!!
        val f = m.chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)!!.first()
        return Math.toDegrees(2 * atan(ps.width / (2.0 * f))).toInt()
    }
}
