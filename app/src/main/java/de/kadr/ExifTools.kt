package de.kadr

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.net.Uri
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.math.sqrt

object ExifTools {
    private val TAGS = listOf(
        ExifInterface.TAG_ORIENTATION, ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_DATETIME_DIGITIZED, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
        ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_ISO_SPEED_RATINGS,
        ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, ExifInterface.TAG_APERTURE_VALUE,
        ExifInterface.TAG_SHUTTER_SPEED_VALUE, ExifInterface.TAG_EXPOSURE_BIAS_VALUE, ExifInterface.TAG_WHITE_BALANCE,
        ExifInterface.TAG_FLASH, ExifInterface.TAG_METERING_MODE, ExifInterface.TAG_EXPOSURE_PROGRAM,
        ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_SOFTWARE,
        ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF, ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF, ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_TIMESTAMP, ExifInterface.TAG_GPS_DATESTAMP, ExifInterface.TAG_GPS_PROCESSING_METHOD,
        ExifInterface.TAG_ARTIST, ExifInterface.TAG_COPYRIGHT,
        ExifInterface.TAG_GPS_IMG_DIRECTION, ExifInterface.TAG_GPS_IMG_DIRECTION_REF
    )

    fun copy(src: ExifInterface, cr: ContentResolver, dst: Uri, orientation: Int? = null, extra: Map<String, String> = emptyMap()) {
        cr.openFileDescriptor(dst, "rw")!!.use { fd ->
            val d = ExifInterface(fd.fileDescriptor)
            for (t in TAGS) src.getAttribute(t)?.let { d.setAttribute(t, it) }
            orientation?.let { d.setAttribute(ExifInterface.TAG_ORIENTATION, it.toString()) }
            for ((k, v) in extra) d.setAttribute(k, v)
            d.saveAttributes()
        }
    }

    /** Re-encode a JPEG so it fits into maxBytes: lower quality first, then scale down. Pixels keep their orientation. */
    fun shrink(jpeg: ByteArray, maxBytes: Long, startQuality: Int): ByteArray {
        var bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return jpeg
        var q = (startQuality - 4).coerceAtMost(95)
        var out = jpeg
        while (true) {
            val bos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, q, bos)
            out = bos.toByteArray()
            if (out.size <= maxBytes) break
            if (q > 72) { q -= 6; continue }
            val k = sqrt(maxBytes.toDouble() / out.size) * 0.95
            if (bmp.width * k < 640) break
            val nb = Bitmap.createScaledBitmap(bmp, (bmp.width * k).toInt(), (bmp.height * k).toInt(), true)
            bmp.recycle(); bmp = nb; q = 82
        }
        bmp.recycle()
        return out
    }

    /** Draws a small signature in the bottom-right corner, respecting the EXIF orientation of the JPEG. */
    fun watermark(jpeg: ByteArray, text: String, quality: Int): ByteArray {
        val opts = BitmapFactory.Options().apply { inMutable = true }
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts) ?: return jpeg
        val rot = when (read(jpeg).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) { 6 -> 90; 3 -> 180; 8 -> 270; else -> 0 }
        val c = android.graphics.Canvas(bmp)
        // draw in the upright frame: rotate the canvas so text ends up bottom-right after viewers apply the orientation
        val uw = if (rot == 90 || rot == 270) bmp.height else bmp.width
        val uh = if (rot == 90 || rot == 270) bmp.width else bmp.height
        when (rot) {
            90 -> { c.translate(bmp.width.toFloat(), 0f); c.rotate(90f) }
            180 -> { c.translate(bmp.width.toFloat(), bmp.height.toFloat()); c.rotate(180f) }
            270 -> { c.translate(0f, bmp.height.toFloat()); c.rotate(270f) }
        }
        val size = uw * 0.028f
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xE6FFFFFF.toInt(); textSize = size; textAlign = android.graphics.Paint.Align.RIGHT
            typeface = android.graphics.Typeface.create("sans-serif-light", android.graphics.Typeface.NORMAL)
            setShadowLayer(size * 0.15f, 0f, size * 0.05f, 0x99000000.toInt())
        }
        c.drawText(text, uw - size * 0.9f, uh - size * 0.9f, p)
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(70, 100), bos)
        bmp.recycle()
        return bos.toByteArray()
    }

    fun read(bytes: ByteArray) = ExifInterface(ByteArrayInputStream(bytes))
}
