package com.geminid.hunter.session

import android.graphics.Bitmap
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

enum class Phase { IDLE, PREVIEW, SHOOTING, PAUSED }

enum class PauseReason(val label: String) {
    USER("Paused"),
    THERMAL("Paused: phone too hot"),
    CAMERA("Paused: camera keeps failing"),
    STORAGE("Paused: storage almost full"),
}

data class DeviceStatus(
    val batteryPct: Int = -1,
    val charging: Boolean = false,
    val batteryTempC: Float = 0f,
    /** PowerManager.THERMAL_STATUS_* */
    val thermalStatus: Int = 0,
    val freeBytes: Long = 0,
)

data class SessionSummary(
    val record: SessionRecord,
    val planDescription: String,
)

data class UiState(
    val phase: Phase = Phase.IDLE,
    val pauseReason: PauseReason? = null,
    val cameraStatus: String = "Camera closed",
    val settings: ShootSettings = ShootSettings(),
    val planDescription: String = "",
    val record: SessionRecord? = null,
    /** Frames collected for the photo currently being exposed. */
    val stackProgress: Int = 0,
    val stackFrames: Int = 0,
    /** Elapsed-realtime when the next photo starts; 0 if none scheduled. */
    val nextPhotoAtElapsed: Long = 0,
    /** Elapsed-realtime of the session (re)start, for the session clock. */
    val sessionStartElapsed: Long = 0,
    val lastPhotoUri: Uri? = null,
    val lastPhotoName: String? = null,
    val lastThumb: Bitmap? = null,
    val lastResultLine: String = "",
    /** What the camera reports it is actually doing (from capture metadata), refreshed live. */
    val sensorReport: String = "",
    val device: DeviceStatus = DeviceStatus(),
    val warnings: List<String> = emptyList(),
    val summary: SessionSummary? = null,
    val recovery: SessionRecord? = null,
    val exportStatus: String? = null,
    val errors: List<String> = emptyList(),
)

/** Process-wide state shared by the service and the UI. */
object SessionHub {
    val state = MutableStateFlow(UiState())
    val preview = MutableStateFlow<Bitmap?>(null)

    fun update(f: (UiState) -> UiState) = state.update(f)

    fun addError(msg: String) = update {
        val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        it.copy(errors = (listOf("$stamp  $msg") + it.errors).take(20))
    }
}
