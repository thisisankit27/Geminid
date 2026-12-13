package com.geminid.hunter.camera

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.os.Build
import android.util.Range
import android.util.Size

/**
 * What the rear main camera can really do, read from Camera2 at runtime plus the limits the
 * Hardware Lab measured on the phone. Nothing here is assumed from marketing specs.
 */
data class CameraCapabilities(
    val cameraId: String,
    val isoRange: Range<Int>,
    /** Range Camera2 advertises (SENSOR_INFO_EXPOSURE_TIME_RANGE). */
    val advertisedExposureNs: Range<Long>,
    /**
     * Longest single sensor exposure that was verified to collect proportionally more light.
     * Longer effective exposures are built by stacking sub-frames of at most this length.
     */
    val maxSubExposureNs: Long,
    val maxSubExposureSource: String,
    val manualSensor: Boolean,
    val manualPostProcessing: Boolean,
    val rawSupported: Boolean,
    val yuvSize: Size,
    val rawSize: Size?,
    val minFocusDiopters: Float,
    val focusCalibration: Int,
    val sensorOrientation: Int,
    val aperture: Float?,
    val focalLengthMm: Float?,
    val hardwareLevel: Int,
    val awbModes: IntArray,
    val hotPixelModes: IntArray,
    val vendorExposureRangeNs: LongArray?,
) {
    val manualFocus: Boolean get() = minFocusDiopters > 0f

    val focusCalibrationLabel: String
        get() = when (focusCalibration) {
            CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_CALIBRATED -> "calibrated"
            CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_APPROXIMATE -> "approximate"
            else -> "uncalibrated"
        }

    val hardwareLevelLabel: String
        get() = when (hardwareLevel) {
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
            else -> "UNKNOWN"
        }

    companion object {
        /**
         * Limits measured with the Hardware Lab linearity sweep (linear tonemap, interleaved
         * 250 ms reference), keyed by Build.DEVICE.
         *
         * moto g(60) "hanoip", camera 0: light scales linearly up to 680 ms; at 685 ms and above
         * the frame comes back black while metadata still reports the requested time (the
         * sensor's integration counter wraps). 660 ms leaves a safety margin.
         *
         * moto g05 "lamul" (MediaTek Helio G81), camera 0: linear up to 500 ms; from about 550 ms
         * to 800 ms the frame gathers no more light, and longer exposures take as long as
         * requested (a 10 s sub-frame meant 10 s before each preview update).
         */
        private val MEASURED_MAX_SUB_EXPOSURE_NS = mapOf(
            "hanoip" to 660_000_000L,
            "lamul" to 500_000_000L,
        )

        /**
         * Sub-exposure limit for phones nobody has measured. The advertised range is often far
         * longer than what the sensor delivers proportionally (32 s advertised on both phones
         * tested, 0.5–0.68 s real), and long sub-frames also make the live preview wait that long.
         * Stacking keeps the photo's total exposure the same, so a short safe sub-frame costs
         * nothing the user asked for. The Hardware Lab sweep can raise it for a specific phone.
         */
        const val UNMEASURED_MAX_SUB_EXPOSURE_NS = 500_000_000L

        fun load(context: Context): CameraCapabilities {
            val manager = context.getSystemService(CameraManager::class.java)
            val id = pickRearMainCamera(manager)
            val c = manager.getCameraCharacteristics(id)
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
            val yuv = map.getOutputSizes(ImageFormat.YUV_420_888).maxBy { it.width.toLong() * it.height }
            val raw = if (CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW in caps) {
                map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width.toLong() * it.height }
            } else {
                null
            }
            val advertised = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: Range(0L, 0L)
            val measured = MEASURED_MAX_SUB_EXPOSURE_NS[Build.DEVICE]
            val labOverride = LabResults.verifiedMaxSubExposureNs(context)
            val (maxSub, source) = when {
                labOverride != null -> labOverride to "measured on this phone (Hardware Lab)"
                measured != null -> measured to "measured on ${Build.MODEL} (Hardware Lab sweep)"
                else -> minOf(advertised.upper, UNMEASURED_MAX_SUB_EXPOSURE_NS) to
                    "safe default; run the Hardware Lab sweep to measure this phone"
            }
            return CameraCapabilities(
                cameraId = id,
                isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(100, 100),
                advertisedExposureNs = advertised,
                maxSubExposureNs = maxSub,
                maxSubExposureSource = source,
                manualSensor = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps,
                manualPostProcessing = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING in caps,
                rawSupported = raw != null,
                yuvSize = yuv,
                rawSize = raw,
                minFocusDiopters = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
                focusCalibration = c.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION) ?: 0,
                sensorOrientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
                aperture = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull(),
                focalLengthMm = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull(),
                hardwareLevel = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) ?: -1,
                awbModes = c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: IntArray(0),
                hotPixelModes = c.get(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES) ?: IntArray(0),
                vendorExposureRangeNs = VendorKeys.tryGet(c, VendorKeys.MOTO_SENSOR_EXPOSURE_RANGE),
            )
        }

        /** First back-facing camera that supports manual sensor control (camera "0" = 1x main on the G60). */
        private fun pickRearMainCamera(manager: CameraManager): String {
            val back = manager.cameraIdList.filter {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                    CameraMetadata.LENS_FACING_BACK
            }
            return back.firstOrNull { id ->
                val caps = manager.getCameraCharacteristics(id).get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                caps != null && CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps
            } ?: back.firstOrNull() ?: error("No rear camera found")
        }
    }
}

/** Stores a sub-exposure limit verified by the in-app Hardware Lab sweep. */
object LabResults {
    private const val PREFS = "lab"
    private const val KEY = "verified_max_sub_exposure_ns"

    fun verifiedMaxSubExposureNs(context: Context): Long? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY, -1L).takeIf { it > 0 }

    fun save(context: Context, ns: Long) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(KEY, ns).apply()
    }
}
