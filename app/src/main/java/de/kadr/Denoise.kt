package de.kadr

import kotlin.math.max
import kotlin.math.min

/**
 * Noise reduction on Bayer data (linear, black already subtracted), done on 2x2 cells:
 * every cell becomes luma Y, two colour differences Cr / Cb and the green split Gd. Colour noise is smoothed
 * strongly with a guided filter that follows the edges of Y; luma only gently, with a self-guided filter whose
 * strength follows the noise expected at each brightness. The result is Bayer data again (still a RAW).
 */
object Denoise {
    const val OFF = 0
    const val COLOUR = 1
    const val LUMA = 2
    const val STRONG = 3

    /**
     * [v] w*h values in sensor units above black. [cfa] = CameraCharacteristics colour filter arrangement.
     * Noise of one pixel at level x: (s * x / range + o) * range^2 (already divided by the frames merged).
     */
    fun apply(v: FloatArray, w: Int, h: Int, cfa: Int, range: Float, s: Double, o: Double, level: Int) {
        if (level == OFF) return
        val qw = w / 2; val qh = h / 2; val n = qw * qh
        // positions of R, G1, G2, B inside the cell, index (row % 2) * 2 + col % 2
        val (iR, iG1, iG2, iB) = when (cfa) {
            1 -> intArrayOf(1, 0, 3, 2)   // GRBG
            2 -> intArrayOf(2, 0, 3, 1)   // GBRG
            3 -> intArrayOf(3, 1, 2, 0)   // BGGR
            else -> intArrayOf(0, 1, 2, 3) // RGGB
        }
        val Y = FloatArray(n); val cr = FloatArray(n); val cb = FloatArray(n); val gd = FloatArray(n)
        for (qy in 0 until qh) for (qx in 0 until qw) {
            val o0 = 2 * qy * w + 2 * qx
            fun px(i: Int) = v[o0 + (i shr 1) * w + (i and 1)]
            val r = px(iR); val g1 = px(iG1); val g2 = px(iG2); val b = px(iB)
            val gm = (g1 + g2) / 2
            val q = qy * qw + qx
            Y[q] = (r + g1 + g2 + b) / 4; cr[q] = r - gm; cb[q] = b - gm; gd[q] = g1 - g2
        }
        // noise variance of Y (a mean of 4 pixels) at level x
        fun varY(x: Float): Float = (((s * max(x, 0f) / range + o) * range * range) / 4).toFloat()
        val tmp = Tmp(n)
        // colour: average only neighbours alike in brightness and in colour, so colour edges and small
        // coloured things keep their colour while the colour grain goes
        chromaBilateral(Y, cr, cb, qw, qh, if (level == STRONG) 6 else 4, if (level == STRONG) 2 else 1, ::varY)
        guided(Y, gd, qw, qh, 2, tmp) { m -> 6f * varY(m) }
        if (level >= LUMA) {
            val k = if (level == STRONG) 3f else 1.2f
            val src = Y.copyOf()
            guided(src, Y, qw, qh, if (level == STRONG) 3 else 2, tmp) { m -> k * varY(m) }
        }
        for (qy in 0 until qh) for (qx in 0 until qw) {
            val q = qy * qw + qx
            val gm = Y[q] - (cr[q] + cb[q]) / 4
            val o0 = 2 * qy * w + 2 * qx
            fun put(i: Int, x: Float) { v[o0 + (i shr 1) * w + (i and 1)] = x }
            put(iR, cr[q] + gm); put(iB, cb[q] + gm); put(iG1, gm + gd[q] / 2); put(iG2, gm - gd[q] / 2)
        }
    }

    /** joint bilateral on (cr, cb): weights from the luma and the colour difference against their noise */
    private fun chromaBilateral(Y: FloatArray, cr: FloatArray, cb: FloatArray, w: Int, h: Int, r: Int, step: Int, varY: (Float) -> Float) {
        val oCr = FloatArray(cr.size); val oCb = FloatArray(cb.size)
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            val vy = varY(Y[i]).coerceAtLeast(1e-3f)
            val ky = 1f / (2f * 9f * vy)                 // 3 sigma of luma noise
            val kc = 1f / (2f * 9f * 6f * vy)            // chroma noise ~ 6x the luma variance
            var sw = 0f; var sr = 0f; var sb = 0f
            var dy = -r
            while (dy <= r) {
                val yy = y + dy
                if (yy in 0 until h) {
                    var dx = -r
                    while (dx <= r) {
                        val xx = x + dx
                        if (xx in 0 until w) {
                            val j = yy * w + xx
                            val a = Y[j] - Y[i]; val b = cr[j] - cr[i]; val c = cb[j] - cb[i]
                            val e = a * a * ky + (b * b + c * c) * kc
                            if (e < 6f) {
                                val wt = 1f / (1f + e + 0.5f * e * e)   // cheap exp(-e)
                                sw += wt; sr += wt * cr[j]; sb += wt * cb[j]
                            }
                        }
                        dx += step
                    }
                }
                dy += step
            }
            oCr[i] = sr / sw; oCb[i] = sb / sw
        }
        System.arraycopy(oCr, 0, cr, 0, cr.size); System.arraycopy(oCb, 0, cb, 0, cb.size)
    }

    private class Tmp(n: Int) {
        val a = FloatArray(n); val b = FloatArray(n); val c = FloatArray(n); val d = FloatArray(n); val e = FloatArray(n)
        val line = FloatArray(max(4096, n / 512))
    }

    /** guided filter of [p] (in place) by guide [g]; eps from the local mean of the guide */
    private inline fun guided(g: FloatArray, p: FloatArray, w: Int, h: Int, r: Int, t: Tmp, eps: (Float) -> Float) {
        val mI = t.a; val mP = t.b; val mIP = t.c; val mII = t.d; val tmpPlane = t.e
        box(g, mI, w, h, r, tmpPlane)
        box(p, mP, w, h, r, tmpPlane)
        for (i in g.indices) { mIP[i] = g[i] * p[i]; mII[i] = g[i] * g[i] }
        box(mIP, mIP, w, h, r, tmpPlane)
        box(mII, mII, w, h, r, tmpPlane)
        // a into mIP, b into mP
        for (i in g.indices) {
            val varI = mII[i] - mI[i] * mI[i]
            val cov = mIP[i] - mI[i] * mP[i]
            val a = cov / (max(varI, 0f) + eps(mI[i]) + 1e-6f)
            mIP[i] = a; mP[i] = mP[i] - a * mI[i]
        }
        box(mIP, mIP, w, h, r, tmpPlane)
        box(mP, mP, w, h, r, tmpPlane)
        for (i in g.indices) p[i] = mIP[i] * g[i] + mP[i]
    }

    /** box mean of radius r, separable running sums, edges by shrinking the window */
    private fun box(src: FloatArray, dst: FloatArray, w: Int, h: Int, r: Int, tmp: FloatArray) {
        for (y in 0 until h) {
            val row = y * w
            var sum = 0f
            for (x in 0..min(r, w - 1)) sum += src[row + x]
            for (x in 0 until w) {
                val lo = x - r; val hi = x + r
                tmp[row + x] = sum / (min(hi, w - 1) - max(lo, 0) + 1)
                if (hi + 1 < w) sum += src[row + hi + 1]
                if (lo >= 0) sum -= src[row + lo]
            }
        }
        for (x in 0 until w) {
            var sum = 0f
            for (y in 0..min(r, h - 1)) sum += tmp[y * w + x]
            for (y in 0 until h) {
                val lo = y - r; val hi = y + r
                dst[y * w + x] = sum / (min(hi, h - 1) - max(lo, 0) + 1)
                if (hi + 1 < h) sum += tmp[(hi + 1) * w + x]
                if (lo >= 0) sum -= tmp[lo * w + x]
            }
        }
    }
}
