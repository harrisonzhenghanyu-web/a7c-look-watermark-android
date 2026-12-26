package com.a7c.watermark

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDateTime
import kotlin.math.roundToInt

data class HeadInfo(
    val meta: PhotoMeta,
    val lookEvent: LookEvent?,
    val status: String,
    val thumbFile: File?
)

object ExifHeadParser {

    fun parseAndCacheThumb(headBytes: ByteArray, fileName: String, thumbOut: File): HeadInfo {
        var captureTime: LocalDateTime? = null
        var camera = ""
        var focal = ""
        var aperture = ""
        var shutter = ""
        var iso = ""
        var orientation = ExifInterface.ORIENTATION_NORMAL
        var artistRaw = ""
        var exifThumbBytes: ByteArray? = null

        try {
            val exif = ExifInterface(ByteArrayInputStream(headBytes))
            orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            camera = exif.getAttribute(ExifInterface.TAG_MODEL)?.trim().orEmpty()
            val artistBytes = exif.getAttributeBytes(ExifInterface.TAG_ARTIST)
            artistRaw = if (artistBytes != null && artistBytes.isNotEmpty()) {
                String(artistBytes, Charsets.UTF_8).trimEnd('\u0000').trim()
            } else {
                exif.getAttribute(ExifInterface.TAG_ARTIST)?.trim().orEmpty()
            }
            captureTime = LookParser.parseTimestamp(exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
                ?: LookParser.parseTimestamp(exif.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED))
                ?: LookParser.parseTimestamp(exif.getAttribute(ExifInterface.TAG_DATETIME))
            exif.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, -1.0).takeIf { it > 0 }?.let {
                focal = "${it.roundToInt()}mm"
            }
            exif.getAttributeDouble(ExifInterface.TAG_F_NUMBER, -1.0).takeIf { it > 0 }?.let {
                aperture = "f/${"%.1f".format(it).replace(".0", "")}"
            }
            exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, -1.0).takeIf { it > 0 }?.let {
                shutter = if (it < 1.0) "1/${(1.0 / it).roundToInt()}s" else "${"%.1f".format(it).replace(".0", "")}s"
            }
            val isoStr = exif.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY)
                ?: exif.getAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS)
            if (!isoStr.isNullOrBlank()) iso = "ISO ${isoStr.trim()}"
            exifThumbBytes = try {
                exif.thumbnailBytes
            } catch (_: Exception) {
                null
            }
        } catch (_: Exception) {
        }

        // 1) Prefer Android ExifInterface's official IFD1 thumbnail bytes
        var savedThumb: File? = exifThumbBytes?.let { saveThumbBytes(it, orientation, thumbOut) }
        // 2) Fallback: scan for 3-byte JPEG SOI marker (FF D8 FF .. FF D9)
        if (savedThumb == null) {
            savedThumb = extractEmbeddedThumb(headBytes, orientation, thumbOut)
        }

        val meta = PhotoMeta(
            uri = Uri.EMPTY,
            filename = fileName,
            captureTime = captureTime,
            camera = camera,
            focalLength = focal,
            aperture = aperture,
            shutter = shutter,
            iso = iso,
            orientation = orientation,
            artistRaw = artistRaw
        )
        val (ev, st) = LookParser.matchPhoto(meta, emptyList())
        return HeadInfo(meta, ev, st, savedThumb)
    }

    fun saveThumbBytes(jpegBytes: ByteArray, orientation: Int, outFile: File): File? {
        return try {
            val rawBmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) ?: return null
            val rotated = rotateBitmap(rawBmp, orientation)
            if (rotated !== rawBmp) rawBmp.recycle()
            outFile.parentFile?.mkdirs()
            FileOutputStream(outFile).use { fos ->
                rotated.compress(Bitmap.CompressFormat.JPEG, 86, fos)
            }
            rotated.recycle()
            outFile
        } catch (_: Exception) {
            null
        }
    }

    fun rotateBitmap(bmp: Bitmap, orientation: Int): Bitmap {
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.preScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.preScale(1f, -1f)
            else -> return bmp
        }
        return try {
            Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        } catch (_: Exception) {
            bmp
        }
    }

    private fun extractEmbeddedThumb(buf: ByteArray, orientation: Int, outFile: File): File? {
        var pos = 2
        while (pos < buf.size - 3) {
            var soi = -1
            for (i in pos until buf.size - 2) {
                if ((buf[i].toInt() and 0xFF) == 0xFF &&
                    (buf[i + 1].toInt() and 0xFF) == 0xD8 &&
                    (buf[i + 2].toInt() and 0xFF) == 0xFF
                ) {
                    soi = i
                    break
                }
            }
            if (soi < 0) return null
            var eoi = -1
            for (i in soi + 3 until buf.size - 1) {
                if ((buf[i].toInt() and 0xFF) == 0xFF && (buf[i + 1].toInt() and 0xFF) == 0xD9) {
                    eoi = i + 2
                    break
                }
            }
            if (eoi > soi + 256) {
                val saved = saveThumbBytes(buf.copyOfRange(soi, eoi), orientation, outFile)
                if (saved != null) return saved
            }
            pos = soi + 3
        }
        return null
    }
}
