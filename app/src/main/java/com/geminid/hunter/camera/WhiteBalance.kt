package com.geminid.hunter.camera

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.RggbChannelVector

/**
 * Manual white balance by colour temperature. Camera2 has no Kelvin control, so the gains and
 * colour matrix are computed from the sensor's own calibration (the DNG colour matrices the HAL
 * publishes for RAW-capable cameras), interpolated in mired between its two reference
 * illuminants, as described in the DNG specification.
 */
class WhiteBalance private constructor(
    private val illum1K: Double,
    private val illum2K: Double,
    private val colorMatrix1: DoubleArray,
    private val colorMatrix2: DoubleArray,
    private val forwardMatrix1: DoubleArray,
    private val forwardMatrix2: DoubleArray,
) {
    data class Manual(val gains: RggbChannelVector, val transform: ColorSpaceTransform)

    fun forKelvin(kelvin: Int): Manual {
        val k = kelvin.toDouble().coerceIn(2000.0, 12000.0)
        // Weight for matrix 1 by inverse temperature (mired) interpolation.
        val w = ((1 / k - 1 / illum2K) / (1 / illum1K - 1 / illum2K)).coerceIn(0.0, 1.0)
        val cm = blend(colorMatrix1, colorMatrix2, w)
        val fm = blend(forwardMatrix1, forwardMatrix2, w)

        val (x, y) = planckianXy(k)
        val xyz = doubleArrayOf(x / y, 1.0, (1 - x - y) / y)
        val neutral = mul(cm, xyz) // camera RGB response to a white surface lit at k
        val g = neutral[1]
        val gains = RggbChannelVector(
            (g / neutral[0]).toFloat(), 1f, 1f, (g / neutral[2]).toFloat(),
        )
        val ccm = mul3(XYZ_D50_TO_LINEAR_SRGB, fm)
        val rationals = IntArray(18)
        for (i in 0 until 9) {
            rationals[2 * i] = Math.round(ccm[i] * 10000).toInt()
            rationals[2 * i + 1] = 10000
        }
        return Manual(gains, ColorSpaceTransform(rationals))
    }

    companion object {
        /** Returns null if the camera doesn't publish the calibration needed for Kelvin WB. */
        fun from(c: CameraCharacteristics): WhiteBalance? {
            val i1 = c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) ?: return null
            val i2 = c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt() ?: i1
            val cm1 = c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)?.toArray() ?: return null
            val cm2 = c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)?.toArray() ?: cm1
            val fm1 = c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)?.toArray() ?: return null
            val fm2 = c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)?.toArray() ?: fm1
            val cc1 = c.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1)?.toArray()
            val cc2 = c.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2)?.toArray()
            val k1 = illuminantKelvin(i1.toInt()) ?: return null
            val k2 = illuminantKelvin(i2) ?: k1
            return WhiteBalance(
                k1, if (k2 == k1) k1 + 1 else k2,
                cc1?.let { mul3(it, cm1) } ?: cm1,
                cc2?.let { mul3(it, cm2) } ?: cm2,
                fm1, fm2,
            )
        }

        private fun ColorSpaceTransform.toArray(): DoubleArray {
            val out = DoubleArray(9)
            for (r in 0 until 3) for (col in 0 until 3) out[r * 3 + col] = getElement(col, r).toDouble()
            return out
        }

        private fun illuminantKelvin(i: Int): Double? = when (i) {
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_A, CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_TUNGSTEN -> 2856.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D50 -> 5003.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D55 -> 5503.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D65, CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_DAYLIGHT -> 6504.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D75 -> 7504.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_B -> 4874.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_C -> 6774.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_COOL_WHITE_FLUORESCENT -> 4150.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_WHITE_FLUORESCENT -> 3525.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_DAY_WHITE_FLUORESCENT -> 4600.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_DAYLIGHT_FLUORESCENT -> 6430.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_ISO_STUDIO_TUNGSTEN -> 3200.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_CLOUDY_WEATHER -> 6500.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_SHADE -> 7500.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_FINE_WEATHER -> 5500.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_FLASH -> 5500.0
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_FLUORESCENT -> 4200.0
            else -> null
        }

        /** CIE xy of the Planckian locus (Kim et al. cubic spline approximation, 1667–25000 K). */
        private fun planckianXy(t: Double): Pair<Double, Double> {
            val x = if (t <= 4000) {
                -0.2661239e9 / (t * t * t) - 0.2343589e6 / (t * t) + 0.8776956e3 / t + 0.179910
            } else {
                -3.0258469e9 / (t * t * t) + 2.1070379e6 / (t * t) + 0.2226347e3 / t + 0.240390
            }
            val y = when {
                t <= 2222 -> -1.1063814 * x * x * x - 1.34811020 * x * x + 2.18555832 * x - 0.20219683
                t <= 4000 -> -0.9549476 * x * x * x - 1.37418593 * x * x + 2.09137015 * x - 0.16748867
                else -> 3.0817580 * x * x * x - 5.87338670 * x * x + 3.75112997 * x - 0.37001483
            }
            return x to y
        }

        // Bradford-adapted XYZ (D50) -> linear sRGB.
        private val XYZ_D50_TO_LINEAR_SRGB = doubleArrayOf(
            3.1338561, -1.6168667, -0.4906146,
            -0.9787684, 1.9161415, 0.0334540,
            0.0719453, -0.2289914, 1.4052427,
        )

        private fun blend(a: DoubleArray, b: DoubleArray, w: Double) = DoubleArray(9) { a[it] * w + b[it] * (1 - w) }

        private fun mul(m: DoubleArray, v: DoubleArray) = DoubleArray(3) { r ->
            m[r * 3] * v[0] + m[r * 3 + 1] * v[1] + m[r * 3 + 2] * v[2]
        }

        private fun mul3(a: DoubleArray, b: DoubleArray) = DoubleArray(9) { i ->
            val r = i / 3
            val c = i % 3
            a[r * 3] * b[c] + a[r * 3 + 1] * b[3 + c] + a[r * 3 + 2] * b[6 + c]
        }
    }
}
