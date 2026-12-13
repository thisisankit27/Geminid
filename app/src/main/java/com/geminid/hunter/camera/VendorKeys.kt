package com.geminid.hunter.camera

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult

/**
 * Vendor metadata tags found in the Moto G60 (Qualcomm CHI HAL) camera dump.
 *
 * These are not part of the public Camera2 contract. Setting an unknown vendor key throws
 * IllegalArgumentException, so every use goes through [trySet]. Whether a tag actually changes
 * the sensor's behaviour is only known after the Hardware Lab has measured it.
 */
object VendorKeys {
    // Static info: the range the sensor driver supports, wider than the public
    // SENSOR_INFO_EXPOSURE_TIME_RANGE on this phone (32 s vs 0.25 s).
    val MOTO_SENSOR_EXPOSURE_RANGE = CameraCharacteristics.Key(
        "com.lenovo.moto.sensor.info.exposureTimeRange", LongArray::class.java,
    )
    val QCOM_PRIORITY_EXPOSURE_RANGE = CameraCharacteristics.Key(
        "org.codeaurora.qcamera3.iso_exp_priority.exposure_time_range", LongArray::class.java,
    )

    // Motorola exposure / ISO priority controls.
    val MOTO_EXP_PRI = CaptureRequest.Key("com.lenovo.moto.control.exp_pri", Long::class.javaObjectType)
    val MOTO_ISO_PRI = CaptureRequest.Key("com.lenovo.moto.control.iso_pri", Long::class.javaObjectType)
    val MOTO_EXP_PRI_RESULT = CaptureResult.Key("com.lenovo.moto.control.exp_pri", Long::class.javaObjectType)

    // Qualcomm ISO / exposure priority (Snapdragon Camera uses select_priority = 1 for
    // exposure-time priority, with the time in ns in use_iso_exp_priority).
    val QCOM_SELECT_PRIORITY = CaptureRequest.Key(
        "org.codeaurora.qcamera3.iso_exp_priority.select_priority", Int::class.javaObjectType,
    )
    val QCOM_USE_ISO_EXP_PRIORITY = CaptureRequest.Key(
        "org.codeaurora.qcamera3.iso_exp_priority.use_iso_exp_priority", Long::class.javaObjectType,
    )
    val QCOM_USE_ISO_VALUE = CaptureRequest.Key(
        "org.codeaurora.qcamera3.iso_exp_priority.use_iso_value", Int::class.javaObjectType,
    )

    // Qualcomm: lift the AE frame-rate floor that otherwise caps manual exposure time.
    val QUIC_DISABLE_FPS_LIMITS = CaptureRequest.Key(
        "org.quic.camera.manualExposure.disableFPSLimits", Byte::class.javaObjectType,
    )

    // Session parameter: identifies the client as Motorola's own camera app. The HAL lists it in
    // availableSessionKeys, so it is applied when the capture session is configured.
    val MOTO_IS_MOTCAMERA2 = CaptureRequest.Key("com.lenovo.moto.clientapp.is_motcamera2", Byte::class.javaObjectType)

    const val QCOM_PRIORITY_ISO = 0
    const val QCOM_PRIORITY_EXPOSURE = 1

    /** Sets a vendor key, returning false (instead of throwing) if the HAL doesn't define it. */
    fun <T> trySet(builder: CaptureRequest.Builder, key: CaptureRequest.Key<T>, value: T): Boolean =
        try {
            builder.set(key, value)
            true
        } catch (e: IllegalArgumentException) {
            false
        }

    fun <T> tryGet(result: CaptureResult, key: CaptureResult.Key<T>): T? =
        try {
            result.get(key)
        } catch (e: IllegalArgumentException) {
            null
        }

    fun <T> tryGet(chars: CameraCharacteristics, key: CameraCharacteristics.Key<T>): T? =
        try {
            chars.get(key)
        } catch (e: IllegalArgumentException) {
            null
        }
}
