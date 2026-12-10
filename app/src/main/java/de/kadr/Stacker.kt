package de.kadr

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.media.Image
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Experimental handheld "long exposure": several short RAW frames are aligned to the first one
 * and averaged in the Bayer domain. Shifts are whole 2x2 Bayer cells, so the colour pattern stays intact.
 * Where a frame differs from the reference by more than its noise (something moved), only the reference is used.
 * Output: 16-bit Bayer data with black 0 and white 65535, like the merged RAWs of other phones.
 */
class Stacker(chars: CameraCharacteristics, ref: CaptureResult, private val w: Int, private val h: Int, val headroom: Float = 1f) {
    private val qw = w / 2; private val qh = h / 2
    private val black = FloatArray(4)                 // by (row % 2) * 2 + col % 2
    private val white: Float
    private val range: Float
    private val noiseS: Double; private val noiseO: Double
    private val cfa = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0

    private val acc = FloatArray(w * h)
    /** summed weights per 2x2 cell (the reference counts 1) */
    private val cnt = FloatArray(qw * qh)
    private val frame = ShortArray(w * h)
    private var refPyr: Array<IntArray>? = null
    private val pyrW = IntArray(LEVELS); private val pyrH = IntArray(LEVELS)
    var frames = 0; private set
    var used = 0; private set
    var usedShort = 0; private set
    private val refMax = ShortArray(qw * qh)
    private var accS: FloatArray? = null
    private val cntS = FloatArray(qw * qh)

    init {
        val dyn = ref.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        val pat = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        for (r in 0..1) for (c in 0..1) black[r * 2 + c] = dyn?.getOrNull(r * 2 + c) ?: pat?.getOffsetForIndex(c, r)?.toFloat() ?: 64f
        white = (ref.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL) ?: chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()
        range = white - black.average().toFloat()
        val np = ref.get(CaptureResult.SENSOR_NOISE_PROFILE)
        noiseS = np?.map { it.first }?.average() ?: 0.0005
        noiseO = np?.map { it.second }?.average() ?: 0.00002
        var lw = qw; var lh = qh
        for (l in 0 until LEVELS) { pyrW[l] = lw; pyrH[l] = lh; lw /= 2; lh /= 2 }
    }

    private fun read(img: Image) {
        val p = img.planes[0]
        val buf = p.buffer.order(ByteOrder.LITTLE_ENDIAN)
        val rs = p.rowStride
        val sb = buf.asShortBuffer()
        for (y in 0 until h) { sb.position(y * rs / 2); sb.get(frame, y * w, w) }
    }

    /** quad luma (sum of the 2x2 cell), then halving levels */
    private fun pyramid(): Array<IntArray> {
        val out = Array(LEVELS) { IntArray(pyrW[it] * pyrH[it]) }
        val q = out[0]
        for (y in 0 until qh) {
            val r0 = 2 * y * w; val r1 = r0 + w
            for (x in 0 until qw) {
                val c = 2 * x
                q[y * qw + x] = (frame[r0 + c].toInt() and 0xFFFF) + (frame[r0 + c + 1].toInt() and 0xFFFF) +
                    (frame[r1 + c].toInt() and 0xFFFF) + (frame[r1 + c + 1].toInt() and 0xFFFF)
            }
        }
        for (l in 1 until LEVELS) {
            val a = out[l - 1]; val aw = pyrW[l - 1]; val b = out[l]; val bw = pyrW[l]
            for (y in 0 until pyrH[l]) for (x in 0 until bw) {
                val i = 2 * y * aw + 2 * x
                b[y * bw + x] = (a[i] + a[i + 1] + a[i + aw] + a[i + aw + 1]) shr 2
            }
        }
        return out
    }

    private fun sad(a: IntArray, b: IntArray, lw: Int, lh: Int, dx: Int, dy: Int, step: Int, mx: Int, my: Int): Long {
        var s = 0L
        var y = my
        while (y < lh - my) {
            val ra = y * lw; val rb = (y + dy) * lw + dx
            var x = mx
            while (x < lw - mx) { s += abs(a[ra + x] - b[rb + x]); x += step }
            y += step
        }
        return s
    }

    /** whole-cell shift that maps the reference onto this frame (frame = ref shifted by d) */
    private fun align(ref: Array<IntArray>, cur: Array<IntArray>): Pair<Int, Int> {
        var dx = 0; var dy = 0
        for (l in LEVELS - 1 downTo 0) {
            val lw = pyrW[l]; val lh = pyrH[l]
            val r = if (l == LEVELS - 1) 10 else 2
            val margin = max(r + abs(dx) + 2, lw / 10)
            val mY = max(r + abs(dy) + 2, lh / 10)
            val step = if (l >= 2) 1 else if (l == 1) 2 else 4
            var best = Long.MAX_VALUE; var bx = dx; var by = dy
            for (yy in dy - r..dy + r) for (xx in dx - r..dx + r) {
                if (abs(xx) >= margin || abs(yy) >= mY) continue
                val s = sad(ref[l], cur[l], lw, lh, xx, yy, step, margin, mY)
                if (s < best) { best = s; bx = xx; by = yy }
            }
            dx = bx; dy = by
            if (l > 0) { dx *= 2; dy *= 2 }
        }
        return dx to dy
    }

    fun add(img: Image, roll: Double = 0.0) {
        read(img)
        frames++
        val pyr = pyramid()
        val ref = refPyr
        if (ref == null) {
            refPyr = pyr
            for (y in 0 until h) for (x in 0 until w) {
                val i = y * w + x
                acc[i] = (frame[i].toInt() and 0xFFFF) - black[(y and 1) * 2 + (x and 1)]
            }
            for (qy in 0 until qh) for (qx in 0 until qw) {
                val o = 2 * qy * w + 2 * qx
                refMax[qy * qw + qx] = max(max(frame[o].toInt() and 0xFFFF, frame[o + 1].toInt() and 0xFFFF),
                    max(frame[o + w].toInt() and 0xFFFF, frame[o + w + 1].toInt() and 0xFFFF)).toShort()
            }
            cnt.fill(1f); used = 1
            return
        }
        val (fx, fy) = flowFor(ref, pyr, roll)
        val q0 = ref[0]
        val bSum = black.sum()
        var taken = 0L
        val ch = FloatArray(4)
        // pass 1: per cell, mismatch against the reference in units of the expected noise
        val mm = mis
        mm.fill(9f)
        forEachSample(fx, fy) { qx, qy, X, Y ->
            var lum = 0f
            for (c in 0..3) lum += (frame[(2 * Y + (c shr 1)) * w + 2 * X + (c and 1)].toInt() and 0xFFFF) - black[c]
            val a = q0[qy * qw + qx] - bSum
            val xn = (max(a, 0f) / 4f / range).toDouble()
            val v = 8.0 * (noiseS * xn + noiseO) * range * range + 16.0
            val d = (a - lum).toDouble()
            mm[qy * qw + qx] = (d * d / v).toFloat()
        }
        // a 3x3 patch decides: one noisy cell says little, a patch that does not match is misaligned or moved
        boxMean3(mm, misTmp)
        forEachSample(fx, fy) { qx, qy, X, Y ->
            var lum = 0f
            for (c in 0..3) {
                ch[c] = (frame[(2 * Y + (c shr 1)) * w + 2 * X + (c and 1)].toInt() and 0xFFFF) - black[c]; lum += ch[c]
            }
            val m = mm[qy * qw + qx]
            val wt = (1f - (m - 1.6f) / 2.4f).coerceIn(0f, 1f)
            if (wt < 0.02f) return@forEachSample
            cnt[qy * qw + qx] += wt
            if (wt > 0.5f) taken++
            val o = 2 * qy * w + 2 * qx
            acc[o] += ch[0] * wt; acc[o + 1] += ch[1] * wt; acc[o + w] += ch[2] * wt; acc[o + w + 1] += ch[3] * wt
        }
        if (taken > qw.toLong() * qh / 4) used++
    }

    /**
     * HDR: a frame exposed [gain] times shorter. It only fills the bright parts, where the normal frames
     * (and the reference) clip or come close; scaled back up by [gain] it lands above the old white.
     */
    fun addShort(img: Image, gain: Float, roll: Double = 0.0) {
        val ref = refPyr ?: return
        val accS = accS ?: FloatArray(w * h).also { accS = it }
        read(img)
        val pyr = pyramid()
        // compare like with like: brighten the short frame's luma for the search
        for (l in pyr) for (k in l.indices) l[k] = min((l[k] * gain).toInt(), 4 * white.toInt())
        // a short frame's brightened luma is a poor judge of the turn direction: only use one already known
        val (fx, fy) = flowFor(ref, pyr, if (rollSign != 0) roll else 0.0)
        val q0 = ref[0]
        val bSum = black.sum()
        val near = black.average().toFloat() + 0.5f * range
        val clip = black.average().toFloat() + 0.95f * range
        val ch = FloatArray(4)
        var taken = 0L
        forEachSample(fx, fy) { qx, qy, X, Y ->
            val rm = refMax[qy * qw + qx].toInt() and 0xFFFF
            if (rm < near) return@forEachSample                  // not needed here
            var lum = 0f
            var clipped = false
            for (c in 0..3) {
                val raw = frame[(2 * Y + (c shr 1)) * w + 2 * X + (c and 1)].toInt() and 0xFFFF
                if (raw >= white - 2) clipped = true
                ch[c] = (raw - black[c]) * gain; lum += ch[c]
            }
            // one channel at white means the cell's colour is unknown: the whole cell goes to the top, uncoloured
            if (clipped) { for (c in 0..3) ch[c] = range * headroom; lum = 4 * range * headroom }
            var wt = 1f
            // the reference clips here, so the true value is at least near white: a darker short cell is misplaced
            if (rm >= clip && lum < 4f * 0.6f * range) return@forEachSample
            if (rm < clip) {                                    // reference still valid there: weigh down what moved
                val a = q0[qy * qw + qx] - bSum
                val xn = (max(a, 0f) / 4f / range).toDouble()
                val v = 8.0 * (noiseS * xn + noiseO) * range * range * gain * gain
                val d = (a - lum).toDouble()
                val c2 = 4.0 * v + 64.0
                wt = (c2 / (c2 + d * d * d * d / c2)).toFloat()
                if (wt < 0.02f) return@forEachSample
            }
            cntS[qy * qw + qx] += wt
            taken++
            val o = 2 * qy * w + 2 * qx
            accS[o] += ch[0] * wt; accS[o + 1] += ch[1] * wt; accS[o + w] += ch[2] * wt; accS[o + w + 1] += ch[3] * wt
        }
        if (taken > 0) usedShort++
    }

    /** sign of the gyro roll in sensor coordinates: 0 unknown yet, else +1 / -1 (found on the first clear turn) */
    private var rollSign = 0

    /**
     * Global then per-tile sub-cell shift grid that maps the reference onto [pyr]. [roll] (radians, from the gyro)
     * seeds each tile with the shift a turn about the lens axis would cause there, so corners stay in reach.
     */
    private fun flowFor(ref: Array<IntArray>, pyr: Array<IntArray>, roll: Double = 0.0): Pair<FloatArray, FloatArray> {
        val (gdx, gdy) = align(ref, pyr)
        if (abs(roll) < 2e-4) return tiles(ref, pyr, gdx, gdy, 0.0).let { it.first to it.second }
        if (rollSign != 0) return tiles(ref, pyr, gdx, gdy, roll * rollSign).let { it.first to it.second }
        val a = tiles(ref, pyr, gdx, gdy, roll); val b = tiles(ref, pyr, gdx, gdy, -roll)
        if (abs(roll) > 8e-4) rollSign = if (a.third <= b.third) 1 else -1
        return if (a.third <= b.third) a.first to a.second else b.first to b.second
    }

    /** SAD of a tile of size ts at (x0, y0) on level l, frame shifted by (dx, dy), sampling every [step] */
    private fun tileSad(a: IntArray, b: IntArray, lw: Int, lh: Int, x0: Int, y0: Int, ts: Int, dx: Int, dy: Int, step: Int): Long {
        if (x0 + dx < 0 || y0 + dy < 0 || x0 + ts + dx > lw || y0 + ts + dy > lh || x0 < 0 || y0 < 0 || x0 + ts > lw || y0 + ts > lh) return Long.MAX_VALUE
        var s = 0L
        var y = 0
        while (y < ts) {
            val ra = (y0 + y) * lw + x0; val rb = (y0 + y + dy) * lw + x0 + dx
            var x = 0
            while (x < ts) { s += abs(a[ra + x] - b[rb + x]); x += step }
            y += step
        }
        return s
    }

    /**
     * Per-tile shifts, found coarse-to-fine on the tile's own pyramid (level 2 wide, then 1 and 0 narrow), so a
     * tile that drifted far from the global shift (lens distortion, turning hands) still finds its place.
     */
    private fun tiles(ref: Array<IntArray>, pyr: Array<IntArray>, gdx: Int, gdy: Int, theta: Double): Triple<FloatArray, FloatArray, Long> {
        val fx = FloatArray(TX * TY); val fy = FloatArray(TX * TY)
        var total = 0L
        val ccx = qw / 2f; val ccy = qh / 2f
        val ts0 = 64
        for (ty in 0 until TY) for (tx in 0 until TX) {
            val cx = ((tx + 0.5f) * qw / TX).toInt(); val cy = ((ty + 0.5f) * qh / TY).toInt()
            val rx = cx - ccx; val ry = cy - ccy
            var ox = gdx + ((rx * kotlin.math.cos(theta) - ry * kotlin.math.sin(theta)) - rx).roundToInt()
            var oy = gdy + ((rx * kotlin.math.sin(theta) + ry * kotlin.math.cos(theta)) - ry).roundToInt()
            // level 2: wide search
            run {
                val l = 2; val lw = pyrW[l]; val lh = pyrH[l]; val ts = ts0 / 4
                val x0 = (cx / 4 - ts / 2).coerceIn(0, lw - ts); val y0 = (cy / 4 - ts / 2).coerceIn(0, lh - ts)
                var best = Long.MAX_VALUE; var bx = ox / 4; var by = oy / 4
                for (dy in oy / 4 - 5..oy / 4 + 5) for (dx in ox / 4 - 5..ox / 4 + 5) {
                    val sd = tileSad(ref[l], pyr[l], lw, lh, x0, y0, ts, dx, dy, 1)
                    if (sd < best) { best = sd; bx = dx; by = dy }
                }
                ox = bx * 4; oy = by * 4
            }
            // level 1: refine
            run {
                val l = 1; val lw = pyrW[l]; val lh = pyrH[l]; val ts = ts0 / 2
                val x0 = (cx / 2 - ts / 2).coerceIn(0, lw - ts); val y0 = (cy / 2 - ts / 2).coerceIn(0, lh - ts)
                var best = Long.MAX_VALUE; var bx = ox / 2; var by = oy / 2
                for (dy in oy / 2 - 2..oy / 2 + 2) for (dx in ox / 2 - 2..ox / 2 + 2) {
                    val sd = tileSad(ref[l], pyr[l], lw, lh, x0, y0, ts, dx, dy, 1)
                    if (sd < best) { best = sd; bx = dx; by = dy }
                }
                ox = bx * 2; oy = by * 2
            }
            // level 0: final, with a sub-cell parabola
            val x0 = (cx - ts0 / 2).coerceIn(0, qw - ts0); val y0 = (cy - ts0 / 2).coerceIn(0, qh - ts0)
            val r = 2
            val sads = Array(2 * r + 1) { LongArray(2 * r + 1) }
            var best = Long.MAX_VALUE; var bx = 0; var by = 0
            for (dy in -r..r) for (dx in -r..r) {
                val sd = tileSad(ref[0], pyr[0], qw, qh, x0, y0, ts0, ox + dx, oy + dy, 2)
                sads[dy + r][dx + r] = sd
                if (sd < best) { best = sd; bx = dx; by = dy }
            }
            if (best == Long.MAX_VALUE) { fx[ty * TX + tx] = ox.toFloat(); fy[ty * TX + tx] = oy.toFloat(); continue }
            total += best
            fun para(m: Long, p: Long, n: Long): Float {
                if (m == Long.MAX_VALUE || n == Long.MAX_VALUE) return 0f
                val d = (m - 2 * p + n).toFloat(); return if (d <= 0f) 0f else (0.5f * (m - n) / d).coerceIn(-0.5f, 0.5f)
            }
            val sx = if (bx > -r && bx < r) para(sads[by + r][bx + r - 1], sads[by + r][bx + r], sads[by + r][bx + r + 1]) else 0f
            val sy = if (by > -r && by < r) para(sads[by + r - 1][bx + r], sads[by + r][bx + r], sads[by + r + 1][bx + r]) else 0f
            fx[ty * TX + tx] = ox + bx + sx; fy[ty * TX + tx] = oy + by + sy
        }
        median3(fx); median3(fy)
        return Triple(fx, fy, total)
    }

    /** every output cell with the nearest source cell (X, Y) of the current frame under the shift grid */
    private inline fun forEachSample(fx: FloatArray, fy: FloatArray, body: (Int, Int, Int, Int) -> Unit) {
        for (qy in 0 until qh) {
            val gy = (qy.toFloat() * TY / qh - 0.5f).coerceIn(0f, TY - 1f)
            val gy0 = min(gy.toInt(), TY - 2); val wy = gy - gy0
            for (qx in 0 until qw) {
                val gx = (qx.toFloat() * TX / qw - 0.5f).coerceIn(0f, TX - 1f)
                val gx0 = min(gx.toInt(), TX - 2); val wx = gx - gx0
                val i00 = gy0 * TX + gx0
                val dxf = (fx[i00] * (1 - wx) + fx[i00 + 1] * wx) * (1 - wy) + (fx[i00 + TX] * (1 - wx) + fx[i00 + TX + 1] * wx) * wy
                val dyf = (fy[i00] * (1 - wx) + fy[i00 + 1] * wx) * (1 - wy) + (fy[i00 + TX] * (1 - wx) + fy[i00 + TX + 1] * wx) * wy
                val sx = qx + dxf; val sy = qy + dyf
                if (sx < -0.4f || sy < -0.4f || sx > qw - 0.6f || sy > qh - 0.6f) continue
                // nearest Bayer cell: interpolating inside a channel plane would soften every frame
                body(qx, qy, (sx + 0.5f).toInt(), (sy + 0.5f).toInt())
            }
        }
    }

    private val mis = FloatArray(qw * qh)
    private val misTmp = FloatArray(qw * qh)

    private fun boxMean3(f: FloatArray, tmp: FloatArray) {
        for (y in 0 until qh) for (x in 0 until qw) {
            val i = y * qw + x
            val l = if (x > 0) f[i - 1] else f[i]; val r = if (x < qw - 1) f[i + 1] else f[i]
            tmp[i] = (l + f[i] + r) / 3f
        }
        for (y in 0 until qh) for (x in 0 until qw) {
            val i = y * qw + x
            val u = if (y > 0) tmp[i - qw] else tmp[i]; val d = if (y < qh - 1) tmp[i + qw] else tmp[i]
            f[i] = (u + tmp[i] + d) / 3f
        }
    }

    private fun median3(f: FloatArray) {
        val src = f.copyOf()
        val tmp = FloatArray(9)
        for (y in 0 until TY) for (x in 0 until TX) {
            var n = 0
            for (yy in max(0, y - 1)..min(TY - 1, y + 1)) for (xx in max(0, x - 1)..min(TX - 1, x + 1)) tmp[n++] = src[yy * TX + xx]
            java.util.Arrays.sort(tmp, 0, n)
            f[y * TX + x] = tmp[n / 2]
        }
    }

    /**
     * Average, scaled to PEDESTAL..65535 over the sensor's own black..white divided by [headroom]
     * (HDR keeps the brightest parts above the old white). Bright cells blend into the short frames.
     */
    fun result(denoise: Int = Denoise.OFF): ByteBuffer {
        val out = ByteBuffer.allocateDirect(w * h * 2).order(ByteOrder.LITTLE_ENDIAN)
        val k = (65535f - PEDESTAL) / (range * headroom)
        val s = accS
        val b0 = black.average().toFloat()
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            val q = (y / 2) * qw + x / 2
            var v = acc[i] / cnt[q]
            val rm = (refMax[q].toInt() and 0xFFFF) - b0
            val cs = cntS[q]
            if (s != null) {
                if (cs >= 0.5f) {
                    // 0 below 70 % of white in the reference, 1 from 95 % on
                    val t = ((rm - 0.7f * range) / (0.25f * range)).coerceIn(0f, 1f)
                    val wS = t * t * (3 - 2 * t)
                    v = v * (1 - wS) + s[i] / cs * wS
                }
            }
            acc[i] = v
        }
        // the merge left noise of about one frame divided by the frames used
        Denoise.apply(acc, w, h, cfa, range, noiseS / max(used, 1), noiseO / max(used, 1), denoise)
        for (i in 0 until w * h) out.putShort((PEDESTAL + acc[i] * k).roundToInt().coerceIn(0, 65535).toShort())
        out.rewind()
        return out
    }

    companion object {
        private const val LEVELS = 5; private const val TX = 16; private const val TY = 12
        /** black level of the merged DNG */
        const val PEDESTAL = 1024

        /** quick gradient energy of the centre of a RAW frame (2x2 cell sums, sparse) */
        fun sharpness(img: Image): Float {
            val p = img.planes[0]; val sb = p.buffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val rs = p.rowStride / 2; val w = img.width; val h = img.height
            fun q(x: Int, y: Int): Int = (sb.get(y * rs + x).toInt() and 0xFFFF) + (sb.get(y * rs + x + 1).toInt() and 0xFFFF) +
                (sb.get((y + 1) * rs + x).toInt() and 0xFFFF) + (sb.get((y + 1) * rs + x + 1).toInt() and 0xFFFF)
            var g = 0.0; var m = 0.0; var n = 0
            var y = h / 4 and 1.inv()
            while (y < 3 * h / 4) {
                var x = w / 4 and 1.inv()
                while (x < 3 * w / 4) {
                    val c = q(x, y); val dx = q(x + 2, y) - c; val dy = q(x, y + 2) - c
                    g += (dx * dx + dy * dy).toDouble(); m += c; n++
                    x += 6
                }
                y += 6
            }
            val mean = m / max(n, 1)
            return (g / max(n, 1) / max(mean * mean, 1.0)).toFloat()
        }
    }
}
