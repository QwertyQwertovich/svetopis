package de.kadr

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Debug only (am start ... --ez probe true): tries vendor ways to get exposures longer than
 * the advertised range and ISO above it, and writes what the camera actually delivered.
 */
object Probe {
    private fun kL(n: String) = CaptureRequest.Key(n, Long::class.java)
    private fun kI(n: String) = CaptureRequest.Key(n, Int::class.java)
    private fun kB(n: String) = CaptureRequest.Key(n, Byte::class.java)

    class Case(val name: String, val sessionType: Int, val fill: (CaptureRequest.Builder) -> Unit)

    @SuppressLint("MissingPermission")
    fun run(ctx: Context, camId: String, done: (String) -> Unit) {
        val th = HandlerThread("probe").apply { start() }
        val h = Handler(th.looper)
        val out = StringBuilder()
        val mgr = ctx.getSystemService(CameraManager::class.java)
        val s1 = 1_000_000_000L
        fun manual(b: CaptureRequest.Builder, t: Long, iso: Int) {
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, t)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, t)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
        }
        fun nubia(b: CaptureRequest.Builder, t: Long, iso: Int, mode: Boolean = true, tag: Boolean = true) {
            manual(b, t, iso)
            if (mode) runCatching { b.set(kI("com.nubia.chi.slow_shutter_mode"), 1) }
            if (tag) runCatching { b.set(kL("com.nubia.chi.exposuretime"), t) }
        }
        val ON = CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON; val OFF = CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
        fun ois(b: CaptureRequest.Builder, m: Int) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, m)
        }
        val cases = listOf(
            Case("ois ON a", SessionConfiguration.SESSION_REGULAR) { ois(it, ON) },
            Case("ois OFF a", SessionConfiguration.SESSION_REGULAR) { ois(it, OFF) },
            Case("ois ON b", SessionConfiguration.SESSION_REGULAR) { ois(it, ON) },
            Case("ois OFF b", SessionConfiguration.SESSION_REGULAR) { ois(it, OFF) },
        )
        Thread {
            val dev = arrayOfNulls<CameraDevice>(1)
            val open = CountDownLatch(1)
            mgr.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) { dev[0] = d; open.countDown() }
                override fun onDisconnected(d: CameraDevice) { open.countDown() }
                override fun onError(d: CameraDevice, e: Int) { out.append("open error $e\n"); open.countDown() }
            }, h)
            open.await(5, TimeUnit.SECONDS)
            val d = dev[0]
            if (d == null) { done(out.append("no device").toString()); return@Thread }
            for (c in cases) {
                val reader = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 4)
                val lum = ArrayList<Int>()
                val shifts = ArrayList<Double>()
                var prevSmall: IntArray? = null
                reader.setOnImageAvailableListener({ r ->
                    r.acquireLatestImage()?.let { im ->
                        val p = im.planes[0]; val buf = p.buffer; var sum = 0L; var n = 0
                        var y = 0
                        while (y < im.height) { var x = 0; while (x < im.width) { sum += buf.get(y * p.rowStride + x).toInt() and 0xFF; n++; x += 16 }; y += 16 }
                        synchronized(lum) { lum += (sum / n).toInt() }
                        // 80x60 luma, best whole-pixel shift vs previous frame within ±6
                        val sw = 80; val sh = 60; val sm = IntArray(sw * sh)
                        for (yy in 0 until sh) for (xx in 0 until sw) sm[yy * sw + xx] = buf.get((yy * im.height / sh) * p.rowStride + xx * im.width / sw).toInt() and 0xFF
                        prevSmall?.let { pv ->
                            var best = Long.MAX_VALUE; var bdx = 0; var bdy = 0
                            for (dy in -6..6) for (dx in -6..6) {
                                var sad = 0L
                                for (yy in 8 until sh - 8) for (xx in 8 until sw - 8) sad += kotlin.math.abs(sm[yy * sw + xx] - pv[(yy + dy) * sw + xx + dx])
                                if (sad < best) { best = sad; bdx = dx; bdy = dy }
                            }
                            synchronized(lum) { shifts += kotlin.math.hypot(bdx.toDouble(), bdy.toDouble()) }
                        }
                        prevSmall = sm
                        im.close()
                    }
                }, h)
                val sess = arrayOfNulls<CameraCaptureSession>(1)
                val ready = CountDownLatch(1)
                try {
                    val cfg = SessionConfiguration(c.sessionType, listOf(OutputConfiguration(reader.surface)),
                        { r -> h.post(r) }, object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) { sess[0] = s; ready.countDown() }
                            override fun onConfigureFailed(s: CameraCaptureSession) { ready.countDown() }
                        })
                    d.createCaptureSession(cfg)
                } catch (e: Throwable) { out.append("${c.name}: session ${e.javaClass.simpleName} ${e.message}\n"); reader.close(); continue }
                ready.await(5, TimeUnit.SECONDS)
                val s = sess[0]
                if (s == null) { out.append("${c.name}: configure failed\n"); reader.close(); continue }
                val res = ArrayList<String>()
                var resOis = -2
                try {
                    val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                    b.addTarget(reader.surface)
                    c.fill(b)
                    s.setRepeatingRequest(b.build(), object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(x: CameraCaptureSession, q: CaptureRequest, r: TotalCaptureResult) {
                            val t = r.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                            val f = r.get(CaptureResult.SENSOR_FRAME_DURATION) ?: 0L
                            val iso = r.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
                            val boost = r.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 0
                            synchronized(res) { res += "t=%.4f f=%.4f iso=%d boost=%d".format(t / 1e9, f / 1e9, iso, boost) }
                        }
                    }, h)
                    Thread.sleep(6000)
                    s.stopRepeating()
                } catch (e: Throwable) { res += "req ${e.javaClass.simpleName} ${e.message}" }
                synchronized(res) { out.append("${c.name}: frames=${res.size} last=${res.takeLast(1)} luma=${synchronized(lum) { lum.takeLast(1) }} jitter=${synchronized(lum) { "%.2f px/frame over %d".format(shifts.average(), shifts.size) }} oisRes=${resOis}\n") }
                s.close(); Thread.sleep(400); reader.close()
            }
            d.close()
            val f = File(ctx.getExternalFilesDir(null), "probe.txt"); f.writeText(out.toString())
            th.quitSafely()
            done(out.toString())
        }.start()
    }
}
