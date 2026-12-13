package com.geminid.hunter.service

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.util.Size
import com.geminid.hunter.camera.CameraCapabilities
import com.geminid.hunter.camera.CameraEngine
import com.geminid.hunter.camera.FrameStacker
import com.geminid.hunter.camera.RequestFactory
import com.geminid.hunter.camera.WhiteBalance
import com.geminid.hunter.session.CaptureLog
import com.geminid.hunter.session.ExposurePlan
import com.geminid.hunter.session.PauseReason
import com.geminid.hunter.session.Phase
import com.geminid.hunter.session.SessionHub
import com.geminid.hunter.session.SessionRecord
import com.geminid.hunter.session.SessionRepository
import com.geminid.hunter.session.StackMode
import com.geminid.hunter.session.SessionStatus
import com.geminid.hunter.session.SessionSummary
import com.geminid.hunter.session.ShootSettings
import com.geminid.hunter.session.WbMode
import com.geminid.hunter.session.formatSec
import com.geminid.hunter.session.validate
import com.geminid.hunter.storage.PhotoMeta
import com.geminid.hunter.storage.PhotoWriter
import com.geminid.hunter.storage.SavedFile
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max

/**
 * The capture engine: turns a continuous stream of sub-frames into a sequence of photos.
 *
 * One repeating request keeps the sensor exposing back to back. When a photo is due, the next
 * N frames are assigned to it at exposure start (onCaptureStarted), accumulated as they arrive,
 * and the finished photo is handed to a writer thread. Frames between photos are dropped.
 *
 * All state below is confined to the pipeline thread ([handler]); public methods post to it.
 */
class SessionController(
    private val context: Context,
    private val callbacks: Callbacks,
) : CameraEngine.Listener {

    interface Callbacks {
        fun onSessionFinished(record: SessionRecord)
        fun onStartRejected(problems: List<String>)
        fun onAlert(title: String, text: String)
        fun onStatusChanged()
    }

    private val thread = HandlerThread("gmh-pipeline", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)
    private val callbackThread = HandlerThread("gmh-callbacks", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val callbackHandler = Handler(callbackThread.looper)
    private val writerExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "gmh-writer") }

    val caps: CameraCapabilities = CameraCapabilities.load(context)
    private val chars: CameraCharacteristics =
        context.getSystemService(CameraManager::class.java).getCameraCharacteristics(caps.cameraId)
    val requests = RequestFactory(caps, WhiteBalance.from(chars))
    private val engine = CameraEngine(context, caps, handler, callbackHandler, this)
    private val stacker = FrameStacker(caps.yuvSize.width, caps.yuvSize.height, caps.rawSize)
    private val writer = PhotoWriter(context)
    private val repo = SessionRepository(context)

    // Output buffers, recycled between the pipeline and writer threads.
    private val nv21Pool = ArrayBlockingQueue<ByteArray>(2)
    private var nv21Allocated = 0
    private val rawPool = ArrayBlockingQueue<ByteBuffer>(1)
    private var rawAllocated = false

    // ---- pipeline-thread state ----
    private var settings = ShootSettings()
    private var plan = ExposurePlan.of(settings.exposureSec, caps)
    private var phase = Phase.IDLE
    private var previewWanted = false
    private var focusCheck = false
    private var record: SessionRecord? = null

    private var requestCounter = 0
    private var lightTag = -1
    private var darkTag = -1
    private var darkSamples = 0
    private var calibrating = false
    private var bias = FrameStacker.Bias()
    private var streaming = false

    private class Stack(val startWallMs: Long, val startElapsed: Long, val frames: Int, val scheduledStart: Long) {
        val assigned = LinkedHashSet<Long>()
        var yuv = 0
        var raw = 0

        /** When all images were in; the capture metadata may still be on its way. */
        var imagesDoneAt = 0L
    }

    private var stack: Stack? = null
    private var nextStackAt = 0L

    /** Ideal start of the next photo on the interval grid (0 = start at the next frame and re-anchor). */
    private var scheduledAt = 0L
    private var stopReason: String? = null
    private var pendingWrites = 0
    private var reopenAttempts = 0
    private var lastFrameElapsed = 0L
    private var lastPreviewElapsed = 0L
    private var lastReportElapsed = 0L
    private var activeSince = 0L
    private var storageWarned = false

    // On this HAL an image can arrive a few ms before its onCaptureStarted. Such images are held
    // (bounded) until the start callback tells us which request produced them.
    private val earlyYuv = LinkedHashMap<Long, Image>()
    private val earlyRaw = LinkedHashMap<Long, Image>()
    private var earlyImages = 0L

    /** Request tag of every frame by sensor timestamp; written by the callback thread, read by the pipeline. */
    private val tagByTs = java.util.concurrent.ConcurrentHashMap<Long, Int>()
    private val tagOrder = ArrayDeque<Long>() // callback thread only
    private val decided = BoundedMap<Long, Boolean>(128)

    /**
     * Sensor timestamp of the first confirmed frame of the current light request. The repeating
     * request doesn't change until the next startLight/startCalibration, so every later frame
     * belongs to it. That keeps capture independent of onCaptureStarted, which this HAL can
     * deliver several frames late (notably with RAW enabled).
     */
    private var lightSince = Long.MAX_VALUE
    private val tsByFrame = BoundedMap<Long, Long>(64)
    private val resultByTs = BoundedMap<Long, TotalCaptureResult>(64)

    // ------------------------------------------------------------------ public API

    fun setPreviewWanted(wanted: Boolean) = handler.post {
        previewWanted = wanted
        if (wanted && phase == Phase.IDLE) {
            phase = Phase.PREVIEW
            openCamera()
        } else if (!wanted && phase == Phase.PREVIEW) {
            closeCamera()
            phase = Phase.IDLE
            publish(status = "Camera closed")
        }
    }

    fun setFocusCheck(on: Boolean) = handler.post { focusCheck = on }

    /** Setup changes. Ignored while a session runs: settings are locked for the whole session. */
    fun applySettings(new: ShootSettings) = handler.post {
        if (phase == Phase.SHOOTING || phase == Phase.PAUSED) return@post
        val rawChanged = new.saveDng != settings.saveDng
        val isoChanged = new.iso != settings.iso
        settings = new
        plan = ExposurePlan.of(new.exposureSec, caps)
        publish()
        // While the camera is still opening, onCameraReady picks up the new settings.
        if (phase == Phase.PREVIEW && engine.isReady) {
            when {
                rawChanged -> openCamera()
                isoChanged -> startCalibration() // the noise floor depends on ISO
                else -> startLight()
            }
        }
    }

    fun startSession(newSettings: ShootSettings, resume: SessionRecord?) = handler.post {
        if (phase == Phase.SHOOTING || phase == Phase.PAUSED) return@post
        val problems = newSettings.validate(caps)
        if (problems.isNotEmpty()) {
            callbacks.onStartRejected(problems)
            return@post
        }
        settings = newSettings
        plan = ExposurePlan.of(settings.exposureSec, caps)
        val base = resume?.copy(status = SessionStatus.ACTIVE, endReason = null, endedAtMs = 0)
            ?: repo.newRecord(settings)
        val firstFree = runCatching { writer.nextIndex(base.folderDate) }.getOrDefault(1)
        record = base.copy(nextIndex = max(base.nextIndex, firstFree))
        repo.save(record!!)
        phase = Phase.SHOOTING
        stopReason = null
        pendingWrites = 0
        reopenAttempts = 0
        storageWarned = false
        activeSince = SystemClock.elapsedRealtime()
        nextStackAt = 0
        scheduledAt = 0
        stack = null
        SessionHub.update { it.copy(summary = null, recovery = null, lastThumb = if (resume == null) null else it.lastThumb) }
        if (engine.isReady && engine.rawEnabled == settings.saveDng) startCalibration() else openCamera()
        publish()
        Log.i(TAG, "Session ${record!!.id} started: ${plan.describe(settings.stackMode)}, ISO ${settings.iso}, interval ${settings.intervalSec}s")
    }

    fun pause(reason: PauseReason) = handler.post {
        if (phase != Phase.SHOOTING) return@post
        abandonStack(null)
        if (reason == PauseReason.THERMAL || reason == PauseReason.CAMERA) closeCamera() else stopStreaming()
        accumulateActive()
        phase = Phase.PAUSED
        record = record?.copy(status = SessionStatus.PAUSED)?.also(repo::save)
        publish(pauseReason = reason, status = if (engine.isReady) "Camera idle (paused)" else "Camera closed (paused)")
        Log.i(TAG, "Paused: $reason")
    }

    fun resume() = handler.post {
        if (phase != Phase.PAUSED) return@post
        phase = Phase.SHOOTING
        activeSince = SystemClock.elapsedRealtime()
        nextStackAt = 0
        scheduledAt = 0
        reopenAttempts = 0
        record = record?.copy(status = SessionStatus.ACTIVE)?.also(repo::save)
        if (engine.isReady) startCalibration() else openCamera()
        publish()
        Log.i(TAG, "Resumed")
    }

    fun stop(reason: String) = handler.post { requestStop(reason) }

    fun currentPauseReason(): PauseReason? = SessionHub.state.value.pauseReason

    fun release() {
        handler.post {
            closeCamera()
            thread.quitSafely()
            callbackThread.quitSafely()
        }
        writerExecutor.shutdown()
    }

    // ------------------------------------------------------------------ camera lifecycle

    private fun openCamera() {
        streaming = false
        publish(status = "Opening camera")
        engine.open(withRaw = settings.saveDng)
    }

    private fun closeCamera() {
        streaming = false
        calibrating = false
        dropEarlyImages()
        engine.close()
    }

    private fun dropEarlyImages() {
        earlyYuv.values.forEach { it.close() }
        earlyYuv.clear()
        earlyRaw.values.forEach { it.close() }
        earlyRaw.clear()
    }

    private fun stopStreaming() {
        streaming = false
        engine.stopRepeating()
    }

    override fun onCameraReady() {
        warnIfRawUnavailable()
        when (phase) {
            Phase.SHOOTING, Phase.PREVIEW -> startCalibration()
            else -> publish(status = "Camera ready")
        }
    }

    private fun warnIfRawUnavailable() {
        if (settings.saveDng && !engine.rawEnabled) {
            SessionHub.addError("RAW/DNG is not available with this camera configuration; saving JPEG only")
        }
    }

    private fun startCalibration() {
        val device = engine.device() ?: return
        darkTag = ++requestCounter
        // No light request is active until startLight(): late callbacks of the previous light
        // request must neither extend a stack nor re-arm timestamp classification.
        lightTag = -1
        lightSince = Long.MAX_VALUE
        abandonStack(null)
        darkSamples = 0
        calibrating = true
        if (engine.setRepeating(requests.build(device, engine.targets, settings, plan.subExposureNs, dark = true, tag = darkTag))) {
            streaming = true
            lastFrameElapsed = SystemClock.elapsedRealtime()
            publish(status = "Measuring sensor noise floor")
        }
    }

    private fun startLight() {
        val device = engine.device() ?: return
        calibrating = false
        lightSince = Long.MAX_VALUE
        lightTag = ++requestCounter
        if (engine.setRepeating(requests.build(device, engine.targets, settings, plan.subExposureNs, tag = lightTag))) {
            streaming = true
            lastFrameElapsed = SystemClock.elapsedRealtime()
            publish(status = "Streaming ${formatSec(plan.subExposureNs / 1e9)} sub-frames · ISO ${settings.iso}")
        }
    }

    override fun onCameraError(message: String) {
        streaming = false
        calibrating = false
        SessionHub.addError(message)
        when (phase) {
            Phase.SHOOTING -> {
                abandonStack("camera error: $message")
                reopenAttempts++
                if (reopenAttempts > MAX_REOPEN_ATTEMPTS) {
                    callbacks.onAlert("Camera keeps failing", "$message. Session paused; tap Resume to retry.")
                    pause(PauseReason.CAMERA)
                } else {
                    val delay = REOPEN_BACKOFF_MS[(reopenAttempts - 1).coerceAtMost(REOPEN_BACKOFF_MS.lastIndex)]
                    publish(status = "Camera lost: reopening in ${delay / 1000} s (attempt $reopenAttempts/$MAX_REOPEN_ATTEMPTS)")
                    handler.postDelayed({ if (phase == Phase.SHOOTING && !engine.isReady) openCamera() }, delay)
                }
            }
            Phase.PREVIEW -> {
                publish(status = "Camera unavailable: $message")
                handler.postDelayed({ if (phase == Phase.PREVIEW && !engine.isReady) openCamera() }, 3000)
            }
            else -> publish(status = "Camera closed")
        }
    }

    // ------------------------------------------------------------------ frames

    override fun onFrameStarted(request: CaptureRequest, timestampNs: Long, frameNumber: Long) {
        // Callback thread: record the tag immediately, then let the pipeline thread act on it.
        val tag = request.tag as? Int ?: return
        tagByTs[timestampNs] = tag
        tagOrder.addLast(timestampNs)
        while (tagOrder.size > 256) tagByTs.remove(tagOrder.removeFirst())
        handler.post {
            tsByFrame[frameNumber] = timestampNs
            if (!calibrating && tag == lightTag && timestampNs < lightSince) lightSince = timestampNs
            assignFrame(tag, timestampNs)
            if (DIAG) Log.d(TAG, "started ts=${timestampNs / 1_000_000} frame=$frameNumber tag=$tag early=${earlyYuv.size}/${earlyRaw.size}")
            earlyYuv.remove(timestampNs)?.let(::processYuv)
            earlyRaw.remove(timestampNs)?.let(::processRaw)
        }
    }

    /** Decides once per frame (whichever of its images or callback comes first) whether it joins a photo. */
    private fun assignFrame(tag: Int, timestampNs: Long) {
        if (decided.containsKey(timestampNs)) return
        decided[timestampNs] = true
        if (phase != Phase.SHOOTING || tag != lightTag || stopReason != null) return
        val now = SystemClock.elapsedRealtime()
        val s = stack
        if (s == null) {
            if (now >= nextStackAt) {
                // Stay on the ideal grid while the actual start is within a frame of it, so rounding to
                // sub-frame boundaries averages out instead of accumulating drift over the night.
                val anchor = if (scheduledAt > 0 && now - scheduledAt <= plan.subExposureNs / 1_000_000 + 500) scheduledAt else now
                stack = Stack(System.currentTimeMillis(), now, plan.frames, anchor).also { it.assigned += timestampNs }
                stacker.begin(settings.stackMode)
                SessionHub.update { it.copy(stackProgress = 0, stackFrames = plan.frames, nextPhotoAtElapsed = 0) }
            }
        } else if (s.assigned.size < s.frames) {
            s.assigned += timestampNs
        }
    }

    override fun onFrameResult(request: CaptureRequest, result: TotalCaptureResult) {
        handler.post { handleResult(request, result) }
    }

    private fun handleResult(request: CaptureRequest, result: TotalCaptureResult) {
        val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
        resultByTs[ts] = result
        stack?.let { if (ts in it.assigned) maybeFinish(it) }
        val now = SystemClock.elapsedRealtime()
        if (request.tag == lightTag && now - lastReportElapsed > 1_000) {
            lastReportElapsed = now
            val e = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            val f = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
            val awb = result.get(CaptureResult.CONTROL_AWB_MODE)
            SessionHub.update {
                it.copy(
                    sensorReport = "Camera reports: ${e?.let { v -> formatSec(v / 1e9) } ?: "?"} · ISO ${iso ?: "?"} · " +
                        "focus ${f?.let { v -> "%.3f D".format(v) } ?: "?"} · AE off · AWB ${if (awb == 0) "manual" else "auto"} · flash off",
                )
            }
        }
    }

    override fun onFrameFailed(request: CaptureRequest, frameNumber: Long, reason: String) {
        if (reason == "flushed") return
        handler.post { handleFailure(frameNumber, reason) }
    }

    private fun handleFailure(frameNumber: Long, reason: String) {
        val ts = tsByFrame[frameNumber]
        record = record?.let { it.copy(framesFailed = it.framesFailed + 1) }
        val s = stack
        if (s != null && ts != null && ts in s.assigned) abandonStack("sub-frame $reason")
    }

    override fun onYuv(image: Image) {
        if (DIAG) Log.d(TAG, "yuv ts=${image.timestamp / 1_000_000} known=${tagByTs.containsKey(image.timestamp)}")
        val tag = tagOf(image.timestamp)
        if (tag != null) {
            assignFrame(tag, image.timestamp)
            processYuv(image)
        } else {
            hold(earlyYuv, image)
        }
    }

    override fun onRaw(image: Image) {
        if (DIAG) Log.d(TAG, "raw ts=${image.timestamp / 1_000_000} known=${tagByTs.containsKey(image.timestamp)}")
        val tag = tagOf(image.timestamp)
        if (tag != null) {
            assignFrame(tag, image.timestamp)
            processRaw(image)
        } else {
            hold(earlyRaw, image)
        }
    }

    private fun tagOf(ts: Long): Int? = tagByTs[ts] ?: if (ts >= lightSince) lightTag else null

    private fun hold(map: LinkedHashMap<Long, Image>, image: Image) {
        earlyImages++
        map[image.timestamp] = image
        // Bounded: the ImageReaders have a small fixed buffer pool.
        while (map.size > 3) {
            val eldest = map.entries.first()
            map.remove(eldest.key)
            eldest.value.close()
            Log.w(TAG, "Discarded a frame that could not be classified (capture-start callback still pending)")
        }
    }

    private fun processYuv(image: Image) {
        try {
            val ts = image.timestamp
            val now = SystemClock.elapsedRealtime()
            lastFrameElapsed = now
            val tag = tagOf(ts)
            if (calibrating && tag == darkTag) {
                // The first dark frame can still carry the previous request's light; use the second.
                darkSamples++
                if (darkSamples >= 2) {
                    bias = stacker.measureBias(image)
                    Log.i(TAG, "Noise floor at ISO ${settings.iso}: $bias")
                    startLight()
                }
                return
            }
            val s = stack
            if (s != null && ts in s.assigned) {
                stacker.addYuv(image)
                s.yuv++
                SessionHub.update { it.copy(stackProgress = s.yuv, stackFrames = s.frames) }
                maybeFinish(s)
            }
            if (previewWanted && tag == lightTag && now - lastPreviewElapsed >= PREVIEW_INTERVAL_MS) {
                lastPreviewElapsed = now
                SessionHub.preview.value = stacker.previewFrom(
                    image, plan.frames, settings.outputEv, settings.stackMode, caps.sensorOrientation, focusCheck, bias,
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "YUV frame", e)
            abandonStack("frame processing failed: ${e.message}")
        } finally {
            image.close()
        }
    }

    private fun processRaw(image: Image) {
        try {
            val s = stack
            if (s != null && engine.rawEnabled && image.timestamp in s.assigned) {
                stacker.addRaw(image)
                s.raw++
                maybeFinish(s)
            }
        } catch (e: Exception) {
            Log.e(TAG, "RAW frame", e)
            abandonStack("RAW processing failed: ${e.message}")
        } finally {
            image.close()
        }
    }

    private fun maybeFinish(s: Stack) {
        if (stack !== s) return
        if (s.yuv < s.frames || (engine.rawEnabled && s.raw < s.frames)) return
        if (s.imagesDoneAt == 0L) s.imagesDoneAt = SystemClock.elapsedRealtime()
        // Wait for the last sub-frame's metadata (it can trail the image); the ticker gives up after 2 s.
        if (resultByTs[s.assigned.last()] == null && SystemClock.elapsedRealtime() - s.imagesDoneAt < 2_000) return
        finishStack(s)
    }

    /** Drops the photo being exposed. [failure] non-null counts it as a failed capture. */
    private fun abandonStack(failure: String?) {
        val s = stack ?: return
        stack = null
        nextStackAt = 0
        scheduledAt = 0
        SessionHub.update { it.copy(stackProgress = 0) }
        if (failure != null) {
            val r = record ?: return
            record = r.copy(photosFailed = r.photosFailed + 1)
            repo.appendCapture(
                record!!,
                CaptureLog(0, "", false, s.startWallMs, s.yuv, plan.subExposureNs, null, null, null, bias.y, 0, 0, failure),
            )
            repo.save(record!!)
            SessionHub.addError("Photo discarded: $failure")
            publish()
        }
    }

    private fun finishStack(s: Stack) {
        stack = null
        // Photos can only start on a sub-frame boundary; aim for the boundary nearest the interval.
        scheduledAt = s.scheduledStart + (settings.intervalSec * 1000).toLong()
        nextStackAt = scheduledAt - plan.subExposureNs / 2_000_000
        val r = record ?: return
        val index = r.nextIndex
        record = r.copy(nextIndex = index + 1)
        val baseName = "IMG_%06d".format(index)

        val size = caps.yuvSize
        val nv21 = takeNv21(size) ?: run {
            abandonStackCounted("writer backlog: previous photos still saving", s)
            return
        }
        stacker.finishNv21(nv21, bias, settings.outputEv)
        val raw = if (engine.rawEnabled) takeRaw()?.also { stacker.finishRaw(it) } else null
        val thumb = stacker.thumbnailFrom(nv21, caps.sensorOrientation)
        val result = s.assigned.toList().asReversed().firstNotNullOfOrNull { resultByTs[it] }

        val resultExposure = result?.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        val resultIso = result?.get(CaptureResult.SENSOR_SENSITIVITY)
        val resultFocus = result?.get(CaptureResult.LENS_FOCUS_DISTANCE)
        val mismatch = buildList {
            if (resultExposure != null && abs(resultExposure - plan.subExposureNs) > plan.subExposureNs * 0.05) {
                add("sensor reported ${formatSec(resultExposure / 1e9)} sub-exposure")
            }
            if (resultIso != null && abs(resultIso - settings.iso) > settings.iso * 0.05) add("sensor reported ISO $resultIso")
        }
        val description = buildString {
            append("Geminid Meteor Hunter: ").append(plan.describe(settings.stackMode))
            append(", ISO ").append(settings.iso)
            append(", focus ").append(if (settings.focusDiopters == 0f) "infinity" else "%.2f D".format(settings.focusDiopters))
            append(", WB ").append(if (settings.wbMode == WbMode.KELVIN && requests.kelvinSupported) "${settings.kelvin} K" else "auto")
            if (settings.outputEv != 0f) append(", output %+.1f EV".format(settings.outputEv))
        }
        val meta = PhotoMeta(
            takenAtMs = s.startWallMs,
            totalExposureSec = plan.totalNs / 1e9,
            frames = plan.frames,
            subExposureSec = plan.subExposureNs / 1e9,
            iso = settings.iso,
            focusDiopters = if (caps.manualFocus) settings.focusDiopters else null,
            description = description,
            outputEv = settings.outputEv,
            manualWb = settings.wbMode == WbMode.KELVIN && requests.kelvinSupported,
            sensorOrientation = caps.sensorOrientation,
            aperture = caps.aperture,
            focalLengthMm = caps.focalLengthMm,
        )
        SessionHub.update {
            it.copy(
                lastThumb = thumb,
                stackProgress = 0,
                nextPhotoAtElapsed = nextStackAt,
                lastResultLine = "Last: ${resultExposure?.let { e -> formatSec(e / 1e9) } ?: "?"} × ${plan.frames}, " +
                    "ISO ${resultIso ?: "?"}, focus ${resultFocus?.let { f -> "%.2f D".format(f) } ?: "?"}",
            )
        }
        val rawNote = (if (settings.stackMode == StackMode.MAX) "per-pixel maximum" else "per-pixel mean") +
            " of ${s.raw} sub-frames of ${formatSec(plan.subExposureNs / 1e9)}"
        pendingWrites++
        val folder = r.folderDate
        val biasNow = bias
        writerExecutor.execute {
            val t0 = SystemClock.elapsedRealtime()
            var jpeg: SavedFile? = null
            var error: String? = null
            var dngNote = ""
            try {
                jpeg = writer.writeJpeg(nv21, size, "$baseName.jpg", folder, meta)
                if (raw != null) {
                    if (result != null) {
                        val dng = writer.writeDng(chars, result, raw, caps.rawSize!!, "$baseName.dng", folder, meta, rawNote)
                        dngNote = "; dng ${dng.displayName} ${dng.bytes} B"
                    } else {
                        dngNote = "; dng skipped (no capture metadata)"
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "save $baseName", e)
                error = e.message ?: e.toString()
            } finally {
                nv21Pool.offer(nv21)
                if (raw != null) rawPool.offer(raw)
            }
            val saveMs = SystemClock.elapsedRealtime() - t0
            handler.post {
                onPhotoWritten(index, baseName, jpeg, error, s, resultExposure, resultIso, resultFocus, biasNow, saveMs, mismatch, dngNote)
            }
        }
        checkPlannedEnd()
        publish()
    }

    private fun abandonStackCounted(reason: String, s: Stack) {
        stack = s
        abandonStack(reason)
    }

    private fun onPhotoWritten(
        index: Int,
        baseName: String,
        saved: SavedFile?,
        error: String?,
        s: Stack,
        resultExposure: Long?,
        resultIso: Int?,
        resultFocus: Float?,
        biasUsed: FrameStacker.Bias,
        saveMs: Long,
        mismatch: List<String>,
        dngNote: String,
    ) {
        pendingWrites--
        val r = record ?: return
        record = if (saved != null) {
            reopenAttempts = 0
            r.copy(
                photosOk = r.photosOk + 1,
                bytesWritten = r.bytesWritten + saved.bytes,
                lastPhotoAtMs = s.startWallMs,
                lastPhotoName = saved.displayName,
                lastPhotoUri = saved.uri.toString(),
            )
        } else {
            r.copy(photosFailed = r.photosFailed + 1)
        }
        val note = (if (error != null) "save failed: $error" else "") +
            (if (mismatch.isNotEmpty()) " mismatch: " + mismatch.joinToString("; ") else "") + dngNote
        repo.appendCapture(
            record!!,
            CaptureLog(
                index, saved?.displayName ?: "$baseName.jpg", saved != null, s.startWallMs, s.frames, plan.subExposureNs,
                resultExposure, resultIso, resultFocus, biasUsed.y, saveMs, saved?.bytes ?: 0, "bias $biasUsed $note".trim(),
            ),
        )
        repo.save(record!!)
        if (error != null) SessionHub.addError("$baseName not saved: $error")
        if (mismatch.isNotEmpty()) SessionHub.addError("$baseName: ${mismatch.joinToString("; ")}")
        Log.i(TAG, "$baseName ${if (saved != null) "saved" else "FAILED"} in ${saveMs}ms (early images so far: $earlyImages) ${note.trim()}")
        SessionHub.update {
            it.copy(
                lastPhotoUri = saved?.uri ?: it.lastPhotoUri,
                lastPhotoName = saved?.displayName ?: it.lastPhotoName,
            )
        }
        publish()
        if (stopReason != null && pendingWrites == 0) finishSession()
    }

    private fun checkPlannedEnd() {
        val r = record ?: return
        val reasons = buildList {
            if (settings.maxPhotos > 0 && r.photosOk + pendingWrites >= settings.maxPhotos) add("Photo limit reached")
            if (settings.durationMin > 0 && System.currentTimeMillis() - r.startedAtMs >= settings.durationMin * 60_000L) {
                add("Planned duration reached")
            }
        }
        if (reasons.isNotEmpty()) requestStop(reasons.first())
    }

    private fun requestStop(reason: String) {
        if (phase != Phase.SHOOTING && phase != Phase.PAUSED) return
        if (stopReason != null) return
        stopReason = reason
        abandonStack(null)
        stopStreaming()
        Log.i(TAG, "Stopping: $reason (pending writes $pendingWrites)")
        publish(status = "Finishing: saving last photo")
        if (pendingWrites == 0) finishSession()
    }

    private fun finishSession() {
        val reason = stopReason ?: "Stopped"
        accumulateActive()
        val r = record?.copy(status = SessionStatus.FINISHED, endedAtMs = System.currentTimeMillis(), endReason = reason)
        if (r != null) repo.save(r)
        record = r
        stopReason = null
        phase = if (previewWanted) Phase.PREVIEW else Phase.IDLE
        if (phase == Phase.PREVIEW) {
            if (engine.isReady) startLight() else openCamera()
        } else {
            closeCamera()
        }
        SessionHub.update {
            it.copy(
                pauseReason = null,
                summary = r?.let { rec -> SessionSummary(rec, plan.describe(settings.stackMode)) },
                nextPhotoAtElapsed = 0,
                stackProgress = 0,
            )
        }
        publish(status = if (phase == Phase.PREVIEW) null else "Camera closed")
        if (r != null) callbacks.onSessionFinished(r)
    }

    private fun accumulateActive() {
        if (phase != Phase.SHOOTING) return
        val now = SystemClock.elapsedRealtime()
        record = record?.let { it.copy(activeMs = it.activeMs + (now - activeSince)) }
        activeSince = now
    }

    // ------------------------------------------------------------------ buffers

    private fun takeNv21(size: Size): ByteArray? {
        nv21Pool.poll()?.let { return it }
        if (nv21Allocated < 2) {
            nv21Allocated++
            return ByteArray(size.width * size.height * 3 / 2)
        }
        return nv21Pool.poll(10, TimeUnit.SECONDS)
    }

    private fun takeRaw(): ByteBuffer? {
        rawPool.poll()?.let { return it }
        if (!rawAllocated) {
            rawAllocated = true
            val s = caps.rawSize ?: return null
            return ByteBuffer.allocateDirect(s.width * s.height * 2)
        }
        return rawPool.poll(20, TimeUnit.SECONDS)
    }

    // ------------------------------------------------------------------ housekeeping

    private val ticker = object : Runnable {
        private var tick = 0
        override fun run() {
            tick++
            val now = SystemClock.elapsedRealtime()
            if (tick % 5 == 1) checkStorage()
            if (phase == Phase.SHOOTING) {
                checkPlannedEnd()
                // Watchdog: a healthy stream delivers a frame every sub-exposure.
                val limit = max(8_000L, 4 * plan.subExposureNs / 1_000_000 + 5_000)
                if (streaming && now - lastFrameElapsed > limit) {
                    Log.w(TAG, "No frames for ${now - lastFrameElapsed} ms: restarting camera")
                    closeCamera()
                    onCameraError("No frames for ${(now - lastFrameElapsed) / 1000} s (camera stalled)")
                }
                if (stack == null) SessionHub.update { it.copy(nextPhotoAtElapsed = nextStackAt) }
                // A photo whose sub-frames stop arriving must not stall the session.
                stack?.let { st -> if (st.imagesDoneAt > 0) maybeFinish(st) }
                stack?.let { st ->
                    val budget = st.frames * plan.subExposureNs / 1_000_000 + 10_000
                    if (now - st.startElapsed > budget) abandonStack("sub-frames missing (${st.yuv}/${st.frames} after ${(now - st.startElapsed) / 1000} s)")
                }
            }
            handler.postDelayed(this, 1000)
        }
    }

    private fun checkStorage() {
        val free = runCatching { PhotoWriter.freeBytes() }.getOrDefault(Long.MAX_VALUE)
        SessionHub.update { it.copy(device = it.device.copy(freeBytes = free)) }
        if (phase != Phase.SHOOTING && phase != Phase.PAUSED) return
        if (free < STORAGE_CRITICAL) {
            callbacks.onAlert("Storage full", "Less than ${STORAGE_CRITICAL shr 20} MB free. Session stopped; all photos are kept.")
            requestStop("Storage almost full")
        } else if (free < STORAGE_WARN && !storageWarned) {
            storageWarned = true
            callbacks.onAlert("Storage running low", "${free shr 20} MB free. The session stops at ${STORAGE_CRITICAL shr 20} MB.")
        }
    }

    private fun publish(status: String? = null, pauseReason: PauseReason? = null) {
        val warnings = buildList {
            if (settings.intervalSec < plan.totalNs / 1e9) {
                add("Interval is shorter than the exposure: photos will be taken back to back")
            }
            if (settings.wbMode == WbMode.KELVIN && !requests.kelvinSupported) add("Kelvin white balance unavailable: using auto")
        }
        SessionHub.update {
            it.copy(
                phase = phase,
                pauseReason = if (phase == Phase.PAUSED) (pauseReason ?: it.pauseReason) else null,
                cameraStatus = status ?: it.cameraStatus,
                settings = settings,
                planDescription = plan.describe(settings.stackMode),
                record = record,
                warnings = warnings,
            )
        }
        callbacks.onStatusChanged()
    }

    init {
        // Declared last: the ticker must be initialised before it is posted.
        handler.post(ticker)
    }

    private class BoundedMap<K, V>(private val max: Int) : LinkedHashMap<K, V>(max, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?) = size > max
    }

    companion object {
        const val TAG = "GMH-Session"
        private val DIAG = Log.isLoggable("GMH-Diag", Log.DEBUG)
        private const val MAX_REOPEN_ATTEMPTS = 5
        private val REOPEN_BACKOFF_MS = longArrayOf(2_000, 5_000, 10_000, 20_000, 30_000)
        private const val PREVIEW_INTERVAL_MS = 600L
        const val STORAGE_WARN = 2L shl 30
        const val STORAGE_CRITICAL = 500L shl 20
    }
}
