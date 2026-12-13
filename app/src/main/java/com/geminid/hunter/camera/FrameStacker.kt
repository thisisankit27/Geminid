package com.geminid.hunter.camera

import android.graphics.Bitmap
import android.media.Image
import android.util.Size
import com.geminid.hunter.session.StackMode
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Combines linear YUV sub-frames (and optionally RAW sub-frames) into one photo.
 *
 * The camera delivers frames with a linear tone curve, so pixel values are proportional to
 * collected light and adding them is physically meaningful. The sRGB curve is applied once,
 * when the photo is written.
 *
 * Not thread-safe: used only from the camera pipeline thread.
 */
class FrameStacker(private val width: Int, private val height: Int, private val rawSize: Size?) {
    private val cw = width / 2
    private val ch = height / 2

    // Accumulators. 16 bits are enough: at most ~50 sub-frames × 255.
    private val ySum = ShortArray(width * height)
    private val uSum = ShortArray(cw * ch)
    private val vSum = ShortArray(cw * ch)
    private var rawSum: IntArray? = null

    // Reusable copies of the image planes.
    private var yBuf = ByteArray(0)
    private var uBuf = ByteArray(0)
    private var vBuf = ByteArray(0)
    private var rawRow = ShortArray(0)

    var mode = StackMode.SUM
        private set
    var yuvFrames = 0
        private set
    var rawFrames = 0
        private set

    fun begin(mode: StackMode) {
        this.mode = mode
        yuvFrames = 0
        rawFrames = 0
        ySum.fill(0)
        uSum.fill(0)
        vSum.fill(0)
        rawSum?.fill(0)
    }

    fun addYuv(image: Image) {
        val yp = image.planes[0]
        val up = image.planes[1]
        val vp = image.planes[2]
        yBuf = copy(yp.buffer, yBuf)
        uBuf = copy(up.buffer, uBuf)
        vBuf = copy(vp.buffer, vBuf)
        val yRow = yp.rowStride
        val cRow = up.rowStride
        val cPix = up.pixelStride
        val vRow = vp.rowStride
        val vPix = vp.pixelStride
        val first = yuvFrames == 0

        when (mode) {
            StackMode.SUM, StackMode.MEAN -> {
                for (r in 0 until height) {
                    val src = r * yRow
                    val dst = r * width
                    for (c in 0 until width) {
                        ySum[dst + c] = (ySum[dst + c] + (yBuf[src + c].toInt() and 0xFF)).toShort()
                    }
                }
                for (r in 0 until ch) {
                    val uSrc = r * cRow
                    val vSrc = r * vRow
                    val dst = r * cw
                    for (c in 0 until cw) {
                        uSum[dst + c] = (uSum[dst + c] + (uBuf[uSrc + c * cPix].toInt() and 0xFF) - 128).toShort()
                        vSum[dst + c] = (vSum[dst + c] + (vBuf[vSrc + c * vPix].toInt() and 0xFF) - 128).toShort()
                    }
                }
            }
            StackMode.MAX -> {
                for (r in 0 until height) {
                    val src = r * yRow
                    val dst = r * width
                    for (c in 0 until width) {
                        val v = yBuf[src + c].toInt() and 0xFF
                        if (first || v > ySum[dst + c]) ySum[dst + c] = v.toShort()
                    }
                }
                // Chroma follows the frame that set the brightest luma at the block's top-left pixel.
                for (r in 0 until ch) {
                    val ySrc = (2 * r) * yRow
                    val yDst = (2 * r) * width
                    val uSrc = r * cRow
                    val vSrc = r * vRow
                    val dst = r * cw
                    for (c in 0 until cw) {
                        val yv = yBuf[ySrc + 2 * c].toInt() and 0xFF
                        if (first || yv.toShort() == ySum[yDst + 2 * c]) {
                            uSum[dst + c] = ((uBuf[uSrc + c * cPix].toInt() and 0xFF) - 128).toShort()
                            vSum[dst + c] = ((vBuf[vSrc + c * vPix].toInt() and 0xFF) - 128).toShort()
                        }
                    }
                }
            }
        }
        yuvFrames++
    }

    fun addRaw(image: Image) {
        val size = rawSize ?: return
        val acc = rawSum ?: IntArray(size.width * size.height).also { rawSum = it }
        val plane = image.planes[0]
        val shorts = plane.buffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val rowShorts = plane.rowStride / 2
        if (rawRow.size < size.width) rawRow = ShortArray(size.width)
        for (r in 0 until size.height) {
            shorts.position(r * rowShorts)
            shorts.get(rawRow, 0, size.width)
            val dst = r * size.width
            if (mode == StackMode.MAX) {
                // Lighten: per-photosite maximum keeps a meteor seen in one sub-frame at full strength.
                for (c in 0 until size.width) {
                    val v = rawRow[c].toInt() and 0xFFFF
                    if (v > acc[dst + c]) acc[dst + c] = v
                }
            } else {
                for (c in 0 until size.width) acc[dst + c] += rawRow[c].toInt() and 0xFFFF
            }
        }
        rawFrames++
    }

    /**
     * Writes the finished photo as NV21 into [out] (size width*height*3/2).
     *
     * @param bias mean luma of a dark frame at the same ISO (noise floor), removed once per sub-frame.
     * @param ev digital output gain in EV.
     */
    fun finishNv21(out: ByteArray, bias: Bias, ev: Float) {
        val n = max(1, yuvFrames)
        val (lut, ratio) = buildLut(mode, n, bias.y, ev)
        // Chroma pedestal accumulated over the stack (once per frame, or once for lighten).
        val frames = if (mode == StackMode.MAX) 1 else n
        val uOff = (bias.u * frames).toFloat()
        val vOff = (bias.v * frames).toFloat()
        for (i in 0 until width * height) out[i] = lut[ySum[i].toInt().coerceIn(0, lut.size - 1)]
        val base = width * height
        val gain = 2.0.pow(ev.toDouble()).toFloat()
        val div = if (mode == StackMode.MEAN) n.toFloat() else 1f
        for (r in 0 until ch) {
            val yRowIdx = (2 * r) * width
            val outRow = base + r * width
            val src = r * cw
            for (c in 0 until cw) {
                val k = ratio[ySum[yRowIdx + 2 * c].toInt().coerceIn(0, ratio.size - 1)] * gain / div
                out[outRow + 2 * c] = (128 + (vSum[src + c] - vOff) * k).toInt().coerceIn(0, 255).toByte()
                out[outRow + 2 * c + 1] = (128 + (uSum[src + c] - uOff) * k).toInt().coerceIn(0, 255).toByte()
            }
        }
    }

    /** Mean of the RAW sub-frames as 16-bit little-endian Bayer data for DngCreator. */
    fun finishRaw(out: ByteBuffer) {
        val size = rawSize ?: return
        val acc = rawSum ?: return
        // Sum and average both give the per-photosite mean: the sum would overflow the sensor's
        // white level and the DNG keeps the sub-frame exposure time, so its brightness stays true.
        val n = if (mode == StackMode.MAX) 1 else max(1, rawFrames)
        out.clear()
        out.order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until size.width * size.height) out.putShort((acc[i] / n).toShort())
        out.flip()
    }

    /** Live preview from one sub-frame, brightened by [previewFrames] to approximate the finished photo. */
    fun previewFrom(image: Image, previewFrames: Int, ev: Float, mode: StackMode, rotation: Int, crop: Boolean, bias: Bias): Bitmap {
        val yp = image.planes[0]
        val up = image.planes[1]
        val vp = image.planes[2]
        yBuf = copy(yp.buffer, yBuf)
        uBuf = copy(up.buffer, uBuf)
        vBuf = copy(vp.buffer, vBuf)
        val n = if (mode == StackMode.SUM) previewFrames else 1
        val (lut, ratio) = buildLut(StackMode.SUM, 1, bias.y, ev, scale = n)
        val gain = 2.0.pow(ev.toDouble()).toFloat() * n
        return render(rotation, crop) { x, y ->
            val yv = yBuf[y * yp.rowStride + x].toInt() and 0xFF
            val ci = (y / 2) * up.rowStride + (x / 2) * up.pixelStride
            val vi = (y / 2) * vp.rowStride + (x / 2) * vp.pixelStride
            val k = ratio[yv] * gain
            yuvToArgb(
                lut[yv].toInt() and 0xFF,
                (((uBuf[ci].toInt() and 0xFF) - 128 - bias.u) * k).toInt(),
                (((vBuf[vi].toInt() and 0xFF) - 128 - bias.v) * k).toInt(),
            )
        }
    }

    /** Thumbnail of a finished NV21 photo. */
    fun thumbnailFrom(nv21: ByteArray, rotation: Int): Bitmap {
        val base = width * height
        return render(rotation, crop = false) { x, y ->
            val ci = base + (y / 2) * width + (x / 2) * 2
            yuvToArgb(nv21[y * width + x].toInt() and 0xFF, (nv21[ci + 1].toInt() and 0xFF) - 128, (nv21[ci].toInt() and 0xFF) - 128)
        }
    }

    /**
     * Noise-floor pedestal of a dark frame (shortest exposure, same ISO): mean luma, and the
     * mean chroma offsets from neutral. Subtracted once per stacked frame.
     */
    fun measureBias(image: Image): Bias {
        val yp = image.planes[0]
        val up = image.planes[1]
        val vp = image.planes[2]
        var ys = 0L
        var us = 0L
        var vs = 0L
        var yc = 0
        var cc = 0
        var y = 0
        while (y < height) {
            var x = 0
            while (x < width) {
                ys += yp.buffer.get(y * yp.rowStride + x).toInt() and 0xFF
                yc++
                if (y % 8 == 0 && x % 8 == 0) {
                    us += up.buffer.get((y / 2) * up.rowStride + (x / 2) * up.pixelStride).toInt() and 0xFF
                    vs += vp.buffer.get((y / 2) * vp.rowStride + (x / 2) * vp.pixelStride).toInt() and 0xFF
                    cc++
                }
                x += 4
            }
            y += 4
        }
        return Bias(ys.toDouble() / max(1, yc), us.toDouble() / max(1, cc) - 128, vs.toDouble() / max(1, cc) - 128)
    }

    private inline fun render(rotation: Int, crop: Boolean, pixel: (Int, Int) -> Int): Bitmap {
        // Sample the sensor image (landscape) on a grid; rotate into display orientation.
        val step = if (crop) 1 else 8
        val sw = if (crop) min(width, 600) else width / step
        val sh = if (crop) min(height, 450) else height / step
        val x0 = if (crop) (width - sw) / 2 else 0
        val y0 = if (crop) (height - sh) / 2 else 0
        val rotate = rotation == 90 || rotation == 270
        val ow = if (rotate) sh else sw
        val oh = if (rotate) sw else sh
        val pixels = IntArray(ow * oh)
        for (j in 0 until sh) {
            for (i in 0 until sw) {
                val argb = pixel(x0 + i * step, y0 + j * step)
                val (ox, oy) = when (rotation) {
                    90 -> (sh - 1 - j) to i
                    180 -> (sw - 1 - i) to (sh - 1 - j)
                    270 -> j to (sw - 1 - i)
                    else -> i to j
                }
                pixels[oy * ow + ox] = argb
            }
        }
        return Bitmap.createBitmap(pixels, ow, oh, Bitmap.Config.ARGB_8888)
    }

    data class Bias(val y: Double = 0.0, val u: Double = 0.0, val v: Double = 0.0) {
        override fun toString() = "Y %.2f U %+.2f V %+.2f".format(y, u, v)
    }

    companion object {
        private fun copy(src: ByteBuffer, dst: ByteArray): ByteArray {
            val b = src.duplicate()
            b.rewind()
            val out = if (dst.size >= b.remaining()) dst else ByteArray(b.remaining())
            b.get(out, 0, b.remaining())
            return out
        }

        private fun srgbSlope(x: Double): Double = when {
            x >= 1.0 -> 0.0
            x <= 0.0031308 -> 12.92
            else -> 1.055 / 2.4 * x.pow(1 / 2.4 - 1)
        }

        private fun srgb(x: Double): Double =
            if (x <= 0.0031308) 12.92 * x else 1.055 * x.pow(1 / 2.4) - 0.055

        /**
         * Lookup tables indexed by accumulated luma: encoded output luma, and the gain for chroma
         * (the tone curve's slope there).
         */
        private fun buildLut(mode: StackMode, n: Int, bias: Double, ev: Float, scale: Int = 1): Pair<ByteArray, FloatArray> {
            val maxIndex = if (mode == StackMode.MAX) 255 else 255 * n
            val gain = 2.0.pow(ev.toDouble()) * scale
            val div = if (mode == StackMode.MEAN) n.toDouble() else 1.0
            val biasTotal = if (mode == StackMode.MAX) bias else bias * n
            val lut = ByteArray(maxIndex + 1)
            val ratio = FloatArray(maxIndex + 1)
            for (v in 0..maxIndex) {
                val linear = ((v - biasTotal) / div * gain).coerceAtLeast(0.0)
                val encoded = 255.0 * srgb(min(1.0, linear / 255.0))
                lut[v] = encoded.toInt().coerceIn(0, 255).toByte()
                // Colour differences scale with the slope of the tone curve at this luma (first-order
                // per-channel encoding). Clipped highlights get no chroma: they render white.
                ratio[v] = srgbSlope(linear / 255.0).toFloat()
            }
            return lut to ratio
        }

        private fun yuvToArgb(y: Int, u: Int, v: Int): Int {
            val r = (y + 1.402f * v).toInt().coerceIn(0, 255)
            val g = (y - 0.344136f * u - 0.714136f * v).toInt().coerceIn(0, 255)
            val b = (y + 1.772f * u).toInt().coerceIn(0, 255)
            return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
}
