package com.geminid.hunter.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.util.Log
import android.view.Surface
import java.util.concurrent.Executor

/**
 * Owns the CameraDevice, the capture session and the ImageReaders.
 *
 * Every callback (device state, capture progress, images) is delivered on one handler thread,
 * so the listener never has to synchronise. The camera runs one repeating request at a time;
 * there are never overlapping capture requests.
 */
class CameraEngine(
    context: Context,
    private val caps: CameraCapabilities,
    private val handler: Handler,
    /** Capture-progress callbacks: kept on their own light thread so heavy frame work never delays them. */
    private val callbackHandler: Handler,
    private val listener: Listener,
) {
    interface Listener {
        fun onCameraReady()
        fun onCameraError(message: String)
        /** Called on the callback thread. */
        fun onFrameStarted(request: CaptureRequest, timestampNs: Long, frameNumber: Long)

        /** Called on the callback thread. */
        fun onFrameResult(request: CaptureRequest, result: TotalCaptureResult)

        /** Called on the callback thread. */
        fun onFrameFailed(request: CaptureRequest, frameNumber: Long, reason: String)

        /** The listener owns the image and must close it. */
        fun onYuv(image: Image)

        /** The listener owns the image and must close it. */
        fun onRaw(image: Image)
    }

    private val manager = context.getSystemService(CameraManager::class.java)
    private val executor = Executor { handler.post(it) }

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var yuvReader: ImageReader? = null
    private var rawReader: ImageReader? = null

    /** Incremented on every open/close so callbacks from an old camera instance are ignored. */
    private var generation = 0

    var rawEnabled = false
        private set

    val isReady: Boolean get() = session != null

    val targets: List<Surface>
        get() = listOfNotNull(yuvReader?.surface, rawReader?.surface)

    @SuppressLint("MissingPermission")
    fun open(withRaw: Boolean) {
        close()
        val gen = ++generation
        rawEnabled = withRaw && caps.rawSize != null
        yuvReader = ImageReader.newInstance(caps.yuvSize.width, caps.yuvSize.height, ImageFormat.YUV_420_888, 6).apply {
            setOnImageAvailableListener({ r -> drain(r, gen) { listener.onYuv(it) } }, handler)
        }
        rawReader = if (rawEnabled) {
            ImageReader.newInstance(caps.rawSize!!.width, caps.rawSize.height, ImageFormat.RAW_SENSOR, 5).apply {
                setOnImageAvailableListener({ r -> drain(r, gen) { listener.onRaw(it) } }, handler)
            }
        } else {
            null
        }
        try {
            manager.openCamera(caps.cameraId, executor, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (gen != generation) {
                        camera.close()
                        return
                    }
                    device = camera
                    createSession(camera, gen)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (gen == generation) fail("Camera disconnected (another app or the system took it)")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (gen == generation) fail("Camera error ${deviceError(error)}")
                }
            })
        } catch (e: CameraAccessException) {
            fail("Cannot open camera: ${e.message}")
        } catch (e: SecurityException) {
            fail("Camera permission missing")
        } catch (e: IllegalArgumentException) {
            fail("Cannot open camera: ${e.message}")
        }
    }

    private fun createSession(camera: CameraDevice, gen: Int) {
        val outputs = targets.map { OutputConfiguration(it) }
        val config = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            outputs,
            executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (gen != generation) {
                        s.close()
                        return
                    }
                    session = s
                    listener.onCameraReady()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (gen == generation) fail("Camera rejected the stream configuration")
                }
            },
        )
        try {
            camera.createCaptureSession(config)
        } catch (e: Exception) {
            fail("Cannot configure camera: ${e.message}")
        }
    }

    /** Replaces the repeating request. Returns false if the camera isn't ready. */
    fun setRepeating(request: CaptureRequest): Boolean {
        val s = session ?: return false
        return try {
            s.setRepeatingRequest(request, callback, callbackHandler)
            true
        } catch (e: Exception) {
            fail("Cannot start capture: ${e.message}")
            false
        }
    }

    fun stopRepeating() {
        try {
            session?.stopRepeating()
        } catch (e: Exception) {
            Log.w(TAG, "stopRepeating", e)
        }
    }

    fun device(): CameraDevice? = device

    fun close() {
        generation++
        try {
            session?.close()
        } catch (e: Exception) {
            Log.w(TAG, "session close", e)
        }
        session = null
        device?.close()
        device = null
        yuvReader?.close()
        yuvReader = null
        rawReader?.close()
        rawReader = null
    }

    private fun fail(message: String) {
        Log.e(TAG, message)
        close()
        listener.onCameraError(message)
    }

    private inline fun drain(reader: ImageReader, gen: Int, deliver: (Image) -> Unit) {
        while (true) {
            val image = try {
                reader.acquireNextImage()
            } catch (e: IllegalStateException) {
                null
            } ?: return
            if (gen != generation) {
                image.close()
                continue
            }
            deliver(image)
        }
    }

    private val callback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureStarted(s: CameraCaptureSession, request: CaptureRequest, timestamp: Long, frameNumber: Long) {
            listener.onFrameStarted(request, timestamp, frameNumber)
        }

        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            listener.onFrameResult(request, result)
        }

        override fun onCaptureFailed(s: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
            val reason = if (failure.reason == CaptureFailure.REASON_FLUSHED) "flushed" else "error"
            listener.onFrameFailed(request, failure.frameNumber, reason)
        }

        override fun onCaptureBufferLost(s: CameraCaptureSession, request: CaptureRequest, target: Surface, frameNumber: Long) {
            listener.onFrameFailed(request, frameNumber, "buffer lost")
        }
    }

    private fun deviceError(error: Int) = when (error) {
        CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "in use"
        CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "max cameras in use"
        CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "disabled by policy"
        CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "device fault"
        CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "camera service fault"
        else -> error.toString()
    }

    companion object {
        const val TAG = "GMH-Camera"
    }
}
