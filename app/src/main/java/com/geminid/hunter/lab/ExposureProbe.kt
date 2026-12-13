package com.geminid.hunter.lab

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import com.geminid.hunter.camera.VendorKeys
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Hardware Lab: finds out, by measurement, the longest exposure this phone really delivers
 * through Camera2.
 *
 * For each strategy it requests an exposure and records what the HAL reports, how long the
 * capture actually took on the wall clock, and how bright the frame is compared with a
 * 0.25 s reference at the same ISO. Metadata alone is never trusted: a longer exposure must
 * also take longer and gather more light.
 */
class ExposureProbe(
    private val context: Context,
    private val log: (String) -> Unit,
) {
    private enum class Strategy(val label: String) {
        PUBLIC_MANUAL("Public Camera2 manual exposure"),
        MOTO_EXP_PRI_AE_OFF("Moto exp_pri + iso_pri, AE off"),
        MOTO_EXP_PRI_AE_ON("Moto exp_pri + iso_pri, AE on"),
        QCOM_PRIORITY_AE_ON("QCOM exposure priority, AE on"),
        QCOM_PRIORITY_AE_OFF("QCOM exposure priority, AE off"),
        QUIC_DISABLE_FPS_LIMITS("QUIC disableFPSLimits, AE off"),
        ALL_VENDOR_AE_OFF("All vendor tags, AE off"),
    }

    private class Shot(
        val resultExposureNs: Long?,
        val resultFrameDurationNs: Long?,
        val resultIso: Int?,
        val motoExpPriResult: Long?,
        val submitToStartedMs: Long,
        val startedToImageMs: Long,
        val meanLuma: Double,
        val error: String?,
        val vendorKeysAccepted: Boolean,
    )

    /** When true, frames use a linear tonemap curve so luma is proportional to collected light. */
    private var linearTonemap = false

    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler
    private lateinit var executor: Executor

    /** How the capture session is configured (session parameters pick the sensor mode). */
    private enum class SessionVariant(val label: String) {
        DEFAULT("No session parameters"),
        FPS_7("Session param AE_TARGET_FPS_RANGE=[7,7]"),
        MOTCAMERA2("Session param com.lenovo.moto.clientapp.is_motcamera2=1"),
        MOTCAMERA2_FPS_7("is_motcamera2=1 + AE_TARGET_FPS_RANGE=[7,7]"),
    }

    private val strategiesPerVariant = mapOf(
        SessionVariant.DEFAULT to Strategy.entries.toList(),
        SessionVariant.FPS_7 to listOf(Strategy.PUBLIC_MANUAL, Strategy.ALL_VENDOR_AE_OFF),
        SessionVariant.MOTCAMERA2 to listOf(
            Strategy.PUBLIC_MANUAL, Strategy.MOTO_EXP_PRI_AE_OFF, Strategy.MOTO_EXP_PRI_AE_ON, Strategy.ALL_VENDOR_AE_OFF,
        ),
        SessionVariant.MOTCAMERA2_FPS_7 to listOf(Strategy.PUBLIC_MANUAL, Strategy.MOTO_EXP_PRI_AE_OFF),
    )

    suspend fun run(
        cameraId: String = "0",
        iso: Int = 100,
        targetsSec: List<Double> = listOf(2.0, 10.0, 32.0),
        variants: List<String>? = null,
    ): File {
        thread = HandlerThread("lab-camera").apply { start() }
        handler = Handler(thread.looper)
        executor = Executor { handler.post(it) }
        val report = JSONObject()
        val manager = context.getSystemService(CameraManager::class.java)
        val chars = manager.getCameraCharacteristics(cameraId)
        report.put("cameraId", cameraId)
        report.put("iso", iso)
        report.put("publicExposureRangeNs", chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE).toString())
        report.put("publicMaxFrameDurationNs", chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION))
        report.put("publicIsoRange", chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE).toString())
        report.put("motoVendorExposureRangeNs", VendorKeys.tryGet(chars, VendorKeys.MOTO_SENSOR_EXPOSURE_RANGE)?.joinToString())
        log("Public exposure range ${report["publicExposureRangeNs"]}, vendor ${report["motoVendorExposureRangeNs"]}")

        val reader = largestYuvReader(context, cameraId)
        var device: CameraDevice? = null
        val attempts = JSONArray()
        val verified = JSONObject()
        try {
            device = openCamera(manager, cameraId)
            for (variant in SessionVariant.entries) {
                if (variants != null && variant.name !in variants) continue
                log("=== Session: ${variant.label}")
                val session = try {
                    createSession(device, reader, sessionParams(device, variant))
                } catch (e: Exception) {
                    log("   session failed: $e")
                    attempts.put(JSONObject().put("session", variant.name).put("error", "session: $e"))
                    continue
                }
                // Warm-up: the first frames after a session starts can carry stale settings.
                shoot(device, session, reader, Strategy.PUBLIC_MANUAL, 250_000_000L, iso)
                val ref = shoot(device, session, reader, Strategy.PUBLIC_MANUAL, 250_000_000L, iso)
                log("   reference 0.25 s: luma=${"%.2f".format(ref.meanLuma)} resultExp=${ref.resultExposureNs}")
                for (strategy in strategiesPerVariant.getValue(variant)) {
                    for (target in targetsSec) {
                        val ns = (target * 1e9).toLong()
                        val shot = shoot(device, session, reader, strategy, ns, iso)
                        val ratio = if (ref.meanLuma > 0.5) shot.meanLuma / ref.meanLuma else Double.NaN
                        val expectedRatio = ns / 250_000_000.0
                        // The HAL reports the exposure it really used; it must match the request.
                        // (The Moto exp_pri result tag only echoes the request, so it is not evidence.)
                        val metadataOk = (shot.resultExposureNs ?: 0L) >= ns * 0.9
                        val brighter = ratio.isNaN() || ratio >= expectedRatio * 0.4 || shot.meanLuma > 230
                        val tookLongEnough = shot.startedToImageMs + shot.submitToStartedMs >= target * 1000 * 0.8
                        val pass = shot.error == null && metadataOk && brighter && tookLongEnough
                        attempts.put(
                            JSONObject()
                                .put("session", variant.name)
                                .put("strategy", strategy.name)
                                .put("requestedSec", target)
                                .put("vendorKeysAccepted", shot.vendorKeysAccepted)
                                .put("resultExposureNs", shot.resultExposureNs)
                                .put("resultFrameDurationNs", shot.resultFrameDurationNs)
                                .put("resultIso", shot.resultIso)
                                .put("motoExpPriResult", shot.motoExpPriResult)
                                .put("submitToStartedMs", shot.submitToStartedMs)
                                .put("startedToImageMs", shot.startedToImageMs)
                                .put("meanLuma", shot.meanLuma)
                                .put("referenceLuma", ref.meanLuma)
                                .put("lumaRatioVsRef", ratio)
                                .put("expectedRatio", expectedRatio)
                                .put("pass", pass)
                                .put("error", shot.error),
                        )
                        log(
                            "   ${strategy.name} @${target}s: exp=${shot.resultExposureNs} fd=${shot.resultFrameDurationNs} " +
                                "iso=${shot.resultIso} motoExp=${shot.motoExpPriResult} keys=${shot.vendorKeysAccepted} " +
                                "wall=${shot.submitToStartedMs}+${shot.startedToImageMs}ms " +
                                "luma=${"%.2f".format(shot.meanLuma)} ratio=${"%.2f".format(ratio)} pass=$pass err=${shot.error}",
                        )
                        if (pass) verified.put("${variant.name}/${strategy.name}", target)
                        // A strategy that fails at a short target won't pass a longer one.
                        if (!pass) break
                    }
                }
                session.close()
            }
        } catch (e: Exception) {
            Log.e(TAG, "probe failed", e)
            report.put("fatalError", e.toString())
            log("FATAL: $e")
        } finally {
            device?.close()
            reader.close()
            thread.quitSafely()
        }
        report.put("attempts", attempts)
        report.put("verifiedMaxSec", verified)
        log("Verified: $verified")
        val dir = File(context.getExternalFilesDir(null), "lab").apply { mkdirs() }
        val out = File(dir, "exposure_probe.json")
        out.writeText(report.toString(2))
        log("Report written: ${out.absolutePath}")
        return out
    }

    /**
     * Linearity sweep with a linear tone curve: luma must scale with exposure time up to the real
     * maximum, then stay flat where the HAL clamps.
     */
    suspend fun sweep(cameraId: String = "0", iso: Int = 400, exposuresMs: List<Int> = listOf(100, 200, 300, 400, 500, 600, 650, 680, 700, 800, 1000, 1500, 2000, 4000, 8000)): File {
        thread = HandlerThread("lab-camera").apply { start() }
        handler = Handler(thread.looper)
        executor = Executor { handler.post(it) }
        linearTonemap = true
        val manager = context.getSystemService(CameraManager::class.java)
        val reader = largestYuvReader(context, cameraId)
        var device: CameraDevice? = null
        val rows = JSONArray()
        try {
            device = openCamera(manager, cameraId)
            val session = createSession(device, reader, null)
            shoot(device, session, reader, Strategy.PUBLIC_MANUAL, 100_000_000L, iso)
            // Dark frame at the shortest exposure: approximates the black offset to subtract.
            val dark = shoot(device, session, reader, Strategy.PUBLIC_MANUAL, 100_000L, iso).meanLuma
            log("Sweep ISO $iso, linear tonemap. Offset (0.1 ms frame) luma=${"%.2f".format(dark)}")
            // Each test frame is bracketed by a 250 ms reference so ambient-light drift cancels.
            for (ms in exposuresMs) {
                val refBefore = shoot(device, session, reader, Strategy.PUBLIC_MANUAL, 250_000_000L, iso).meanLuma - dark
                val shot = shoot(device, session, reader, Strategy.PUBLIC_MANUAL, ms * 1_000_000L, iso)
                val refAfter = shoot(device, session, reader, Strategy.PUBLIC_MANUAL, 250_000_000L, iso).meanLuma - dark
                val ref = (refBefore + refAfter) / 2
                val signal = shot.meanLuma - dark
                val measuredRatio = if (ref > 0.3) signal / ref else Double.NaN
                val expectedRatio = ms / 250.0
                val linearity = measuredRatio / expectedRatio
                log(
                    "   req=${ms}ms exp=${shot.resultExposureNs} iso=${shot.resultIso} luma=${"%.2f".format(shot.meanLuma)} " +
                        "ref=${"%.2f".format(refBefore)}/${"%.2f".format(refAfter)} ratio=${"%.2f".format(measuredRatio)} " +
                        "expected=${"%.2f".format(expectedRatio)} linearity=${"%.2f".format(linearity)}",
                )
                rows.put(
                    JSONObject().put("requestedMs", ms).put("resultExposureNs", shot.resultExposureNs)
                        .put("meanLuma", shot.meanLuma).put("offsetLuma", dark)
                        .put("refBefore", refBefore).put("refAfter", refAfter)
                        .put("ratio", measuredRatio).put("expectedRatio", expectedRatio).put("linearity", linearity),
                )
            }
            session.close()
        } catch (e: Exception) {
            log("FATAL: $e")
        } finally {
            device?.close()
            reader.close()
            thread.quitSafely()
            linearTonemap = false
        }
        // Longest exposure that still collects proportionally more light, with every shorter one passing too.
        var verifiedMs = 0
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val lin = row.optDouble("linearity", Double.NaN)
            // 0.9: a sensor that plateaus (moto g05 gathers no extra light from 550 to 800 ms)
            // must not pass on a frame that is only 10–30 % short of its expected light.
            if (lin.isNaN() || lin < 0.9 || lin > 1.6) break
            verifiedMs = maxOf(verifiedMs, row.getInt("requestedMs"))
        }
        if (verifiedMs > 0) {
            val ns = (verifiedMs * 0.97 * 1_000_000).toLong()
            com.geminid.hunter.camera.LabResults.save(context, ns)
            log("Verified linear up to $verifiedMs ms; the app will use ${ns / 1_000_000} ms sub-exposures from now on.")
        } else {
            log("No exposure passed the linearity check; keeping the previous limit.")
        }
        val out = File(File(context.getExternalFilesDir(null), "lab").apply { mkdirs() }, "linearity_sweep.json")
        out.writeText(JSONObject().put("iso", iso).put("rows", rows).toString(2))
        log("Report written: ${out.absolutePath}")
        return out
    }

    private fun sessionParams(device: CameraDevice, variant: SessionVariant): CaptureRequest? {
        if (variant == SessionVariant.DEFAULT) return null
        val b = device.createCaptureRequest(CameraDevice.TEMPLATE_MANUAL)
        if (variant == SessionVariant.FPS_7 || variant == SessionVariant.MOTCAMERA2_FPS_7) {
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, android.util.Range(7, 7))
        }
        if (variant == SessionVariant.MOTCAMERA2 || variant == SessionVariant.MOTCAMERA2_FPS_7) {
            check(VendorKeys.trySet(b, VendorKeys.MOTO_IS_MOTCAMERA2, 1.toByte())) { "is_motcamera2 rejected" }
        }
        return b.build()
    }

    private suspend fun shoot(
        device: CameraDevice,
        session: CameraCaptureSession,
        reader: ImageReader,
        strategy: Strategy,
        exposureNs: Long,
        iso: Int,
    ): Shot {
        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_MANUAL)
        builder.addTarget(reader.surface)
        builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
        builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
        builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f)
        builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
        builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
        if (linearTonemap) {
            val linear = floatArrayOf(0f, 0f, 1f, 1f)
            builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
            builder.set(CaptureRequest.TONEMAP_CURVE, android.hardware.camera2.params.TonemapCurve(linear, linear, linear))
        }

        fun manual() {
            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureNs)
            builder.set(CaptureRequest.SENSOR_FRAME_DURATION, exposureNs)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
        }

        fun aeOn() {
            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        }

        var accepted = true
        when (strategy) {
            Strategy.PUBLIC_MANUAL -> manual()
            Strategy.MOTO_EXP_PRI_AE_OFF -> {
                manual()
                accepted = VendorKeys.trySet(builder, VendorKeys.MOTO_EXP_PRI, exposureNs) and
                    VendorKeys.trySet(builder, VendorKeys.MOTO_ISO_PRI, iso.toLong())
            }
            Strategy.MOTO_EXP_PRI_AE_ON -> {
                aeOn()
                accepted = VendorKeys.trySet(builder, VendorKeys.MOTO_EXP_PRI, exposureNs) and
                    VendorKeys.trySet(builder, VendorKeys.MOTO_ISO_PRI, iso.toLong())
            }
            Strategy.QCOM_PRIORITY_AE_ON -> {
                aeOn()
                accepted = VendorKeys.trySet(builder, VendorKeys.QCOM_SELECT_PRIORITY, VendorKeys.QCOM_PRIORITY_EXPOSURE) and
                    VendorKeys.trySet(builder, VendorKeys.QCOM_USE_ISO_EXP_PRIORITY, exposureNs)
            }
            Strategy.QCOM_PRIORITY_AE_OFF -> {
                manual()
                accepted = VendorKeys.trySet(builder, VendorKeys.QCOM_SELECT_PRIORITY, VendorKeys.QCOM_PRIORITY_EXPOSURE) and
                    VendorKeys.trySet(builder, VendorKeys.QCOM_USE_ISO_EXP_PRIORITY, exposureNs)
            }
            Strategy.QUIC_DISABLE_FPS_LIMITS -> {
                manual()
                accepted = VendorKeys.trySet(builder, VendorKeys.QUIC_DISABLE_FPS_LIMITS, 1.toByte())
            }
            Strategy.ALL_VENDOR_AE_OFF -> {
                manual()
                accepted = VendorKeys.trySet(builder, VendorKeys.QUIC_DISABLE_FPS_LIMITS, 1.toByte()) and
                    VendorKeys.trySet(builder, VendorKeys.MOTO_EXP_PRI, exposureNs) and
                    VendorKeys.trySet(builder, VendorKeys.MOTO_ISO_PRI, iso.toLong()) and
                    VendorKeys.trySet(builder, VendorKeys.QCOM_SELECT_PRIORITY, VendorKeys.QCOM_PRIORITY_EXPOSURE) and
                    VendorKeys.trySet(builder, VendorKeys.QCOM_USE_ISO_EXP_PRIORITY, exposureNs)
            }
        }

        val started = CompletableDeferred<Long>()
        val result = CompletableDeferred<TotalCaptureResult?>()
        val luma = CompletableDeferred<Pair<Long, Double>>()
        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireNextImage() ?: return@setOnImageAvailableListener
            try {
                luma.complete(SystemClock.elapsedRealtime() to meanLuma(image))
            } finally {
                image.close()
            }
        }, handler)

        val submitted = SystemClock.elapsedRealtime()
        session.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureStarted(s: CameraCaptureSession, r: CaptureRequest, ts: Long, frame: Long) {
                started.complete(SystemClock.elapsedRealtime())
            }

            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                result.complete(res)
            }

            override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                result.complete(null)
            }
        }, handler)

        val timeoutMs = exposureNs / 1_000_000 + 20_000
        val img = withTimeoutOrNull(timeoutMs) { luma.await() }
        val res = withTimeoutOrNull(5_000) { result.await() }
        val startedAt = if (started.isCompleted) started.getCompleted() else submitted
        reader.setOnImageAvailableListener(null, null)
        if (img == null) {
            session.abortCaptures()
            return Shot(null, null, null, null, startedAt - submitted, -1, 0.0, "timeout after ${timeoutMs}ms", accepted)
        }
        return Shot(
            resultExposureNs = res?.get(CaptureResult.SENSOR_EXPOSURE_TIME),
            resultFrameDurationNs = res?.get(CaptureResult.SENSOR_FRAME_DURATION),
            resultIso = res?.get(CaptureResult.SENSOR_SENSITIVITY),
            motoExpPriResult = res?.let { VendorKeys.tryGet(it, VendorKeys.MOTO_EXP_PRI_RESULT) },
            submitToStartedMs = startedAt - submitted,
            startedToImageMs = img.first - startedAt,
            meanLuma = img.second,
            error = if (res == null) "capture failed / no result" else null,
            vendorKeysAccepted = accepted,
        )
    }

    /** The probe must use a size the camera lists; 4000×3000 doesn't exist on every sensor. */
    private fun largestYuvReader(context: Context, cameraId: String): ImageReader {
        val map = context.getSystemService(CameraManager::class.java).getCameraCharacteristics(cameraId)
            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val size = map.getOutputSizes(ImageFormat.YUV_420_888).maxBy { it.width.toLong() * it.height }
        return ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
    }

    private fun meanLuma(image: android.media.Image): Double {
        val plane = image.planes[0]
        val buf = plane.buffer
        val rowStride = plane.rowStride
        val pixStride = plane.pixelStride
        var sum = 0L
        var n = 0L
        var y = 0
        while (y < image.height) {
            var x = 0
            val row = y * rowStride
            while (x < image.width) {
                sum += buf.get(row + x * pixStride).toInt() and 0xFF
                n++
                x += 8
            }
            y += 8
        }
        return if (n == 0L) 0.0 else sum.toDouble() / n
    }

    @SuppressLint("MissingPermission")
    private suspend fun openCamera(manager: CameraManager, id: String): CameraDevice =
        suspendCancellableCoroutine { cont ->
            manager.openCamera(id, executor, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) = cont.resume(camera)
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (cont.isActive) cont.resumeWithException(IllegalStateException("camera disconnected"))
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (cont.isActive) cont.resumeWithException(IllegalStateException("camera error $error"))
                }
            })
        }

    private suspend fun createSession(device: CameraDevice, reader: ImageReader, params: CaptureRequest?): CameraCaptureSession =
        suspendCancellableCoroutine { cont ->
            val config = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(OutputConfiguration(reader.surface)),
                executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) = cont.resume(session)
                    override fun onConfigureFailed(session: CameraCaptureSession) =
                        cont.resumeWithException(IllegalStateException("session configure failed"))
                },
            )
            if (params != null) config.sessionParameters = params
            device.createCaptureSession(config)
        }

    companion object {
        const val TAG = "GMH-Lab"
    }
}
