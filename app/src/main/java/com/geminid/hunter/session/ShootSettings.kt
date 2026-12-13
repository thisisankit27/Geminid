package com.geminid.hunter.session

import com.geminid.hunter.camera.CameraCapabilities
import org.json.JSONObject
import kotlin.math.ceil
import kotlin.math.roundToLong

enum class StackMode(val label: String, val description: String) {
    SUM("Sum", "Adds sub-frames: same brightness as one long exposure"),
    MAX("Lighten", "Keeps the brightest value per pixel: meteor trails stay crisp, sky noise doesn't build up"),
    MEAN("Average", "Averages sub-frames: brightness of one sub-frame, much less noise"),
}

enum class WbMode { AUTO, KELVIN }

/** Everything the user configures for a session. Serialised to session.json for recovery. */
data class ShootSettings(
    /** Effective exposure per photo (one frame, or the sum of a stack of sub-frames). */
    val exposureSec: Double = 10.0,
    val iso: Int = 800,
    /** 0 = infinity. */
    val focusDiopters: Float = 0f,
    val wbMode: WbMode = WbMode.AUTO,
    val kelvin: Int = 4000,
    val stackMode: StackMode = StackMode.SUM,
    /** Digital output gain applied to the finished photo, in EV. */
    val outputEv: Float = 0f,
    /** Start-to-start time between photos. */
    val intervalSec: Double = 12.0,
    /** 0 = until stopped. */
    val durationMin: Int = 360,
    /** 0 = unlimited. */
    val maxPhotos: Int = 0,
    val saveDng: Boolean = false,
    val presetName: String = "Default",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("exposureSec", exposureSec)
        .put("iso", iso)
        .put("focusDiopters", focusDiopters.toDouble())
        .put("wbMode", wbMode.name)
        .put("kelvin", kelvin)
        .put("stackMode", stackMode.name)
        .put("outputEv", outputEv.toDouble())
        .put("intervalSec", intervalSec)
        .put("durationMin", durationMin)
        .put("maxPhotos", maxPhotos)
        .put("saveDng", saveDng)
        .put("presetName", presetName)

    companion object {
        fun fromJson(o: JSONObject) = ShootSettings(
            exposureSec = o.optDouble("exposureSec", 10.0),
            iso = o.optInt("iso", 800),
            focusDiopters = o.optDouble("focusDiopters", 0.0).toFloat(),
            wbMode = runCatching { WbMode.valueOf(o.optString("wbMode")) }.getOrDefault(WbMode.AUTO),
            kelvin = o.optInt("kelvin", 4000),
            stackMode = runCatching { StackMode.valueOf(o.optString("stackMode")) }.getOrDefault(StackMode.SUM),
            outputEv = o.optDouble("outputEv", 0.0).toFloat(),
            intervalSec = o.optDouble("intervalSec", 12.0),
            durationMin = o.optInt("durationMin", 360),
            maxPhotos = o.optInt("maxPhotos", 0),
            saveDng = o.optBoolean("saveDng", false),
            presetName = o.optString("presetName", "Custom"),
        )
    }
}

/** How an effective exposure is produced on this sensor. */
data class ExposurePlan(val frames: Int, val subExposureNs: Long) {
    val totalNs: Long get() = frames * subExposureNs
    val stacked: Boolean get() = frames > 1

    fun describe(mode: StackMode): String =
        if (!stacked) "Single ${formatSec(subExposureNs / 1e9)} exposure"
        else "$frames × ${formatSec(subExposureNs / 1e9)} stacked (${mode.label.lowercase()}) = ${formatSec(totalNs / 1e9)}"

    companion object {
        fun of(exposureSec: Double, caps: CameraCapabilities): ExposurePlan {
            val target = (exposureSec * 1e9).roundToLong().coerceAtLeast(caps.advertisedExposureNs.lower)
            val max = caps.maxSubExposureNs
            val frames = ceil(target.toDouble() / max).toInt().coerceAtLeast(1)
            return ExposurePlan(frames, target / frames)
        }
    }
}

/** Validation errors are shown to the user; settings are never silently changed. */
fun ShootSettings.validate(caps: CameraCapabilities): List<String> {
    val problems = mutableListOf<String>()
    if (!caps.manualSensor) {
        problems += "This phone's camera doesn't let apps set exposure time and ISO (no Camera2 manual sensor " +
            "control), so it can't take long night exposures. Photos would silently be auto-exposed, so shooting is disabled."
    }
    if (iso !in caps.isoRange) {
        problems += "ISO $iso is outside this sensor's range ${caps.isoRange.lower}–${caps.isoRange.upper}."
    }
    if (exposureSec > MAX_EFFECTIVE_EXPOSURE_SEC) {
        problems += "Exposure is limited to ${MAX_EFFECTIVE_EXPOSURE_SEC.toInt()} s."
    }
    if (exposureSec * 1e9 < caps.advertisedExposureNs.lower) {
        problems += "Exposure is shorter than the sensor minimum."
    }
    if (focusDiopters < 0 || focusDiopters > caps.minFocusDiopters) {
        problems += "Focus must be between 0 (infinity) and ${caps.minFocusDiopters} diopters."
    }
    if (intervalSec <= 0) problems += "Interval must be positive."
    return problems
}

const val MAX_EFFECTIVE_EXPOSURE_SEC = 32.0

fun formatSec(s: Double): String = when {
    s >= 10 -> "%.0f s".format(s)
    s >= 1 -> if (s % 1.0 < 0.01) "%.0f s".format(s) else "%.1f s".format(s)
    s >= 0.1 -> "%.3f".format(s).trimEnd('0').trimEnd('.') + " s"
    else -> "1/%.0f s".format(1 / s)
}

data class Preset(val name: String, val note: String, val settings: ShootSettings)

object Presets {
    /** Starting points only: exposure is always realised within this sensor's measured limits. */
    val all = listOf(
        Preset(
            "Default",
            "10 s, ISO 800, focus at infinity, auto white balance, 12 s interval",
            ShootSettings(),
        ),
        Preset(
            "Meteor",
            "10 s lighten stacks back to back at ISO 1600, 4000 K: no gaps in sky coverage, and a meteor keeps its full brightness",
            // Lighten leaves the sky at single-sub-frame brightness, so ISO 1600 has headroom; a meteor
            // lives in one 0.625 s sub-frame and needs the gain.
            ShootSettings(
                exposureSec = 10.0, iso = 1600, intervalSec = 10.0, stackMode = StackMode.MAX,
                wbMode = WbMode.KELVIN, kelvin = 4000, presetName = "Meteor",
            ),
        ),
        Preset(
            "Night Sky",
            "10 s summed exposure every 12 s: the default astrophotography setup",
            ShootSettings(exposureSec = 10.0, iso = 800, intervalSec = 12.0, stackMode = StackMode.SUM, presetName = "Night Sky"),
        ),
        Preset(
            "Star Trails",
            "20 s lighten stacks back to back: combine the night's photos into trails",
            ShootSettings(exposureSec = 20.0, iso = 400, intervalSec = 20.0, stackMode = StackMode.MAX, presetName = "Star Trails"),
        ),
        Preset(
            "Experimental Long",
            "32 s summed exposure at maximum ISO: brightest result, most noise",
            ShootSettings(exposureSec = 32.0, iso = 1600, intervalSec = 34.0, stackMode = StackMode.SUM, presetName = "Experimental Long"),
        ),
    )
}
