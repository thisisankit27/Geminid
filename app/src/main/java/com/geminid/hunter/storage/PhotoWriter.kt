package com.geminid.hunter.storage

import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.util.Size
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** What to record about a photo in EXIF and the capture log. */
data class PhotoMeta(
    val takenAtMs: Long,
    val totalExposureSec: Double,
    val frames: Int,
    val subExposureSec: Double,
    val iso: Int,
    val focusDiopters: Float?,
    val description: String,
    val outputEv: Float,
    val manualWb: Boolean,
    val sensorOrientation: Int,
    val aperture: Float?,
    val focalLengthMm: Float?,
)

data class SavedFile(val uri: Uri, val displayName: String, val bytes: Long)

/**
 * Saves photos to Pictures/GeminidMeteorHunter/<night>/ through MediaStore.
 * Files are only ever created, never overwritten or deleted.
 */
class PhotoWriter(private val context: Context) {
    private val resolver = context.contentResolver

    fun relativePath(folderDate: String) = "${Environment.DIRECTORY_PICTURES}/$ROOT/$folderDate/"

    /** Next free IMG_ number in the folder, so a resumed night never reuses a name. */
    fun nextIndex(folderDate: String): Int {
        val path = relativePath(folderDate)
        var max = 0
        resolver.query(
            MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
            "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE 'IMG_%'",
            arrayOf(path),
            null,
        )?.use { c ->
            while (c.moveToNext()) {
                val n = c.getString(0).removePrefix("IMG_").takeWhile { it.isDigit() }.toIntOrNull() ?: continue
                if (n > max) max = n
            }
        }
        return max + 1
    }

    fun writeJpeg(nv21: ByteArray, size: Size, name: String, folderDate: String, meta: PhotoMeta, quality: Int = 95): SavedFile {
        val tmp = File(context.cacheDir, "pending_$name")
        try {
            FileOutputStream(tmp).use { out ->
                val ok = YuvImage(nv21, ImageFormat.NV21, size.width, size.height, null)
                    .compressToJpeg(Rect(0, 0, size.width, size.height), quality, out)
                if (!ok) throw IOException("JPEG encoding failed")
            }
            writeExif(tmp, meta)
            return publish(tmp, name, "image/jpeg", folderDate, meta.takenAtMs)
        } finally {
            tmp.delete()
        }
    }

    fun writeDng(
        chars: CameraCharacteristics,
        result: TotalCaptureResult,
        raw: ByteBuffer,
        size: Size,
        name: String,
        folderDate: String,
        meta: PhotoMeta,
        rawNote: String,
    ): SavedFile {
        val tmp = File(context.cacheDir, "pending_$name")
        try {
            DngCreator(chars, result).use { dng ->
                dng.setOrientation(exifOrientation(meta.sensorOrientation))
                dng.setDescription("${meta.description}. RAW data: $rawNote")
                FileOutputStream(tmp).use { out -> dng.writeByteBuffer(out, size, raw, 0) }
            }
            return publish(tmp, name, "image/x-adobe-dng", folderDate, meta.takenAtMs)
        } finally {
            tmp.delete()
        }
    }

    private fun publish(file: File, name: String, mime: String, folderDate: String, takenAt: Long): SavedFile {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath(folderDate))
            put(MediaStore.Images.Media.DATE_TAKEN, takenAt)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values) ?: throw IOException("MediaStore refused to create $name")
        try {
            resolver.openOutputStream(uri, "w")?.use { out -> file.inputStream().use { it.copyTo(out, 1 shl 16) } }
                ?: throw IOException("Cannot open $name for writing")
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            // Remove only the incomplete entry this call created; never touch existing photos.
            resolver.delete(uri, null, null)
            throw e
        }
        // MediaStore renames on collision instead of overwriting; report the real name.
        val actualName = resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: name
        return SavedFile(uri, actualName, file.length())
    }

    private fun writeExif(file: File, m: PhotoMeta) {
        val exif = ExifInterface(file)
        val local = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(m.takenAtMs))
        val offset = SimpleDateFormat("XXX", Locale.US).apply { timeZone = TimeZone.getDefault() }.format(Date(m.takenAtMs))
        exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, local)
        exif.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, local)
        exif.setAttribute(ExifInterface.TAG_DATETIME, local)
        exif.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, offset)
        exif.setAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, "%03d".format(m.takenAtMs % 1000))
        exif.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER)
        exif.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL)
        exif.setAttribute(ExifInterface.TAG_SOFTWARE, "Geminid Meteor Hunter")
        exif.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, m.totalExposureSec.toString())
        exif.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, m.iso.toString())
        exif.setAttribute(ExifInterface.TAG_EXPOSURE_PROGRAM, ExifInterface.EXPOSURE_PROGRAM_MANUAL.toString())
        exif.setAttribute(ExifInterface.TAG_EXPOSURE_MODE, ExifInterface.EXPOSURE_MODE_MANUAL.toString())
        exif.setAttribute(ExifInterface.TAG_EXPOSURE_BIAS_VALUE, "%d/100".format((m.outputEv * 100).toInt()))
        exif.setAttribute(ExifInterface.TAG_WHITE_BALANCE, (if (m.manualWb) ExifInterface.WHITE_BALANCE_MANUAL else ExifInterface.WHITE_BALANCE_AUTO).toString())
        exif.setAttribute(ExifInterface.TAG_FLASH, ExifInterface.FLAG_FLASH_NO_FLASH_FUNCTION.toString())
        m.aperture?.let { exif.setAttribute(ExifInterface.TAG_F_NUMBER, it.toString()) }
        m.focalLengthMm?.let { exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "${(it * 100).toInt()}/100") }
        m.focusDiopters?.let {
            val meters = if (it <= 0f) "4294967295/1" else "${(100 / it).toInt()}/100"
            exif.setAttribute(ExifInterface.TAG_SUBJECT_DISTANCE, meters)
        }
        // EXIF strings are ASCII.
        val ascii = m.description.replace("×", "x").replace("–", "-").replace("·", "-")
        exif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, ascii)
        exif.setAttribute(ExifInterface.TAG_USER_COMMENT, ascii)
        exif.setAttribute(ExifInterface.TAG_ORIENTATION, exifOrientation(m.sensorOrientation).toString())
        exif.saveAttributes()
    }

    companion object {
        const val ROOT = "GeminidMeteorHunter"

        /** Phone held in portrait: the sensor image needs the sensor's own rotation. */
        fun exifOrientation(sensorOrientation: Int) = when (sensorOrientation) {
            90 -> ExifInterface.ORIENTATION_ROTATE_90
            180 -> ExifInterface.ORIENTATION_ROTATE_180
            270 -> ExifInterface.ORIENTATION_ROTATE_270
            else -> ExifInterface.ORIENTATION_NORMAL
        }

        fun freeBytes(): Long = StatFs(Environment.getExternalStorageDirectory().path).availableBytes
    }
}
