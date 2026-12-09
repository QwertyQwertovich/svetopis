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
        ExifInterface.TAG_GPS_TIMESTAMP, ExifInterface.TAG_GPS_DATESTAMP, ExifInterface.TAG_GPS_PROCESSING_METHOD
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

    fun read(bytes: ByteArray) = ExifInterface(ByteArrayInputStream(bytes))
}
