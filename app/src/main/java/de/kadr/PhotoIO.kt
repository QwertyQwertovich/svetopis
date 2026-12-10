package de.kadr

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.ExifInterface
import android.net.Uri
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Shared helpers for decoding photos and saving developed / edited JPEGs next to the originals. */
object PhotoIO {
    /** DNGs carry only the real focal length; map it with the lens table the camera saved */
    fun eqFocal(ctx: Context, f: Double): Int {
        if (f <= 0) return 0
        val map = ctx.getSharedPreferences("kadr", Context.MODE_PRIVATE).getString("focalmap", null)
        map?.split(',')?.mapNotNull { e -> e.split(':').takeIf { it.size == 2 }?.let { (a, b) -> a.toDoubleOrNull()?.let { it to b.toInt() } } }
            ?.minByOrNull { abs(it.first - f) }?.takeIf { abs(it.first - f) < 0.15 }?.let { return it.second }
        return eqFocal(f)
    }

    fun eqFocal(f: Double): Int = when {
        f <= 0 -> 0
        abs(f - 1.83) < 0.2 -> 18
        abs(f - 8.29) < 0.3 -> 35
        abs(f - 7.48) < 0.3 -> 85
        abs(f - 3.54) < 0.2 -> 24
        else -> (f * 4.2).roundToInt()
    }

    /** Full-size, upright (orientation applied) software bitmap of a JPG or DNG. */
    fun decodeFull(ctx: Context, uri: Uri, maxSide: Int = 0): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ctx.contentResolver, uri)) { d, i, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            d.isMutableRequired = true
            if (maxSide > 0) d.setTargetSampleSize(maxOf(1, maxOf(i.size.width, i.size.height) / maxSide))
        }

    /** Saves bmp as JPEG in the app folder and copies the metadata of src (a JPG or DNG). */
    fun saveJpeg(ctx: Context, bmp: Bitmap, name: String, src: Uri, srcIsDng: Boolean, date: Long): Uri {
        val cr = ctx.contentResolver
        val q = AppSettings(ctx).jpegQuality
        val ex = cr.openFileDescriptor(src, "r")!!.use { fd -> ExifInterface(fd.fileDescriptor) }
        val cv = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, AppSettings.FOLDER)
            put(MediaStore.Images.Media.DATE_TAKEN, date)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = cr.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), cv)!!
        cr.openOutputStream(uri)!!.use { o -> bmp.compress(Bitmap.CompressFormat.JPEG, q, o) }
        val extra = HashMap<String, String>()
        if (srcIsDng) DngRead.read(cr, src)?.let { d ->
            if (d.t > 0) extra[ExifInterface.TAG_EXPOSURE_TIME] = "%.7f".format(Locale.US, d.t)
            if (d.f > 0) extra[ExifInterface.TAG_F_NUMBER] = "%.2f".format(Locale.US, d.f)
            if (d.iso > 0) extra[ExifInterface.TAG_ISO_SPEED_RATINGS] = d.iso.toString()
            if (d.focal > 0) {
                extra[ExifInterface.TAG_FOCAL_LENGTH] = "${(d.focal * 1000).roundToInt()}/1000"
                extra[ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM] = eqFocal(ctx, d.focal).toString()
            }
            extra[ExifInterface.TAG_MAKE] = android.os.Build.MANUFACTURER; extra[ExifInterface.TAG_MODEL] = android.os.Build.MODEL
        }
        if (ex.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) == null) {
            val stamp = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(date))
            extra[ExifInterface.TAG_DATETIME_ORIGINAL] = stamp; extra[ExifInterface.TAG_DATETIME] = stamp
        }
        AppSettings(ctx).author.takeIf { it.isNotBlank() }?.let { a ->
            extra[ExifInterface.TAG_ARTIST] = a; extra[ExifInterface.TAG_COPYRIGHT] = "© $a"
        }
        // pixels are already upright
        ExifTools.copy(ex, cr, uri, ExifInterface.ORIENTATION_NORMAL, extra)
        cv.clear(); cv.put(MediaStore.Images.Media.IS_PENDING, 0)
        cr.update(uri, cv, null, null)
        return uri
    }

    fun developRaw(ctx: Context, item: ShotItem): Uri {
        val dng = item.dng!!
        val bmp = decodeFull(ctx, dng)
        try { return saveJpeg(ctx, bmp, "${item.base}.jpg", dng, true, item.date) } finally { bmp.recycle() }
    }
}
