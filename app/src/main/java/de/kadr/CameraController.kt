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
    /** Nubia firmware takes exposures up to minutes through its own tag; Camera2 only advertises ~0.2 s */
    val longExpNs: Long = runCatching {
        chars.get(CameraCharacteristics.Key("com.nubia.staticinfo.exposuretime_support", LongArray::class.java))?.getOrNull(1)
    }.getOrNull() ?: 0L
    val tMaxNs: Long get() = if (longExpNs > tRange.upper) min(longExpNs, 300_000_000_000L) else tRange.upper
    val tMax get() = min(tMaxNs / 1e9, 300.0)
    val isoMin get() = isoRange.lower.toDouble()
    /** above the sensor's ISO the ISP adds digital gain (JPEG only; a DNG keeps the sensor ISO) */
    val boostMax: Int = chars.get(CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE)?.upper ?: 100
    /** the gain reaches a DNG as BaselineExposure, like the stock camera does */
    var allowBoost = true
    val isoMax get() = if (!allowBoost) isoRange.upper.toDouble() else min(isoRange.upper * max(1.0, boostMax / 100.0), isoRange.upper * 4.0)
    val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    val activeArray: Rect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)!!
    val hasRaw = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)!!
        .contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
    val aperture = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 0f
    val zoom: Float get() = if (macro) 2f else 1f
    val zoomMax: Float = (if (Build.VERSION.SDK_INT >= 30) chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper else null) ?: 1f
    /** how far the user can pinch on top of the module's own crop */
    val userZoomMax: Float get() = (zoomMax / zoom).coerceIn(1f, 8f)
    /** adds to a sensor timestamp to put it on the gyro's clock (some phones stamp frames with uptime) */
    val tsOffset: Long get() = if (chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME) 0L
        else android.os.SystemClock.elapsedRealtimeNanos() - System.nanoTime()
    val listsOis: Boolean = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        ?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
    val has60: Boolean = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.any { it.lower <= 60 && it.upper >= 60 } == true
}

data class Shot(val t: Double, val iso: Double)

/** most frames in one handheld stack (merged as they come) */
const val STACK_MAX = 200
/** RAW frames the reader holds at once while the merge catches up */
const val STACK_BUF = 14
/** the reference is the steadiest of this many first frames */
const val REF_POOL = 4

/** from this shutter on: start after the press settles, click only after the exposure */
const val LONG_EXPOSURE = 0.25

/** phones whose lens stabiliser is known to answer this app; elsewhere it may be ignored without a word */
val IS_NUBIA = Build.MANUFACTURER.lowercase(Locale.US).let { it == "nubia" || it == "zte" }

private val NUBIA_EXPOSURE = CaptureRequest.Key("com.nubia.chi.exposuretime", Long::class.java)

class CameraController(private val ctx: Context) {
    companion object {
        const val TAG = "Kadr"
        /** what the camera reported for the last still: shown in Settings > Camera info */
        @Volatile var lastStill = ""
    }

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
    // ---- video ----
    @Volatile var videoMode = false
    var videoQuality = 0 // 0 = 4K 30, 1 = 1080p 60, 2 = 1080p 30
    var videoSize = Size(1920, 1080); private set
    var videoFps = 30; private set
    @Volatile var evComp = 0.0
    /** pinch zoom on top of the module crop; JPG and video only (a DNG always holds the full sensor) */
    @Volatile var userZoom = 1f
    @Volatile var videoStab = true
    /** optical stabilisation for photos; off helps only on a tripod */
    @Volatile var photoOis = true
    private var recSurface: Surface? = null
    private var recorder: android.media.MediaRecorder? = null
    private var recPfd: android.os.ParcelFileDescriptor? = null
    private var recUri: Uri? = null
    @Volatile var recording = false; private set
    var onVideoSaved: ((Uri) -> Unit)? = null
    // ---- manual white balance ----
    @Volatile var wbKelvin: Int? = null
    private var lastCcm: android.hardware.camera2.params.ColorSpaceTransform? = null
    @Volatile var location: android.location.Location? = null
    @Volatile var maxJpegBytes = 0L
    @Volatile var artist: String? = null
    /** compass direction of the camera, degrees; trueNorth when corrected for declination */
    @Volatile var heading: Double = Double.NaN
    @Volatile var headingTrue = false
    @Volatile var watermark = false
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
            list += Module(id, if (front) ctx.getString(R.string.mod_front) else ctx.getString(R.string.mod_mm, eq), c, front, false, eq)
        }
        val back = list.filter { !it.front }.sortedBy { it.eqFocal }.toMutableList()
        // real focal -> 35 mm figure of this phone's lenses, for DNGs opened in the gallery
        runCatching {
            ctx.getSharedPreferences("kadr", Context.MODE_PRIVATE).edit().putString("focalmap",
                list.joinToString(",") { m -> "${m.chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f}:${m.eqFocal}" }).apply()
        }
        // Macro: the ultrawide focuses closest; use it with a 2x crop
        val macroBase = back.filter { it.minFocus >= 10f }.maxByOrNull { it.minFocus }
        val result = ArrayList<Module>(back)
        if (macroBase != null) {
            result += Module(macroBase.id, ctx.getString(R.string.mod_macro), macroBase.chars, false, true, macroBase.eqFocal * 2)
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
            val wide = videoMode
            // closest aspect first (some phones have no exact 4:3 up to 1920), then the largest up to 1920
            val want = if (wide) 16.0 / 9 else 4.0 / 3
            val all = map.getOutputSizes(SurfaceTexture::class.java).toList()
            fun err(s: Size) = abs(s.width.toDouble() / s.height - want)
            val okSizes = all.filter { it.width <= 1920 }.ifEmpty { all }
            val bestErr = okSizes.minOf { err(it) }
            val prev = okSizes.filter { err(it) < bestErr + 0.01 }.maxByOrNull { it.width.toLong() * it.height } ?: all.first()
            previewSize = prev
            texture.setDefaultBufferSize(prev.width, prev.height)
            previewSurface = Surface(texture)
            if (videoMode) {
                val rec = map.getOutputSizes(android.media.MediaRecorder::class.java)
                val want = if (videoQuality == 0) Size(3840, 2160) else Size(1920, 1080)
                videoSize = rec.firstOrNull { it == want } ?: rec.filter { abs(it.width * 9 - it.height * 16) < 16 && it.width <= want.width }
                    .maxByOrNull { it.width } ?: Size(1920, 1080)
                videoFps = if (videoQuality == 1) 60 else 30
                val ranges = m.chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()
                if (ranges.none { it.upper >= videoFps && it.lower <= videoFps }) videoFps = 30
                recSurface = android.media.MediaCodec.createPersistentInputSurface()
            }
            val jpg = if (videoMode) videoSize else map.getOutputSizes(ImageFormat.JPEG)
                .filter { abs(it.width * 3 - it.height * 4) < 16 }
                .maxByOrNull { it.width.toLong() * it.height } ?: map.getOutputSizes(ImageFormat.JPEG).first()
            jpegReader = ImageReader.newInstance(jpg.width, jpg.height, ImageFormat.JPEG, 8).also {
                it.setOnImageAvailableListener({ r -> onImage(r, false) }, handler)
            }
            if (m.hasRaw && !videoMode) {
                val raw = map.getOutputSizes(ImageFormat.RAW_SENSOR).maxByOrNull { it.width.toLong() * it.height }
                if (raw != null) rawReader = ImageReader.newInstance(raw.width, raw.height, ImageFormat.RAW_SENSOR, STACK_BUF + 2).also {
                    it.setOnImageAvailableListener({ r -> onImage(r, true) }, handler)
                }
            }
            afMode = CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            afRegion = null
            try {
                mgr.openCamera(m.id, object : CameraDevice.StateCallback() {
                    override fun onOpened(d: CameraDevice) { device = d; if (videoMode) prepareRecorder(); createSession() }
                    override fun onDisconnected(d: CameraDevice) { d.close(); device = null }
                    override fun onError(d: CameraDevice, e: Int) {
                        d.close(); device = null; main.post { onError?.invoke(ctx.getString(R.string.cam_error, e)) }
                    }
                }, handler)
            } catch (e: Exception) {
                main.post { onError?.invoke(ctx.getString(R.string.cam_open_fail, e.message ?: "")) }
            }
        }
    }

    // which outputs the running session has
    private var sessJpeg = false; private var sessRaw = false; private var sessRec = false
    private var confGen = 0
    @Volatile private var previewFrames = 0

    /**
     * (Re)configures the open camera with the preview and the chosen outputs. Session parameters matter for video:
     * many phones switch their stabilisation on only when it is asked for here, not in the later requests.
     */
    private fun configure(jpeg: Boolean, raw: Boolean, rec: Boolean, params: Boolean, probe: Boolean, ok: () -> Unit, fail: () -> Unit) {
        val d = device ?: return
        val gen = ++confGen
        val outs = listOfNotNull(previewSurface, jpegReader?.surface.takeIf { jpeg }, rawReader?.surface.takeIf { raw }, recSurface.takeIf { rec })
        val cb = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (gen != confGen) return
                session = s
                sessJpeg = jpeg && jpegReader != null; sessRaw = raw && rawReader != null; sessRec = rec && recSurface != null
                previewFrames = 0; lastAf = -1
                updatePreview()
                ok()
            }
            override fun onConfigureFailed(s: CameraCaptureSession) { if (gen == confGen) fail() }
        }
        try {
            val cfg = android.hardware.camera2.params.SessionConfiguration(
                android.hardware.camera2.params.SessionConfiguration.SESSION_REGULAR,
                outs.map { android.hardware.camera2.params.OutputConfiguration(it) }, { r -> handler.post(r) }, cb)
            if (params) cfg.sessionParameters = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).also { fillCommon(it, previewShot, false) }.build()
            if (probe && runCatching { d.isSessionConfigurationSupported(cfg) }.getOrDefault(true) == false) { handler.post { if (gen == confGen) fail() }; return }
            session = null
            d.createCaptureSession(cfg)
        } catch (e: Exception) {
            Log.w(TAG, "configure", e)
            handler.post { if (gen == confGen) fail() }
        }
    }

    private fun createSession(params: Boolean = videoMode) {
        configure(true, true, videoMode, params, false, ok = { main.post { onOpened?.invoke(module) } }, fail = {
            if (params) createSession(false)
            else if (rawReader != null) { // retry without RAW
                rawReader?.close(); rawReader = null; createSession(false)
            } else if (videoMode && jpegReader != null) { // retry without video snapshots
                jpegReader?.close(); jpegReader = null; createSession(false)
            } else main.post { onError?.invoke(ctx.getString(R.string.cam_session_fail)) }
        })
    }

    fun close() { handler.post { closeInternal() } }

    private fun closeInternal() {
        confGen++; swapGen++
        if (recording) stopRecordingInternal()
        photoVideo = false; swapping = false; recPaused = false
        sessJpeg = false; sessRaw = false; sessRec = false
        notStarted.set(0); expoTotalNs = 0L
        recorder?.release(); recorder = null
        try { session?.close() } catch (_: Exception) {}
        session = null
        device?.close(); device = null
        jpegReader?.close(); jpegReader = null
        rawReader?.close(); rawReader = null
        previewSurface?.release(); previewSurface = null
        recSurface?.release(); recSurface = null
        pending.clear(); pendingRaw.values.forEach { it.close() }; pendingRaw.clear()
        inFlight.set(0)
    }

    fun release() { close(); handler.post { thread.quitSafely() } }

    val rawAvailable get() = rawReader != null

    // ---------------- preview ----------------

    private fun fillCommon(b: CaptureRequest.Builder, shot: Shot, still: Boolean) {
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
        if (videoMode) {
            // video: the camera's own exposure loop, only compensation is ours
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            val step = module.chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toDouble() ?: (1.0 / 3)
            val range = module.chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            var c = (evComp / step).roundToIntSafe()
            if (range != null) c = c.coerceIn(range.lower, range.upper)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, c)
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, android.util.Range(videoFps, videoFps))
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, videoStabMode())
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            val t = (shot.t * 1e9).toLong().coerceIn(module.tRange.lower, module.tMaxNs)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, t)
            // vendor tags stick: always say it, or the preview keeps the last long exposure (white screen)
            if (module.longExpNs > module.tRange.upper) runCatching { b.set(NUBIA_EXPOSURE, t) }
            val sensorIso = shot.iso.toInt().coerceIn(module.isoRange.lower, module.isoRange.upper)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, sensorIso)
            if (module.boostMax > 100 && module.allowBoost) {
                val boost = (shot.iso / sensorIso * 100).roundToIntSafe().coerceIn(100, module.boostMax)
                b.set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, boost)
            }
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, if (still) t else max(t, 33_333_333L))
        }
        val k = wbKelvin
        if (k == null) b.set(CaptureRequest.CONTROL_AWB_MODE, awb) else {
            b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            b.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            b.set(CaptureRequest.COLOR_CORRECTION_GAINS, kelvinGains(k))
            lastCcm?.let { b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, it) }
        }
        val af = if (videoMode && afMode == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO else afMode
        b.set(CaptureRequest.CONTROL_AF_MODE, af)
        if (afMode == CaptureRequest.CONTROL_AF_MODE_OFF) b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focusDistance)
        afRegion?.let { b.set(CaptureRequest.CONTROL_AF_REGIONS, it) }
        if (Build.VERSION.SDK_INT >= 30) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, (module.zoom * userZoom).coerceIn(1f, max(1f, module.zoomMax)))
        // off Nubia ask even when the lens does not list it: directly opened lenses often leave it out of the list
        if (module.listsOis || !IS_NUBIA)
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                if (if (videoMode) videoStab || IS_NUBIA else photoOis) CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON else CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
    }

    /** the best video stabilisation the lens lists; preview stabilisation is the newer, stronger kind */
    private fun videoStabMode(): Int {
        val vs = module.chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: return CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        val strong = 2 // CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION, API 33
        val on = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
        return when {
            !videoStab -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            !IS_NUBIA && Build.VERSION.SDK_INT >= 33 && vs.contains(strong) -> strong
            vs.contains(on) -> on
            Build.VERSION.SDK_INT >= 33 && vs.contains(strong) -> strong
            else -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        }
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
            previewFrames++
            res.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { lastFocusDistance = it }
            if (wbKelvin == null) res.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { lastCcm = it }
            if (videoMode) {
                val et = res.get(CaptureResult.SENSOR_EXPOSURE_TIME); val iso = res.get(CaptureResult.SENSOR_SENSITIVITY)
                if (et != null && iso != null) videoShot = Shot(et / 1e9, iso.toDouble())
            }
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
    @Volatile var videoShot: Shot? = null

    private fun Double.roundToIntSafe() = kotlin.math.round(this).toInt()

    /** Channel gains for a colour temperature (Tanner Helland's black-body fit), normalised to green. */
    private fun kelvinGains(k: Int): android.hardware.camera2.params.RggbChannelVector {
        val t = k / 100.0
        val r = if (t <= 66) 255.0 else (329.698727446 * Math.pow(t - 60, -0.1332047592)).coerceIn(0.0, 255.0)
        val g = (if (t <= 66) 99.4708025861 * kotlin.math.ln(t) - 161.1195681661 else 288.1221695283 * Math.pow(t - 60, -0.0755148492)).coerceIn(1.0, 255.0)
        val bl = if (t >= 66) 255.0 else if (t <= 19) 1.0 else (138.5177312231 * kotlin.math.ln(t - 10) - 305.0447927307).coerceIn(1.0, 255.0)
        // the light is (r,g,b); gains neutralise it
        val rg = (g / r).toFloat(); val bg = (g / bl).toFloat()
        return android.hardware.camera2.params.RggbChannelVector(rg.coerceIn(0.3f, 6f), 1f, 1f, bg.coerceIn(0.3f, 6f))
    }

    fun refresh() { handler.post { updatePreview() } }

    fun setKelvin(k: Int?) { wbKelvin = k; handler.post { updatePreview() } }
    private val frameShots = LinkedHashMap<Long, Shot>()

    /** Exposure that produced the preview frame with this timestamp (null if unknown yet). */
    fun shotForFrame(ts: Long): Shot? = synchronized(frameShots) {
        frameShots[ts] ?: frameShots.entries.minByOrNull { abs(it.key - ts) }?.takeIf { abs(it.key - ts) < 3_000_000 }?.value
    }

    /** Sets what the preview shows. Long shutters are shortened and made up with ISO so the preview stays live. */
    fun setPreviewExposure(target: Shot) {
        previewTarget = target
        var t = target.t; var iso = target.iso
        val cap = if (photoVideo) 1 / 30.0 else 1 / 20.0      // a running video needs its 30 frames
        if (t > cap) { iso *= t / cap; t = cap }
        iso = iso.coerceIn(module.isoMin, module.isoMax)
        t = t.coerceIn(module.tMin, module.tMax)
        val s = Shot(t, iso)
        if (abs(s.t - previewShot.t) / s.t < 0.01 && abs(s.iso - previewShot.iso) / s.iso < 0.01) return
        previewShot = s
        handler.post { updatePreview() }
    }

    private var previewTarget: Shot? = null

    fun setWb(mode: Int) { awb = mode; handler.post { updatePreview() } }
    fun setJpeg(quality: Int, noise: Int, sharp: Int) { jpegQuality = quality; nr = noise; edge = sharp }

    private fun updatePreview() {
        val s = session ?: return; val d = device ?: return
        try {
            val b = d.createCaptureRequest(if (videoMode || sessRec) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(previewSurface!!)
            if (recording && sessRec && !recPaused) recSurface?.let { b.addTarget(it) }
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

    private data class Tag(val base: String, val raw: Boolean, val jpeg: Boolean, val exifOrientation: Int, val first: Boolean, val loc: android.location.Location?, val heading: Double = Double.NaN, val headingTrue: Boolean = false, val eq: Int = 0,
        val stackN: Int = 0, val stackEv: Double = 0.0, val stackFmt: Fmt = Fmt.RAW,
        /** this frame is this many times darker than a normal one (HDR short frame) */
        val stackGain: Float = 1f,
        /** largest stackGain in the series: headroom kept above white in the merged DNG */
        val stackHdr: Float = 1f,
        /** Denoise level for the merged frame */
        val stackDn: Int = 0)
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

    val busy get() = inFlight.get() + if (swapping) 1 else 0
    /** requests handed to the camera whose exposure has not begun */
    private val notStarted = AtomicInteger(0)
    // progress of a long exposure (or a run of them)
    @Volatile private var expoTotalNs = 0L; @Volatile private var expoAskedAt = 0L; @Volatile private var expoStartAt = 0L
    @Volatile private var expoLeft = 0

    /** 0..1 while a long exposure runs, -1 when there is none */
    fun exposureProgress(): Float {
        val total = expoTotalNs
        if (total == 0L) return -1f
        val now = android.os.SystemClock.elapsedRealtimeNanos()
        // some phones report the start only when the exposure is over: then count from the request
        val from = if (expoStartAt != 0L) expoStartAt else if (now - expoAskedAt > 450_000_000L) expoAskedAt + 200_000_000L else return 0f
        return ((now - from).toDouble() / total).toFloat().coerceIn(0f, 0.99f)
    }

    /** call right before handing stills to the camera */
    private fun announce(list: List<CaptureRequest>) {
        notStarted.addAndGet(list.size)
        val sum = list.sumOf { it.get(CaptureRequest.SENSOR_EXPOSURE_TIME) ?: 0L }
        if (sum >= 400_000_000L) {
            expoStartAt = 0L; expoAskedAt = android.os.SystemClock.elapsedRealtimeNanos(); expoLeft = list.size; expoTotalNs = sum
        }
    }
    private fun exposed() { if (expoTotalNs != 0L && --expoLeft <= 0) expoTotalNs = 0L }
    /** frames exposed since the last startSeries() */
    val seriesCount = AtomicInteger(0)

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
        return Tag(base, wantRaw, wantJpeg, exif, first, location, heading, headingTrue, (module.eqFocal * userZoom.toDouble()).roundToIntSafe())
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
            notStarted.updateAndGet { max(0, it - 1) }
            if (expoTotalNs != 0L && expoStartAt == 0L) expoStartAt = ts + module.tsOffset
            seriesCount.incrementAndGet()
            if (tag.raw) main.post { pp.thumb = runCatching { sensorThumb(thumbProvider?.invoke()) }.getOrNull() }
            // the click would shake a long exposure: play it when the exposure is over
            if (tag.first && !isLong(r)) main.post { onShutter?.invoke() }
        }
        private fun isLong(r: CaptureRequest) = (r.get(CaptureRequest.SENSOR_EXPOSURE_TIME) ?: 0L) >= (LONG_EXPOSURE * 1e9).toLong()
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
            (r.tag as? Tag)?.let { t ->
                if (t.first && isLong(r)) main.post { onShutter?.invoke() }
                if (t.stackN == 0) exposed()
                val o = when (res.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE)) { 0 -> "off"; 1 -> "on"; else -> "not reported" }
                lastStill = "${module.label}: ${Fmt3.shutter((res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L) / 1e9)}, ISO ${res.get(CaptureResult.SENSOR_SENSITIVITY)}, OIS $o"
            }
            val ts = res.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            val p = pending[ts] ?: return
            p.result = res
            pendingRaw.remove(ts)?.let { saveRaw(it, p) }
            if (holding) handler.post { continueHold() }
        }
        override fun onCaptureBufferLost(s: CameraCaptureSession, r: CaptureRequest, target: Surface, frame: Long) {
            val tag = r.tag as? Tag ?: return
            if (tag.stackN > 0) { stackReleased(); stackExec.execute { stackFailed++; stackMaybeFinish() } }
        }
        override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
            val tag = r.tag as? Tag ?: return
            notStarted.updateAndGet { max(0, it - 1) }
            pending.entries.removeAll { it.value.tag === tag }
            if (tag.stackN > 0) { stackReleased(); stackExec.execute { stackFailed++; stackMaybeFinish() }; return }
            exposed()
            if (tag.raw) inFlight.decrementAndGet()
            if (tag.jpeg) inFlight.decrementAndGet()
            main.post { onError?.invoke(ctx.getString(R.string.shot_failed, f.reason)) }
        }
    }

    private fun needRaw(fmt: Fmt) = fmt != Fmt.JPEG && rawReader != null
    private fun needJpeg(fmt: Fmt) = fmt != Fmt.RAW || rawReader == null

    fun capture(shot: Shot, fmt: Fmt, count: Int, deviceRot: Int) = photoGate(needRaw(fmt), needJpeg(fmt), shot.t * count) {
        run post@{
            val s = session ?: return@post
            val list = ArrayList<CaptureRequest>()
            for (i in 0 until count) {
                val tag = makeTag(fmt, deviceRot, i == 0)
                val req = buildStill(shot, tag, deviceRot) ?: return@post
                if (tag.raw) inFlight.incrementAndGet()
                if (tag.jpeg) inFlight.incrementAndGet()
                list += req
            }
            announce(list)
            try {
                if (list.size == 1) s.capture(list[0], stillCallback, handler)
                else s.captureBurst(list, stillCallback, handler)
            } catch (e: Exception) {
                inFlight.set(0); notStarted.set(0); expoTotalNs = 0L
                main.post { onError?.invoke(ctx.getString(R.string.capture_err, e.message ?: "")) }
            }
        }
    }

    /** Continuous shooting while the button is held. */
    fun startHold(shot: Shot, fmt: Fmt, deviceRot: Int) {
        handler.post {
            if (!hasOutputs(needRaw(fmt), needJpeg(fmt))) return@post
            holding = true; holdShot = shot; holdFmt = fmt; holdRot = deviceRot
            continueHold(first = true)
        }
    }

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
        notStarted.incrementAndGet()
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
            val who = artist?.takeIf { it.isNotBlank() }; val mark = watermark && who != null
            saver.execute {
                var data = bytes
                if (mark) runCatching { data = ExifTools.watermark(bytes, "© $who", q) }.onFailure { Log.e(TAG, "mark", it) }
                if (limit > 0 && data.size > limit) runCatching {
                    data = ExifTools.shrink(data, limit, q)
                }.onFailure { Log.e(TAG, "shrink", it) }
                val reencoded = data !== bytes
                val uri = write("$base.jpg", "image/jpeg") { it.write(data) }
                val hd = p?.tag?.heading ?: Double.NaN
                if (uri != null) runCatching {
                    val extra = HashMap<String, String>()
                    // same 35 mm figure as the lens button (the HAL rounds its own differently)
                    p?.tag?.eq?.takeIf { it > 0 }?.let { extra[ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM] = it.toString() }
                    if (!hd.isNaN()) {
                        extra[ExifInterface.TAG_GPS_IMG_DIRECTION] = "${(((hd % 360) + 360) % 360 * 100).toInt()}/100"
                        extra[ExifInterface.TAG_GPS_IMG_DIRECTION_REF] = if (p?.tag?.headingTrue == true) "T" else "M"
                    }
                    who?.let { extra[ExifInterface.TAG_ARTIST] = it; extra[ExifInterface.TAG_COPYRIGHT] = "© $it" }
                    ExifTools.copy(ExifTools.read(bytes), ctx.contentResolver, uri, null, extra)
                }
                done()
                if (uri != null) main.post { onSaved?.invoke(uri, false, bytes) }
            }
        }
    }

    // ---------------- experimental: handheld stack ----------------

    private val stackExec = Executors.newSingleThreadExecutor()
    private var stacker: Stacker? = null
    private var stackRef: TotalCaptureResult? = null
    private var stackChars: CameraCharacteristics? = null
    private var stackTag: Tag? = null
    private var stackThumb: android.graphics.Bitmap? = null
    private var stackGot = 0; private var stackFailed = 0
    @Volatile private var stackGen = 0
    /** frames in the stack being shot, 0 when none */
    @Volatile var stackTotal = 0
    /** (frames merged, frames shot) */
    var onStacked: ((Int, Int) -> Unit)? = null

    /** requests of the running stack not yet given to the camera; the RAW reader holds only STACK_BUF at once */
    private val stackQueue = java.util.ArrayDeque<CaptureRequest>()
    private val stackOut = AtomicInteger(0)

    /** hand the camera the next frames while the RAW reader has room (handler thread) */
    private fun stackFeed() {
        val s = session ?: return
        while (stackQueue.isNotEmpty() && stackOut.get() < STACK_BUF) {
            val r = stackQueue.poll() ?: break
            stackOut.incrementAndGet()
            notStarted.incrementAndGet()
            try { s.capture(r, stillCallback, handler) } catch (e: Exception) { stackOut.decrementAndGet(); notStarted.decrementAndGet(); Log.e(TAG, "stack feed", e) }
        }
    }

    /** a frame left the reader (merged, dropped, lost): make room for the next one */
    private fun stackReleased() { stackOut.updateAndGet { max(0, it - 1) }; handler.post { stackFeed() } }

    /**
     * n short RAW frames, aligned and merged into one DNG as they arrive; extraEv = light they lack against the
     * wanted exposure. [nShort] extra frames [shortGain] times darker (HDR, for the highlights); 0 for a plain stack.
     */
    fun captureStack(frame: Shot, n: Int, extraEv: Double, fmt: Fmt, deviceRot: Int, nShort: Int = 0, shortGain: Float = 1f, denoise: Int = 0) = photoGate(true, false, (n + nShort) * (frame.t + 0.45)) {
        run post@{
            if (session == null || rawReader == null) return@post
            val total = n + nShort
            val hdr = if (nShort > 0) shortGain else 1f
            val base = makeTag(Fmt.RAW, deviceRot, true).copy(raw = true, jpeg = false, stackN = total, stackEv = extraEv, stackFmt = fmt, stackHdr = hdr, stackDn = denoise)
            stackExec.execute {
                for (h in pendingNormals + pendingShorts) runCatching { h.img.close() }
                pendingNormals.clear(); pendingShorts.clear()
                stacker = null; stackRef = null; stackGot = 0; stackFailed = 0; stackTag = base; stackThumb = null
                normalsTotal = n; keptNormals = 0; seenNormals = 0; refShake = null; refSharp = 0f; refMid = 0L
            }
            stackChars = module.chars
            seriesCount.set(0); stackTotal = total
            // short frames go between the normal ones, so both kinds see the same hand movement
            val shortShot = if (frame.t / shortGain >= module.tMin) Shot(frame.t / shortGain, frame.iso)
                else Shot(module.tMin, max(module.isoMin, frame.iso * frame.t / shortGain / module.tMin))
            val every = if (nShort > 0) max(1, n / nShort) else Int.MAX_VALUE
            stackQueue.clear(); stackOut.set(0)
            var shorts = 0
            for (i in 0 until n) {
                buildStill(frame, base.copy(first = i == 0), deviceRot)?.let { stackQueue += it }
                if (shorts < nShort && (i + 1) % every == 0) { buildStill(shortShot, base.copy(first = false, stackGain = shortGain), deviceRot)?.let { stackQueue += it }; shorts++ }
            }
            while (shorts < nShort) { buildStill(shortShot, base.copy(first = false, stackGain = shortGain), deviceRot)?.let { stackQueue += it }; shorts++ }
            inFlight.incrementAndGet()
            // never wait forever for a frame the camera dropped
            val gen = ++stackGen
            handler.postDelayed({ stackExec.execute { if (stackGen == gen && stackTag != null) { stackFailed = stackTag!!.stackN; stackMaybeFinish() } } },
                (total * (frame.t * 1000 + 450) + 8000).toLong())
            stackFeed()
        }
    }

    /** debug (am start ... --ez stackdebug true): also keep every source frame in Android/data/de.kadr/files/stack */
    @Volatile var stackDebug = false

    private fun stackFrame(img: Image, p: Pending) {
        val res = p.result!!
        stackExec.execute {
            // a frame of a stack that was already closed (watchdog): drop it
            if (stackTag?.base != p.tag.base) { img.close(); stackReleased(); return@execute }
            if (stackDebug) runCatching {
                val dir = java.io.File(ctx.getExternalFilesDir(null), "stack").apply { mkdirs() }
                java.io.FileOutputStream(java.io.File(dir, "${p.tag.base}_f%02d.dng".format(stackGot))).use { os ->
                    DngCreator(stackChars ?: module.chars, res).use { it.writeImage(os, img) }
                }
            }.onFailure { Log.e(TAG, "stackdebug", it) }
            val sharp = runCatching { Stacker.sharpness(img) }.getOrDefault(0f)
            // how much the phone turned while this frame was exposed (gyro, same clock as the sensor)
            val t0 = (res.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L) + module.tsOffset
            val t1 = t0 + (res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L) + (res.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: 0L)
            val shake = runCatching { shakeOf?.invoke(t0, t1) }.getOrNull()
            if (stackThumb == null) stackThumb = p.thumb
            val h = Held(img, res, sharp, shake, p.tag.stackGain, (t0 + t1) / 2)
            try {
                if (h.gain > 1f) {
                    val st = stacker
                    if (st == null) pendingShorts += h else { runCatching { st.addShort(img, h.gain, rollTo(h)) }; close(h) }
                } else {
                    seenNormals++
                    if (stacker == null) {
                        pendingNormals += h
                        // the steadiest of the first few frames leads; later frames stream in against it
                        if (pendingNormals.size >= min(REF_POOL, normalsTotal)) chooseRef()
                    } else considerNormal(h)
                }
            } catch (e: Throwable) { Log.e(TAG, "stack", e) }
            stackGot++
            stackMaybeFinish()
        }
    }

    private class Held(val img: Image, val res: TotalCaptureResult, val sharp: Float, val shake: Double?, val gain: Float, val mid: Long)
    /** radians the phone turned between two sensor timestamps, or null without gyro data */
    var shakeOf: ((Long, Long) -> Double?)? = null
    /** signed turn about the lens axis between two sensor timestamps (radians), or null */
    var rollOf: ((Long, Long) -> Double?)? = null
    private var refMid = 0L
    private fun rollTo(h: Held): Double = if (refMid == 0L) 0.0 else runCatching { rollOf?.invoke(refMid, h.mid) }.getOrNull() ?: 0.0
    /** (normal frames kept, normal frames, short frames used) of the last stack */
    @Volatile var lastStackInfo = Triple(0, 0, 0)
    private val pendingNormals = ArrayList<Held>()
    private val pendingShorts = ArrayList<Held>()
    private var normalsTotal = 0; private var seenNormals = 0; private var keptNormals = 0
    private var refShake: Double? = null; private var refSharp = 0f
    /** frames under this share of the sharpest one are left out (shaken during their exposure) */
    private val keepSharp = 0.85f

    private fun close(h: Held) { runCatching { h.img.close() }; stackReleased() }

    private fun chooseRef() {
        if (pendingNormals.isEmpty()) return
        val gyro = pendingNormals.all { it.shake != null }
        val ref = if (gyro) pendingNormals.minByOrNull { it.shake!! }!! else pendingNormals.maxByOrNull { it.sharp }!!
        val hdr = stackTag?.stackHdr ?: 1f
        val st = Stacker(stackChars ?: module.chars, ref.res, ref.img.width, ref.img.height, hdr)
        stacker = st; stackRef = ref.res; stackRefSize = Size(ref.img.width, ref.img.height)
        refShake = ref.shake; refSharp = ref.sharp; refMid = ref.mid
        st.add(ref.img); keptNormals = 1; close(ref)
        for (h in pendingNormals) if (h !== ref) considerNormal(h)
        pendingNormals.clear()
        for (h in pendingShorts) { runCatching { st.addShort(h.img, h.gain, rollTo(h)) }; close(h) }
        pendingShorts.clear()
    }

    private fun considerNormal(h: Held) {
        val st = stacker ?: return close(h)
        val rs = refShake
        val keep = if (rs != null && h.shake != null) h.shake <= max(rs * 1.8, 0.0006) else h.sharp >= refSharp * keepSharp
        if (keep) { runCatching { st.add(h.img, rollTo(h)) }; keptNormals++ }
        close(h)
    }

    private fun mergeHeld() {
        if (stacker == null) chooseRef()
        val st = stacker ?: return
        for (h in pendingShorts) { runCatching { st.addShort(h.img, h.gain, rollTo(h)) }; close(h) }
        pendingShorts.clear()
        lastStackInfo = Triple(keptNormals, seenNormals, st.usedShort)
    }

    private fun stackMaybeFinish() {
        val tag = stackTag ?: return
        if (stackGot + stackFailed < tag.stackN) return
        mergeHeld()
        stackTotal = 0
        val st = stacker; val ref = stackRef; val chars = stackChars
        stacker = null; stackTag = null
        if (st == null || ref == null || chars == null) { done(); return }
        try {
            val buf = st.result(tag.stackDn)
            val dng = DngCreator(chars, ref)
            dng.setOrientation(tag.exifOrientation)
            stackThumb?.let { runCatching { dng.setThumbnail(it) } }
            tag.loc?.let { runCatching { dng.setLocation(it) } }
            val bos = java.io.ByteArrayOutputStream(buf.capacity() + 1_000_000)
            dng.writeByteBuffer(bos, stackRefSize!!, buf, 0)
            dng.close()
            var bytes = bos.toByteArray()
            if (fixRawColor) DngFix.fixCalibration(bytes)
            DngFix.setStacked(bytes, tag.stackEv + kotlin.math.log2(st.headroom.toDouble()), st.used)
            artist?.takeIf { it.isNotBlank() }?.let { a -> bytes = DngFix.setAscii(bytes, mapOf(315 to a, 33432 to "© $a")) }
            if (!tag.heading.isNaN() && tag.loc != null) bytes = DngFix.setGpsDirection(bytes, tag.heading, tag.headingTrue)
            val keepDng = tag.stackFmt != Fmt.JPEG
            val src: Uri? = if (keepDng) write("${tag.base}.dng", "image/x-adobe-dng") { it.write(bytes) }
                else java.io.File(ctx.cacheDir, "${tag.base}.dng").also { it.writeBytes(bytes) }.let { Uri.fromFile(it) }
            if (src != null && tag.stackFmt != Fmt.RAW) runCatching {
                val bmp = PhotoIO.decodeFull(ctx, src)
                try { PhotoIO.saveJpeg(ctx, bmp, "${tag.base}.jpg", src, true, System.currentTimeMillis()) } finally { bmp.recycle() }
            }.onFailure { Log.e(TAG, "stack jpg", it) }
            if (!keepDng) src?.path?.let { java.io.File(it).delete() }
            val used = st.used; val n = lastStackInfo.second
            main.post { onStacked?.invoke(used, n) }
        } catch (e: Throwable) {
            Log.e(TAG, "stack save", e)
            main.post { onError?.invoke("Stack: ${e.message}") }
        }
        done()
    }

    private var stackRefSize: Size? = null

    private fun saveRaw(img: Image, p: Pending) {
        val res = p.result!!
        p.rawDone = true; finish(img.timestamp, p)
        if (p.tag.stackN > 0) { stackFrame(img, p); return }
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
                var bytes = bos.toByteArray()
                if (fixRawColor) DngFix.fixCalibration(bytes)
                // DngCreator already turns the ISP gain (post-RAW boost) into BaselineExposure
                artist?.takeIf { it.isNotBlank() }?.let { a -> bytes = DngFix.setAscii(bytes, mapOf(315 to a, 33432 to "© $a")) }
                if (!p.tag.heading.isNaN() && p.tag.loc != null) bytes = DngFix.setGpsDirection(bytes, p.tag.heading, p.tag.headingTrue)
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

    /** Exposure bracketing: count frames spread by stepEv around the metered exposure. Shutter moves first, ISO when the shutter hits a limit. */
    fun captureBracket(shot: Shot, fmt: Fmt, count: Int, stepEv: Double, deviceRot: Int) =
        photoGate(needRaw(fmt), needJpeg(fmt), shot.t * count * Math.pow(2.0, (count - 1) / 2.0 * stepEv)) {
        run post@{
            val s = session ?: return@post
            val list = ArrayList<CaptureRequest>()
            val half = (count - 1) / 2.0
            for (i in 0 until count) {
                val k = Math.pow(2.0, (i - half) * stepEv)
                var t = shot.t * k; var iso = shot.iso
                if (t > module.tMax) { iso *= t / module.tMax; t = module.tMax }
                if (t < module.tMin) { iso *= t / module.tMin; t = module.tMin }
                iso = iso.coerceIn(module.isoMin, module.isoMax)
                val tag = makeTag(fmt, deviceRot, i == 0)
                val req = buildStill(Shot(t, iso), tag, deviceRot) ?: return@post
                if (tag.raw) inFlight.incrementAndGet()
                if (tag.jpeg) inFlight.incrementAndGet()
                list += req
            }
            announce(list)
            try { s.captureBurst(list, stillCallback, handler) } catch (e: Exception) {
                inFlight.set(0); notStarted.set(0); expoTotalNs = 0L; main.post { onError?.invoke(e.message ?: "bracket") }
            }
        }
    }

    // ---------------- video ----------------

    /** A dummy prepare() sizes the persistent surface's buffers, as the session needs them configured. */
    private fun prepareRecorder() {
        val surf = recSurface ?: return
        for (codec in intArrayOf(android.media.MediaRecorder.VideoEncoder.HEVC, android.media.MediaRecorder.VideoEncoder.H264)) {
            videoCodec = codec
            if (dummyPrepare(surf)) return
        }
    }
    private var videoCodec = android.media.MediaRecorder.VideoEncoder.HEVC

    private fun dummyPrepare(surf: Surface): Boolean {
        return runCatching {
            val f = java.io.File(ctx.cacheDir, "dummy.mp4")
            val r = if (Build.VERSION.SDK_INT >= 31) android.media.MediaRecorder(ctx) else @Suppress("DEPRECATION") android.media.MediaRecorder()
            r.setVideoSource(android.media.MediaRecorder.VideoSource.SURFACE)
            r.setOutputFormat(android.media.MediaRecorder.OutputFormat.MPEG_4)
            r.setOutputFile(f.absolutePath)
            r.setVideoEncoder(videoCodec)
            r.setVideoSize(videoSize.width, videoSize.height)
            r.setVideoFrameRate(videoFps)
            r.setInputSurface(surf)
            r.prepare(); r.release(); f.delete()
        }.onFailure { Log.e(TAG, "dummy rec", it) }.isSuccess
    }

    @SuppressLint("MissingPermission")
    fun startRecording(deviceRot: Int, audio: Boolean, artist: String?) { handler.post { beginRecording(deviceRot, audio, artist) } }

    @SuppressLint("MissingPermission")
    private fun beginRecording(deviceRot: Int, audio: Boolean, artist: String?) {
        run post@{
            if (recording || session == null || recSurface == null) return@post
            try {
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val cv = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, "KADR_${stamp}.mp4")
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, AppSettings.FOLDER)
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                    artist?.let { put(MediaStore.Video.Media.ARTIST, it) }
                }
                val uri = ctx.contentResolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), cv)!!
                val pfd = ctx.contentResolver.openFileDescriptor(uri, "rw")!!
                val r = if (Build.VERSION.SDK_INT >= 31) android.media.MediaRecorder(ctx) else @Suppress("DEPRECATION") android.media.MediaRecorder()
                if (audio) r.setAudioSource(android.media.MediaRecorder.AudioSource.CAMCORDER)
                r.setVideoSource(android.media.MediaRecorder.VideoSource.SURFACE)
                r.setOutputFormat(android.media.MediaRecorder.OutputFormat.MPEG_4)
                r.setOutputFile(pfd.fileDescriptor)
                r.setVideoEncoder(videoCodec)
                val px = videoSize.width.toLong() * videoSize.height
                r.setVideoEncodingBitRate((px * videoFps * 0.12).toInt().coerceIn(8_000_000, 80_000_000))
                r.setVideoFrameRate(videoFps)
                r.setVideoSize(videoSize.width, videoSize.height)
                if (audio) {
                    r.setAudioEncoder(android.media.MediaRecorder.AudioEncoder.AAC)
                    r.setAudioEncodingBitRate(192_000); r.setAudioSamplingRate(48_000); r.setAudioChannels(2)
                }
                r.setOrientationHint(rotation(deviceRot))
                location?.let { r.setLocation(it.latitude.toFloat(), it.longitude.toFloat()) }
                r.setInputSurface(recSurface!!)
                r.prepare()
                recorder = r; recPfd = pfd; recUri = uri
                recording = true; recPaused = false
                updatePreview()
                r.start()
                recKeptMs = 0L; recSince = android.os.SystemClock.elapsedRealtime()
                main.post { onRecState?.invoke(true) }
            } catch (e: Exception) {
                Log.e(TAG, "rec", e)
                recording = false
                recorder?.release(); recorder = null
                recPfd?.close(); recPfd = null
                recUri?.let { runCatching { ctx.contentResolver.delete(it, null, null) } }; recUri = null
                main.post { onError?.invoke(ctx.getString(R.string.video_err, e.message ?: "")); onRecState?.invoke(false) }
                if (photoVideo) endPhotoVideo()
            }
        }
    }

    fun stopRecording() { handler.post { stopRecordingInternal(); if (photoVideo) endPhotoVideo() else updatePreview() } }

    // ---------------- video in photo mode ----------------

    /** a video is running (or starting) while the app stays in photo mode */
    @Volatile var photoVideo = false; private set
    /** the camera is away from the video for a photo it cannot take next to it */
    @Volatile private var swapping = false
    @Volatile private var recPaused = false
    private var swapGen = 0
    private var keepJpeg = false; private var keepRaw = false
    private var recKeptMs = 0L; private var recSince = 0L
    var onRecState: ((Boolean) -> Unit)? = null

    /** length of the running recording without its pauses */
    val recMs: Long get() = recKeptMs + if (recording && !recPaused) android.os.SystemClock.elapsedRealtime() - recSince else 0L

    private fun hasOutputs(raw: Boolean, jpeg: Boolean) = !photoVideo || ((sessRaw || !raw) && (sessJpeg || !jpeg))
    /** false while a photo needs the video paused: no hold-to-shoot then */
    fun canShootBesideVideo(fmt: Fmt) = hasOutputs(needRaw(fmt), needJpeg(fmt))

    /**
     * Records in the photo framing (4:3). First choice is a session holding the video and the full-size photo outputs
     * together; a phone that refuses gets the video alone and leaves it for the moment of each photo (photoGate).
     */
    fun startPhotoVideo(deviceRot: Int, audio: Boolean, artist: String?, wantRaw: Boolean) {
        handler.post {
            if (recording || photoVideo || swapping || videoMode || session == null || stackTotal > 0 || notStarted.get() > 0) return@post
            val map = module.chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
            val all = map.getOutputSizes(android.media.MediaRecorder::class.java).toList()
            val fit = all.filter { it.width <= 1920 }.ifEmpty { all }
            fun err(z: Size) = abs(z.width.toDouble() / z.height - 4.0 / 3)
            val bestErr = fit.minOf { err(it) }
            videoSize = fit.filter { err(it) < bestErr + 0.01 }.maxByOrNull { it.width.toLong() * it.height }!!
            videoFps = 30
            recSurface = android.media.MediaCodec.createPersistentInputSurface()
            prepareRecorder()
            photoVideo = true
            previewTarget?.let { setPreviewExposure(it) }
            val raw = wantRaw && rawReader != null
            val tries = ArrayList<Pair<Boolean, Boolean>>()          // jpeg to raw
            if (raw) tries += true to true
            tries += true to false
            if (raw) tries += false to true
            tries += false to false
            fun attempt(i: Int) {
                if (i == tries.size) {
                    main.post { onError?.invoke(ctx.getString(R.string.video_err, "")); onRecState?.invoke(false) }
                    endPhotoVideo(); return
                }
                val (j, r) = tries[i]
                configure(j, r, true, false, i < tries.size - 1, ok = { keepJpeg = j; keepRaw = r; beginRecording(deviceRot, audio, artist) }, fail = { attempt(i + 1) })
            }
            attempt(0)
        }
    }

    /** back to the plain photo session; the surface goes once nothing uses it */
    private fun endPhotoVideo() {
        photoVideo = false
        previewTarget?.let { setPreviewExposure(it) }
        if (swapping) return                                     // the photo session is already there, swapBack tidies up
        photoSession()
    }

    private fun photoSession() {
        val old = recSurface; recSurface = null
        configure(true, true, false, false, false, ok = { old?.release() }, fail = {
            old?.release(); main.post { onError?.invoke(ctx.getString(R.string.cam_session_fail)) }
        })
    }

    /** Runs [action] when the session has the outputs a photo needs, stepping out of the video if it must. */
    private fun photoGate(raw: Boolean, jpeg: Boolean, seconds: Double, action: () -> Unit) {
        handler.post {
            if (hasOutputs(raw, jpeg)) { if (session != null) action(); return@post }
            if (swapping || !recording) return@post
            swapping = true
            val g = ++swapGen
            recKeptMs = recMs; recPaused = true
            runCatching { recorder?.pause() }
            configure(true, true, false, false, false, ok = {
                val until = android.os.SystemClock.elapsedRealtime() + 1200
                poll(g, { previewFrames >= 5 && (afMode != CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE || lastAf in intArrayOf(2, 4, 5, 6)) }, until) {
                    action()
                    val end = android.os.SystemClock.elapsedRealtime() + (seconds * 1500).toLong() + 8000
                    poll(g, { notStarted.get() == 0 && pending.isEmpty() && pendingRaw.isEmpty() && stackQueue.isEmpty() && stackOut.get() == 0 }, end) { swapBack() }
                }
            }, fail = {
                main.post { onError?.invoke(ctx.getString(R.string.cam_session_fail)) }
                swapBack()
            })
        }
    }

    /** checks [cond] every 40 ms on the camera thread, goes on when it holds or time is up */
    private fun poll(gen: Int, cond: () -> Boolean, until: Long, then: () -> Unit) {
        if (gen != swapGen) return
        if (cond() || android.os.SystemClock.elapsedRealtime() > until) { then(); return }
        handler.postDelayed({ poll(gen, cond, until, then) }, 40)
    }

    private fun swapBack() {
        if (!photoVideo) {                                       // recording was stopped meanwhile
            swapping = false
            if (sessRec || session == null) photoSession() else { recSurface?.release(); recSurface = null }
            return
        }
        configure(keepJpeg, keepRaw, true, false, false, ok = {
            runCatching { recorder?.resume() }.onFailure { Log.e(TAG, "resume", it) }
            recSince = android.os.SystemClock.elapsedRealtime(); recPaused = false; swapping = false
            updatePreview()
        }, fail = {
            swapping = false
            stopRecordingInternal(); endPhotoVideo()
        })
    }

    private fun stopRecordingInternal() {
        if (!recording) return
        recording = false
        main.post { onRecState?.invoke(false) }
        val ok = runCatching { recorder?.stop() }.isSuccess
        recorder?.release(); recorder = null
        recPfd?.close(); recPfd = null
        val u = recUri; recUri = null
        if (u != null) {
            if (ok) {
                val cv = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                ctx.contentResolver.update(u, cv, null, null)
                main.post { onVideoSaved?.invoke(u) }
            } else runCatching { ctx.contentResolver.delete(u, null, null) }
        }
    }

    /** Photo during video: a JPEG from the snapshot stream (video resolution). */
    fun snapshot(deviceRot: Int) {
        handler.post {
            val s = session ?: return@post; val d = device ?: return@post
            val jr = jpegReader ?: run { main.post { onError?.invoke(ctx.getString(R.string.snap_unavailable)) }; return@post }
            val tag = makeTag(Fmt.JPEG, deviceRot, true)
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_VIDEO_SNAPSHOT)
            b.addTarget(jr.surface); b.addTarget(previewSurface!!)
            if (recording) recSurface?.let { b.addTarget(it) }
            fillCommon(b, previewShot, false)
            b.set(CaptureRequest.JPEG_ORIENTATION, rotation(deviceRot))
            b.set(CaptureRequest.JPEG_QUALITY, jpegQuality.coerceIn(50, 100).toByte())
            tag.loc?.let { b.set(CaptureRequest.JPEG_GPS_LOCATION, it) }
            b.setTag(tag)
            inFlight.incrementAndGet()
            try { s.capture(b.build(), stillCallback, handler) } catch (e: Exception) { inFlight.decrementAndGet() }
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

    fun describe(): String = buildString {
        append("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n$debugIds\n")
        if (lastStill.isNotEmpty()) append("last photo: $lastStill\n")
        for (m in modules) {
            val c = m.chars
            val raw = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.RAW_SENSOR)?.joinToString { "${it.width}x${it.height}" }
            val keys = c.availableSessionKeys?.any { it.name == CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE.name } == true
            append("\n[${m.id}] ${m.label}, level ${c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)}\n")
            append("  ISO ${m.isoRange.lower}-${m.isoRange.upper}, shutter ${Fmt3.shutter(m.tMin)}-${Fmt3.shutter(m.tMax)}\n")
            append("  lens stab ${c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.toList()}")
            append(", video stab ${c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.toList()}${if (keys) " (session)" else ""}\n")
            append("  RAW ${raw ?: "no"}, time source ${c.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)}\n")
        }
    }

    /** Horizontal field of view in degrees (for info line). */
    fun fov(m: Module): Int {
        val ps = m.chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)!!
        val f = m.chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)!!.first()
        return Math.toDegrees(2 * atan(ps.width / (2.0 * f))).toInt()
    }
}
