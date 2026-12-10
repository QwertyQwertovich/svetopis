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

    /** IFD0 entry offset of a tag, or -1 */
    private fun entry(b: ByteBuffer, tag: Int): Int {
        val ifd = b.getInt(4)
        val n = b.getShort(ifd).toInt() and 0xFFFF
        for (i in 0 until n) {
            val e = ifd + 2 + 12 * i
            if ((b.getShort(e).toInt() and 0xFFFF) == tag) return e
        }
        return -1
    }

    /**
     * For a merged (stacked) frame: black = pedestal / white 65535, extra BaselineExposure (the light the short
     * frames lacked) and a noise profile divided by the number of frames. All in place.
     */
    fun setStacked(d: ByteArray, extraEv: Double, frames: Int, black: Int = Stacker.PEDESTAL) {
        if (d.size < 16 || d[0] != 'I'.code.toByte()) return
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        entry(b, 50714).takeIf { it > 0 }?.let { e ->               // BlackLevel
            val type = b.getShort(e + 2).toInt(); val cnt = b.getInt(e + 4)
            when (type) {
                5 -> { val off = b.getInt(e + 8); for (k in 0 until cnt) { b.putInt(off + 8 * k, black); b.putInt(off + 8 * k + 4, 1) } }
                3 -> if (cnt <= 2) { b.putShort(e + 8, black.toShort()); b.putShort(e + 10, black.toShort()) } else { val off = b.getInt(e + 8); for (k in 0 until cnt) b.putShort(off + 2 * k, black.toShort()) }
                4 -> if (cnt == 1) b.putInt(e + 8, black) else { val off = b.getInt(e + 8); for (k in 0 until cnt) b.putInt(off + 4 * k, black) }
            }
        }
        entry(b, 50717).takeIf { it > 0 }?.let { e ->               // WhiteLevel
            when (b.getShort(e + 2).toInt()) { 4 -> b.putInt(e + 8, 65535); 3 -> b.putShort(e + 8, 0xFFFF.toShort()) }
        }
        entry(b, 50730).takeIf { it > 0 }?.let { e ->               // BaselineExposure
            if (b.getShort(e + 2).toInt() == 10) {
                val off = b.getInt(e + 8)
                val old = b.getInt(off).toDouble() / b.getInt(off + 4).coerceAtLeast(1)
                b.putInt(off, ((old + extraEv) * 100).roundToIntSafe()); b.putInt(off + 4, 100)
            }
        }
        entry(b, 51041).takeIf { it > 0 }?.let { e ->               // NoiseProfile (doubles S,O per channel)
            if (b.getShort(e + 2).toInt() == 12) {
                val off = b.getInt(e + 8); val cnt = b.getInt(e + 4)
                for (k in 0 until cnt) b.putDouble(off + 8 * k, b.getDouble(off + 8 * k) / frames.coerceAtLeast(1))
            }
        }
    }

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

    /**
     * Adds or replaces ASCII tags in IFD0 (e.g. Artist 315, Copyright 33432). IFD0 is rewritten at the end
     * of the file and the header points to it; all old data stays where it was, so offsets remain valid.
     */
    fun setAscii(d: ByteArray, tags: Map<Int, String>): ByteArray {
        if (tags.isEmpty() || d.size < 16 || d[0] != 'I'.code.toByte()) return d
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        val ifd = b.getInt(4)
        val n = b.getShort(ifd).toInt() and 0xFFFF
        val next = b.getInt(ifd + 2 + 12 * n)
        val entries = java.util.TreeMap<Int, ByteArray>()
        for (i in 0 until n) {
            val e = ifd + 2 + 12 * i
            entries[b.getShort(e).toInt() and 0xFFFF] = d.copyOfRange(e, e + 12)
        }
        var newStart = d.size + (d.size and 1) // word aligned
        val count = (entries.keys + tags.keys).toSet().size
        var dataPos = newStart + 2 + 12 * count + 4
        val extra = java.io.ByteArrayOutputStream()
        for ((tag, text) in tags) {
            val bytes = (text + "\u0000").toByteArray(Charsets.UTF_8)
            val e = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            e.putShort(tag.toShort()); e.putShort(2); e.putInt(bytes.size)
            if (bytes.size <= 4) { val v = bytes.copyOf(4); e.put(v) }
            else {
                e.putInt(dataPos + extra.size())
                extra.write(bytes); if (bytes.size and 1 == 1) extra.write(0)
            }
            entries[tag] = e.array()
        }
        val out = ByteBuffer.allocate(newStart - d.size + 2 + 12 * entries.size + 4 + extra.size()).order(ByteOrder.LITTLE_ENDIAN)
        repeat(newStart - d.size) { out.put(0) }
        out.putShort(entries.size.toShort())
        for (v in entries.values) out.put(v)
        out.putInt(next)
        out.put(extra.toByteArray())
        val res = d.copyOf(d.size + out.capacity())
        System.arraycopy(out.array(), 0, res, d.size, out.capacity())
        ByteBuffer.wrap(res).order(ByteOrder.LITTLE_ENDIAN).putInt(4, newStart)
        return res
    }

    /**
     * Adds GPSImgDirection (+Ref) to the GPS IFD of a DNG written by DngCreator. The GPS IFD is copied to the
     * end of the file with the new entries and the GPSInfo pointer in IFD0 is updated in place.
     */
    fun setGpsDirection(d: ByteArray, deg: Double, trueNorth: Boolean): ByteArray {
        if (d.size < 16 || d[0] != 'I'.code.toByte()) return d
        val b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        val ifd0 = b.getInt(4)
        val n0 = b.getShort(ifd0).toInt() and 0xFFFF
        var gpsEntry = -1
        for (i in 0 until n0) { val e = ifd0 + 2 + 12 * i; if ((b.getShort(e).toInt() and 0xFFFF) == 34853) gpsEntry = e }
        if (gpsEntry < 0) return d
        val gps = b.getInt(gpsEntry + 8)
        val n = b.getShort(gps).toInt() and 0xFFFF
        val entries = java.util.TreeMap<Int, ByteArray>()
        for (i in 0 until n) { val e = gps + 2 + 12 * i; entries[b.getShort(e).toInt() and 0xFFFF] = d.copyOfRange(e, e + 12) }
        val start = d.size + (d.size and 1)
        val count = (entries.keys + listOf(16, 17)).toSet().size
        val dataPos = start + 2 + 12 * count + 4
        entries[16] = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(16); putShort(2); putInt(2); put((if (trueNorth) 'T' else 'M').code.toByte()); put(0); put(0); put(0)
        }.array()
        entries[17] = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(17); putShort(5); putInt(1); putInt(dataPos)
        }.array()
        val out = ByteBuffer.allocate(start - d.size + 2 + 12 * entries.size + 4 + 8).order(ByteOrder.LITTLE_ENDIAN)
        repeat(start - d.size) { out.put(0) }
        out.putShort(entries.size.toShort())
        for (v in entries.values) out.put(v)
        out.putInt(0)
        out.putInt((((deg % 360) + 360) % 360 * 100).roundToIntSafe()); out.putInt(100)
        val res = d.copyOf(d.size + out.capacity())
        System.arraycopy(out.array(), 0, res, d.size, out.capacity())
        ByteBuffer.wrap(res).order(ByteOrder.LITTLE_ENDIAN).putInt(gpsEntry + 8, start)
        return res
    }

    private fun Double.roundToIntSafe() = kotlin.math.round(this).toInt()
}
