package com.geminid.hunter.session

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class SessionStatus { ACTIVE, PAUSED, FINISHED }

/** Persistent record of one shooting session: enough to recover after the app is killed. */
data class SessionRecord(
    val id: String,
    val startedAtMs: Long,
    val folderDate: String,
    val settings: ShootSettings,
    val status: SessionStatus = SessionStatus.ACTIVE,
    val nextIndex: Int = 1,
    val photosOk: Int = 0,
    val photosFailed: Int = 0,
    val framesFailed: Int = 0,
    val bytesWritten: Long = 0,
    val lastPhotoAtMs: Long = 0,
    val lastPhotoName: String? = null,
    val lastPhotoUri: String? = null,
    val updatedAtMs: Long = System.currentTimeMillis(),
    val endedAtMs: Long = 0,
    val endReason: String? = null,
    /** Time spent actually shooting (excludes pauses), across resumes. */
    val activeMs: Long = 0,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("startedAtMs", startedAtMs)
        .put("folderDate", folderDate)
        .put("settings", settings.toJson())
        .put("status", status.name)
        .put("nextIndex", nextIndex)
        .put("photosOk", photosOk)
        .put("photosFailed", photosFailed)
        .put("framesFailed", framesFailed)
        .put("bytesWritten", bytesWritten)
        .put("lastPhotoAtMs", lastPhotoAtMs)
        .put("lastPhotoName", lastPhotoName)
        .put("lastPhotoUri", lastPhotoUri)
        .put("updatedAtMs", updatedAtMs)
        .put("endedAtMs", endedAtMs)
        .put("endReason", endReason)
        .put("activeMs", activeMs)

    companion object {
        fun fromJson(o: JSONObject) = SessionRecord(
            id = o.getString("id"),
            startedAtMs = o.getLong("startedAtMs"),
            folderDate = o.getString("folderDate"),
            settings = ShootSettings.fromJson(o.getJSONObject("settings")),
            status = runCatching { SessionStatus.valueOf(o.getString("status")) }.getOrDefault(SessionStatus.FINISHED),
            nextIndex = o.optInt("nextIndex", 1),
            photosOk = o.optInt("photosOk"),
            photosFailed = o.optInt("photosFailed"),
            framesFailed = o.optInt("framesFailed"),
            bytesWritten = o.optLong("bytesWritten"),
            lastPhotoAtMs = o.optLong("lastPhotoAtMs"),
            lastPhotoName = o.optString("lastPhotoName").takeIf { it.isNotEmpty() && it != "null" },
            lastPhotoUri = o.optString("lastPhotoUri").takeIf { it.isNotEmpty() && it != "null" },
            updatedAtMs = o.optLong("updatedAtMs"),
            endedAtMs = o.optLong("endedAtMs"),
            endReason = o.optString("endReason").takeIf { it.isNotEmpty() && it != "null" },
            activeMs = o.optLong("activeMs"),
        )
    }
}

/**
 * Stores sessions under files/sessions/<id>/ as session.json (rewritten atomically) and
 * captures.csv (append-only log of every photo and failure).
 */
class SessionRepository(context: Context) {
    private val root = File(context.filesDir, "sessions").apply { mkdirs() }
    private val currentPointer = File(root, "current.txt")

    fun newRecord(settings: ShootSettings): SessionRecord {
        val now = System.currentTimeMillis()
        val id = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(now))
        return SessionRecord(
            id = id,
            startedAtMs = now,
            folderDate = observingNight(now),
            settings = settings,
        )
    }

    fun save(record: SessionRecord) {
        val dir = File(root, record.id).apply { mkdirs() }
        val tmp = File(dir, "session.json.tmp")
        tmp.writeText(record.copy(updatedAtMs = System.currentTimeMillis()).toJson().toString(2))
        if (!tmp.renameTo(File(dir, "session.json"))) {
            File(dir, "session.json").writeText(tmp.readText())
            tmp.delete()
        }
        currentPointer.writeText(record.id)
    }

    fun current(): SessionRecord? {
        val id = currentPointer.takeIf { it.exists() }?.readText()?.trim() ?: return null
        val f = File(File(root, id), "session.json")
        return runCatching { SessionRecord.fromJson(JSONObject(f.readText())) }.getOrNull()
    }

    fun appendCapture(record: SessionRecord, line: CaptureLog) {
        val f = File(File(root, record.id).apply { mkdirs() }, "captures.csv")
        if (!f.exists()) f.writeText(CaptureLog.HEADER + "\n")
        f.appendText(line.toCsv() + "\n")
    }

    fun capturesFile(record: SessionRecord) = File(File(root, record.id), "captures.csv")

    companion object {
        /**
         * Photos taken after midnight belong to the previous evening's night, so one night's
         * session stays in one folder. Before noon counts as the previous date.
         */
        fun observingNight(ms: Long): String {
            val cal = java.util.Calendar.getInstance().apply { timeInMillis = ms }
            if (cal.get(java.util.Calendar.HOUR_OF_DAY) < 12) cal.add(java.util.Calendar.DAY_OF_MONTH, -1)
            return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
        }
    }
}

data class CaptureLog(
    val index: Int,
    val name: String,
    val ok: Boolean,
    val wallTime: Long,
    val frames: Int,
    val subExposureNs: Long,
    val resultExposureNs: Long?,
    val resultIso: Int?,
    val resultFocus: Float?,
    val bias: Double,
    val saveMs: Long,
    val bytes: Long,
    val note: String,
) {
    fun toCsv(): String {
        val ts = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(Date(wallTime))
        return listOf(
            index, name, if (ok) "ok" else "failed", ts, frames, subExposureNs,
            resultExposureNs ?: "", resultIso ?: "", resultFocus ?: "", "%.3f".format(bias), saveMs, bytes,
            "\"" + note.replace("\"", "'") + "\"",
        ).joinToString(",")
    }

    companion object {
        const val HEADER = "index,file,status,time,frames,sub_exposure_ns,result_exposure_ns,result_iso,result_focus_diopters,bias,save_ms,bytes,note"
    }
}
