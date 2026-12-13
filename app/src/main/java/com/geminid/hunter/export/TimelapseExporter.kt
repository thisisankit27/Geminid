package com.geminid.hunter.export

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import com.geminid.hunter.session.SessionRecord
import com.geminid.hunter.storage.PhotoWriter
import java.io.File
import java.io.IOException

/**
 * Builds an H.264 timelapse from a finished session's JPEGs. Runs only when no session is
 * active, so it never competes with the camera.
 */
class TimelapseExporter(private val context: Context) {

    fun sessionPhotos(record: SessionRecord): List<Uri> {
        val path = PhotoWriter(context).relativePath(record.folderDate)
        val end = if (record.endedAtMs > 0) record.endedAtMs else Long.MAX_VALUE
        val out = mutableListOf<Uri>()
        context.contentResolver.query(
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            arrayOf(MediaStore.Images.Media._ID),
            "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.MIME_TYPE} = 'image/jpeg' AND " +
                "${MediaStore.Images.Media.DATE_TAKEN} >= ? AND ${MediaStore.Images.Media.DATE_TAKEN} <= ?",
            arrayOf(path, (record.startedAtMs - 1000).toString(), end.toString()),
            "${MediaStore.MediaColumns.DISPLAY_NAME} ASC",
        )?.use { c ->
            while (c.moveToNext()) {
                out += ContentUris.withAppendedId(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), c.getLong(0))
            }
        }
        return out
    }

    /** @return the saved video's name. */
    fun export(record: SessionRecord, fps: Int = 24, progress: (Int, Int) -> Unit): String {
        val photos = sessionPhotos(record)
        if (photos.isEmpty()) throw IOException("No photos found for this session")
        val width = 1080
        val height = 1440
        val tmp = File(context.cacheDir, "timelapse_${record.id}.mp4")
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, 16_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val muxer = MediaMuxer(tmp.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var track = -1
        val info = MediaCodec.BufferInfo()
        val frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(width * height)
        try {
            var index = 0
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        if (index >= photos.size) {
                            codec.queueInputBuffer(inIdx, 0, 0, ptsUs(index, fps), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            drawPhoto(photos[index], frame)
                            frame.getPixels(pixels, 0, width, 0, 0, width, height)
                            val image = codec.getInputImage(inIdx) ?: throw IOException("Encoder gave no input image")
                            fillYuv(image, pixels, width, height)
                            codec.queueInputBuffer(inIdx, 0, width * height * 3 / 2, ptsUs(index, fps), 0)
                            index++
                            progress(index, photos.size)
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                    }
                    outIdx >= 0 -> {
                        val buf = codec.getOutputBuffer(outIdx)!!
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                        if (info.size > 0 && track >= 0) muxer.writeSampleData(track, buf, info)
                        codec.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
        } finally {
            codec.stop()
            codec.release()
            runCatching { muxer.stop() }
            muxer.release()
            frame.recycle()
        }
        val name = "TIMELAPSE_${record.id}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/${PhotoWriter.ROOT}/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: throw IOException("MediaStore refused the video")
        resolver.openOutputStream(uri)?.use { out -> tmp.inputStream().use { it.copyTo(out) } }
        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        tmp.delete()
        return name
    }

    private fun ptsUs(i: Int, fps: Int) = i * 1_000_000L / fps

    /** Decodes a photo, applies its EXIF rotation and fits it into the portrait video frame. */
    private fun drawPhoto(uri: Uri, frame: Bitmap) {
        val resolver = context.contentResolver
        val rotation = resolver.openInputStream(uri)?.use { ExifInterface(it).rotationDegrees } ?: 0
        val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
        val src = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: throw IOException("Cannot decode $uri")
        val canvas = Canvas(frame)
        canvas.drawColor(android.graphics.Color.BLACK)
        val rotW = if (rotation % 180 == 0) src.width else src.height
        val rotH = if (rotation % 180 == 0) src.height else src.width
        val scale = minOf(frame.width.toFloat() / rotW, frame.height.toFloat() / rotH)
        val m = Matrix().apply {
            postTranslate(-src.width / 2f, -src.height / 2f)
            postRotate(rotation.toFloat())
            postScale(scale, scale)
            postTranslate(frame.width / 2f, frame.height / 2f)
        }
        canvas.drawBitmap(src, m, Paint(Paint.FILTER_BITMAP_FLAG))
        src.recycle()
    }

    private fun fillYuv(image: android.media.Image, argb: IntArray, w: Int, h: Int) {
        val yP = image.planes[0]
        val uP = image.planes[1]
        val vP = image.planes[2]
        val yb = yP.buffer
        val ub = uP.buffer
        val vb = vP.buffer
        for (j in 0 until h) {
            for (i in 0 until w) {
                val c = argb[j * w + i]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                yb.put(j * yP.rowStride + i * yP.pixelStride, ((66 * r + 129 * g + 25 * b + 128 shr 8) + 16).toByte())
                if (j % 2 == 0 && i % 2 == 0) {
                    val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    ub.put((j / 2) * uP.rowStride + (i / 2) * uP.pixelStride, u.toByte())
                    vb.put((j / 2) * vP.rowStride + (i / 2) * vP.pixelStride, v.toByte())
                }
            }
        }
    }
}
