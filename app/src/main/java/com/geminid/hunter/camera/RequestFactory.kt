package com.geminid.hunter.camera

import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.TonemapCurve
import android.view.Surface
import com.geminid.hunter.session.ShootSettings
import com.geminid.hunter.session.WbMode

/**
 * Builds the single repeating request the camera runs. Exposure, ISO and focus are always fully
 * manual: auto exposure is never enabled, so the camera cannot quietly drift to other values.
 */
class RequestFactory(private val caps: CameraCapabilities, private val wb: WhiteBalance?) {

    /** Explains how Kelvin WB is realised, for the UI. */
    val kelvinSupported: Boolean get() = wb != null && caps.manualPostProcessing

    fun build(
        device: CameraDevice,
        targets: List<Surface>,
        settings: ShootSettings,
        subExposureNs: Long,
        /** Dark calibration: shortest possible exposure, so the frame measures only the noise floor. */
        dark: Boolean = false,
        /** Identifies which repeating request produced a frame. */
        tag: Any? = null,
    ): CaptureRequest {
        val b = device.createCaptureRequest(CameraDevice.TEMPLATE_MANUAL)
        b.setTag(tag)
        targets.forEach(b::addTarget)
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_CAPTURE_INTENT, CameraMetadata.CONTROL_CAPTURE_INTENT_MANUAL)
        b.set(CaptureRequest.CONTROL_SCENE_MODE, CameraMetadata.CONTROL_SCENE_MODE_DISABLED)
        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF)

        // Exposure: manual.
        val exposure = if (dark) caps.advertisedExposureNs.lower.coerceAtLeast(100_000L) else subExposureNs
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure)
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, subExposureNs)
        b.set(CaptureRequest.SENSOR_SENSITIVITY, settings.iso)

        // Focus: manual, in diopters (0 = infinity).
        b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
        if (caps.manualFocus) b.set(CaptureRequest.LENS_FOCUS_DISTANCE, settings.focusDiopters)

        // White balance.
        if (settings.wbMode == WbMode.KELVIN && kelvinSupported) {
            val m = wb!!.forKelvin(settings.kelvin)
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
            b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            b.set(CaptureRequest.COLOR_CORRECTION_GAINS, m.gains)
            b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, m.transform)
        } else {
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
        }

        // Linear tone curve: pixel values stay proportional to light, which stacking relies on.
        // The app applies the sRGB curve itself when it writes the photo.
        if (caps.manualPostProcessing) {
            val linear = floatArrayOf(0f, 0f, 1f, 1f)
            b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)
            b.set(CaptureRequest.TONEMAP_CURVE, TonemapCurve(linear, linear, linear))
        }
        b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
        b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
        if (CameraMetadata.HOT_PIXEL_MODE_HIGH_QUALITY in caps.hotPixelModes) {
            b.set(CaptureRequest.HOT_PIXEL_MODE, CameraMetadata.HOT_PIXEL_MODE_HIGH_QUALITY)
        }
        return b.build()
    }
}
