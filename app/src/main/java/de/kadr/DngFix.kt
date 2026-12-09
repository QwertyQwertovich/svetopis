package de.kadr

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The Nubia HAL puts the white balance of the moment into CameraCalibration1
 * (e.g. 0.52 / 1 / 0.57 on the diagonal instead of 1 / 1 / 1). Raw editors then
 * mix the daylight and tungsten calibrations wrongly and the Temperature slider
 * moves along green–magenta. We rewrite both CameraCalibration tags to identity
 * in place (same size, so nothing else in the file moves).
 */
object DngFix {
    private const val CAL1 = 50723
    private const val CAL2 = 50724

    fun fixCalibration(d: ByteArray): Boolean {
        if (d.size < 16) return false
        val order = when {
            d[0] == 'I'.code.toByte() && d[1] == 'I'.code.toByte() -> ByteOrder.LITTLE_ENDIAN
            d[0] == 'M'.code.toByte() && d[1] == 'M'.code.toByte() -> ByteOrder.BIG_ENDIAN
            else -> return false
        }
        val b = ByteBuffer.wrap(d).order(order)
        val ifd = b.getInt(4)
        if (ifd <= 0 || ifd + 2 > d.size) return false
        val n = b.getShort(ifd).toInt() and 0xFFFF
        var fixed = false
        for (i in 0 until n) {
            val e = ifd + 2 + 12 * i
            if (e + 12 > d.size) break
            val tag = b.getShort(e).toInt() and 0xFFFF
            if (tag != CAL1 && tag != CAL2) continue
            val type = b.getShort(e + 2).toInt()
            val count = b.getInt(e + 4)
            val off = b.getInt(e + 8)
            if (type != 10 || count != 9 || off <= 0 || off + 72 > d.size) continue // SRATIONAL[9]
            for (k in 0 until 9) {
                b.putInt(off + k * 8, if (k % 4 == 0) 1 else 0)
                b.putInt(off + k * 8 + 4, 1)
            }
            fixed = true
        }
        return fixed
    }
}
