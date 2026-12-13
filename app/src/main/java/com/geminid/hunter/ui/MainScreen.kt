package com.geminid.hunter.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.PowerManager
import android.os.SystemClock
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.geminid.hunter.camera.CameraCapabilities
import com.geminid.hunter.session.ExposurePlan
import com.geminid.hunter.session.MAX_EFFECTIVE_EXPOSURE_SEC
import com.geminid.hunter.session.Phase
import com.geminid.hunter.session.Presets
import com.geminid.hunter.session.SessionRecord
import com.geminid.hunter.session.ShootSettings
import com.geminid.hunter.session.StackMode
import com.geminid.hunter.session.UiState
import com.geminid.hunter.session.WbMode
import com.geminid.hunter.session.formatSec
import com.geminid.hunter.service.ShootingService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

interface Actions {
    fun updateSettings(s: ShootSettings)
    fun start()
    fun pause()
    fun resume()
    fun stop()
    fun setFocusCheck(on: Boolean)
    fun openLab()
    fun requestBatteryExemption()
    fun resumeRecovered(record: SessionRecord)
    fun finishRecovered(record: SessionRecord)
    fun dismissSummary()
    fun exportTimelapse(record: SessionRecord)
    fun setDarkScreen(on: Boolean)
    fun setNightMode(on: Boolean)
    fun setKeepScreenOn(on: Boolean)
}

data class LocalPrefs(
    val nightMode: Boolean,
    val keepScreenOn: Boolean,
    val darkScreen: Boolean,
    val batteryExempt: Boolean,
    val permissionsOk: Boolean,
)

private val EXPOSURES = listOf(0.1, 0.25, 0.5, 0.66, 1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 8.0, 10.0, 12.0, 15.0, 20.0, 25.0, 30.0, 32.0)
private val ISOS = listOf(100, 200, 400, 640, 800, 1000, 1200, 1600, 3200)
private val INTERVALS = listOf(1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 8.0, 10.0, 12.0, 15.0, 20.0, 25.0, 30.0, 34.0, 40.0, 45.0, 60.0, 90.0, 120.0, 300.0)
private val DURATIONS = listOf(0, 15, 30, 60, 90, 120, 180, 240, 300, 360, 420, 480, 600, 720)
private val MAX_PHOTOS = listOf(0, 10, 25, 50, 100, 200, 500, 1000, 2000, 5000)

@Composable
fun MainScreen(state: UiState, preview: Bitmap?, caps: CameraCapabilities?, prefs: LocalPrefs, actions: Actions) {
    val p = LocalPalette.current
    val now by produceState(SystemClock.elapsedRealtime()) {
        while (true) {
            value = SystemClock.elapsedRealtime()
            delay(500)
        }
    }
    var viewer by remember { mutableStateOf<Uri?>(null) }
    var confirmStop by remember { mutableStateOf(false) }
    val active = state.phase == Phase.SHOOTING || state.phase == Phase.PAUSED

    if (prefs.darkScreen && active) {
        DarkScreen(state, now) { actions.setDarkScreen(false) }
        return
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(p.background)
            .systemBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Header(state, prefs, actions)
        StatusStrip(state)
        if (!prefs.permissionsOk) {
            Panel { Note("Camera permission is required. Notifications are needed for the session controls.", p.warn) }
        }
        PreviewPanel(state, preview, active, onOpenLast = { state.lastPhotoUri?.let { viewer = it } }, actions)
        if (active) {
            SessionPanel(state, now, actions, onStop = { confirmStop = true })
        } else if (caps != null) {
            SetupPanel(state, caps, prefs, actions)
        }
        if (state.errors.isNotEmpty()) ErrorLog(state.errors)
        if (caps != null) HardwarePanel(caps, actions)
    }

    if (confirmStop) {
        AlertDialog(
            onDismissRequest = { confirmStop = false },
            title = { Text("Stop shooting?") },
            text = { Text("The photo being exposed now is discarded. All saved photos are kept.") },
            confirmButton = { TextButton(onClick = { confirmStop = false; actions.stop() }) { Text("STOP", color = p.danger) } },
            dismissButton = { TextButton(onClick = { confirmStop = false }) { Text("Keep shooting") } },
            containerColor = p.surface,
        )
    }
    val recovery = state.recovery
    if (recovery != null && !active) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Session interrupted") },
            text = {
                Text(
                    "The session started ${clock(recovery.startedAtMs)} stopped unexpectedly after ${recovery.photosOk} photos " +
                        "(last at ${if (recovery.lastPhotoAtMs > 0) clock(recovery.lastPhotoAtMs) else "–"}).\n\n" +
                        "Resume with the same settings into the same folder, or finish it?",
                )
            },
            confirmButton = { TextButton(onClick = { actions.resumeRecovered(recovery) }) { Text("RESUME") } },
            dismissButton = { TextButton(onClick = { actions.finishRecovered(recovery) }) { Text("Finish") } },
            containerColor = p.surface,
        )
    }
    val summary = state.summary
    if (summary != null && !active) SummaryDialog(summary.record, summary.planDescription, state.exportStatus, actions)
    viewer?.let { PhotoViewer(it) { viewer = null } }
}

@Composable
private fun Header(state: UiState, prefs: LocalPrefs, actions: Actions) {
    val p = LocalPalette.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("GEMINID", color = p.accent, fontSize = 22.sp, fontWeight = FontWeight.Bold, letterSpacing = 6.sp)
            Text("METEOR HUNTER", color = p.textDim, fontSize = 11.sp, letterSpacing = 4.sp)
        }
        Text("RED", color = p.textDim, fontSize = 11.sp)
        Spacer8()
        Switch(
            checked = prefs.nightMode,
            onCheckedChange = actions::setNightMode,
            colors = SwitchDefaults.colors(checkedThumbColor = p.accent, checkedTrackColor = p.accentDim),
        )
    }
    Text(state.cameraStatus, color = p.textDim, fontSize = 12.sp, fontFamily = Mono)
    if (state.sensorReport.isNotEmpty()) Text(state.sensorReport, color = p.textDim, fontSize = 11.sp, fontFamily = Mono)
}

@Composable
private fun StatusStrip(state: UiState) {
    val p = LocalPalette.current
    val d = state.device
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StatusChip("Storage", gb(d.freeBytes), if (d.freeBytes in 1 until (2L shl 30)) p.warn else p.text)
        StatusChip(
            "Battery",
            if (d.batteryPct < 0) "–" else "${d.batteryPct}%" + if (d.charging) " ⚡" else "",
            if (!d.charging && d.batteryPct in 0..30) p.warn else p.text,
        )
        val known = d.batteryPct >= 0
        StatusChip("Power", if (!known) "–" else if (d.charging) "Charging" else "On battery", if (d.charging || !known) p.text else p.warn)
        StatusChip("Temp", if (!known) "–" else "%.1f °C".format(d.batteryTempC), if (d.batteryTempC >= 40) p.warn else p.text)
        StatusChip(
            "Thermal",
            ShootingService.thermalLabel(d.thermalStatus),
            if (d.thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE) p.warn else p.text,
        )
    }
}

@Composable
private fun PreviewPanel(state: UiState, preview: Bitmap?, active: Boolean, onOpenLast: () -> Unit, actions: Actions) {
    val p = LocalPalette.current
    var focusCheck by remember { mutableStateOf(false) }
    val shown = if (active) state.lastThumb ?: preview else preview
    Box(
        Modifier
            .fillMaxWidth()
            .aspectRatio(3f / 4f)
            .clip(RoundedCornerShape(14.dp))
            .background(p.surface)
            .border(1.dp, p.outline, RoundedCornerShape(14.dp))
            .clickable(enabled = active && state.lastPhotoUri != null, onClick = onOpenLast),
    ) {
        if (shown != null) {
            Image(shown.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        } else {
            Text(
                "Waiting for the first frame from the camera…",
                color = p.textDim,
                textAlign = TextAlign.Center,
                modifier = Modifier.align(Alignment.Center).padding(24.dp),
            )
        }
        Text(
            when {
                active && state.lastThumb != null -> "LAST PHOTO · ${state.lastPhotoName ?: ""} · tap to inspect"
                focusCheck -> "FOCUS CHECK · centre crop at 100%"
                else -> "LIVE · one sub-frame, brightened to match the photo"
            },
            color = p.textDim, fontSize = 10.sp, letterSpacing = 1.sp,
            modifier = Modifier
                .align(Alignment.TopStart)
                .background(p.background.copy(alpha = 0.6f))
                .padding(6.dp),
        )
        if (active && preview != null && state.lastThumb != null) {
            Image(
                preview.asImageBitmap(), "live",
                Modifier
                    .align(Alignment.BottomEnd)
                    .padding(8.dp)
                    .size(90.dp, 120.dp)
                    .border(1.dp, p.outline),
                contentScale = ContentScale.Fit,
            )
        }
        if (!active) {
            Box(Modifier.align(Alignment.BottomEnd).padding(8.dp)) {
                SmallButton(if (focusCheck) "Full frame" else "Focus check", {
                    focusCheck = !focusCheck
                    actions.setFocusCheck(focusCheck)
                })
            }
        }
    }
}

@Composable
private fun SessionPanel(state: UiState, now: Long, actions: Actions, onStop: () -> Unit) {
    val p = LocalPalette.current
    val r = state.record
    val elapsed = r?.let { System.currentTimeMillis() - it.startedAtMs } ?: 0
    Panel {
        Row(Modifier.fillMaxWidth()) {
            BigStat("Elapsed", hms(elapsed), Modifier.weight(1f))
            BigStat("Photos", "${r?.photosOk ?: 0}", Modifier.weight(1f), p.accent)
            BigStat("Failed", "${r?.photosFailed ?: 0}", Modifier.weight(1f), if ((r?.photosFailed ?: 0) > 0) p.warn else p.text)
        }
        val next = when {
            state.phase == Phase.PAUSED -> state.pauseReason?.label ?: "Paused"
            state.stackProgress > 0 || (state.nextPhotoAtElapsed == 0L && state.stackFrames > 0) ->
                "Exposing · frame ${state.stackProgress}/${state.stackFrames}"
            state.nextPhotoAtElapsed > now -> "Next photo in ${((state.nextPhotoAtElapsed - now + 999) / 1000)} s"
            else -> "Starting next photo"
        }
        Text(
            next, color = if (state.phase == Phase.PAUSED) p.warn else p.text, fontSize = 20.sp, fontFamily = Mono,
            modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
        )
        Note(
            "${state.planDescription} · ISO ${state.settings.iso} · focus ${focusLabel(state.settings.focusDiopters)} · " +
                "WB ${if (state.settings.wbMode == WbMode.AUTO) "auto" else "${state.settings.kelvin} K"} · every ${formatSec(state.settings.intervalSec)}",
        )
        if (state.lastResultLine.isNotEmpty()) Note(state.lastResultLine)
        r?.let { Note("Frames failed: ${it.framesFailed} · written ${gb(it.bytesWritten)} · folder Pictures/GeminidMeteorHunter/${it.folderDate}") }
        state.warnings.forEach { Note(it, p.warn) }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (state.phase == Phase.PAUSED) {
                BigButton("RESUME", actions::resume, Modifier.weight(1f))
            } else {
                BigButton("PAUSE", actions::pause, Modifier.weight(1f), filled = false)
            }
            BigButton("STOP", onStop, Modifier.weight(1f), danger = true)
        }
        BigButton("DARK SCREEN", { actions.setDarkScreen(true) }, Modifier.fillMaxWidth(), filled = false)
        Note("Dark screen blacks out the display at minimum brightness; tap it to return. You can also turn the screen off: shooting continues.")
    }
}

@Composable
private fun SetupPanel(state: UiState, caps: CameraCapabilities, prefs: LocalPrefs, actions: Actions) {
    val p = LocalPalette.current
    val s = state.settings
    val plan = ExposurePlan.of(s.exposureSec, caps)
    fun set(n: ShootSettings) = actions.updateSettings(n.copy(presetName = "Custom"))

    Panel {
        SectionLabel("Presets")
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Presets.all.forEach { preset ->
                val sel = s.presetName == preset.name
                Box(
                    Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(if (sel) p.accentDim else p.surfaceHigh)
                        .border(1.dp, if (sel) p.accent else p.outline, RoundedCornerShape(20.dp))
                        .clickable { actions.updateSettings(clampToCaps(preset.settings, caps)) }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                ) { Text(preset.name, color = if (sel) p.text else p.textDim) }
            }
        }
        Presets.all.firstOrNull { it.name == s.presetName }?.let { Note(it.note) }
    }

    Panel {
        Stepper("Exposure", EXPOSURES.filter { it <= MAX_EFFECTIVE_EXPOSURE_SEC }, s.exposureSec, { formatSec(it) }, { set(s.copy(exposureSec = it)) })
        Note(plan.describe(s.stackMode), p.text)
        Note(
            "This sensor gives at most ${formatSec(caps.maxSubExposureNs / 1e9)} per exposure (${caps.maxSubExposureSource}). " +
                "Longer exposures are built from back-to-back sub-frames; a true single 1–32 s exposure is not available to apps on this phone.",
        )
        if (plan.stacked) {
            SectionLabel("Stacking")
            Segmented(StackMode.entries, s.stackMode, { it.label }, { set(s.copy(stackMode = it)) })
            Note(s.stackMode.description)
        }
    }

    Panel {
        val isoValues = ISOS.filter { it in caps.isoRange }
        Stepper("ISO", isoValues, s.iso, { it.toString() }, { set(s.copy(iso = it)) })
        Note("Sensor range ${caps.isoRange.lower}–${caps.isoRange.upper}" + if (caps.isoRange.upper < 3200) " (ISO 3200 is not supported)" else "")
    }

    Panel {
        SectionLabel("Focus")
        if (caps.manualFocus) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(focusLabel(s.focusDiopters), color = p.text, fontSize = 22.sp, fontFamily = Mono, modifier = Modifier.weight(1f))
                SmallButton("∞ Infinity", { set(s.copy(focusDiopters = 0f)) })
            }
            var slider by remember(s.focusDiopters) { mutableFloatStateOf(s.focusDiopters) }
            Slider(
                value = slider,
                onValueChange = { slider = (it * 100).roundToInt() / 100f },
                onValueChangeFinished = { set(s.copy(focusDiopters = slider)) },
                valueRange = 0f..minOf(2f, caps.minFocusDiopters),
                colors = SliderDefaults.colors(thumbColor = p.accent, activeTrackColor = p.accent),
            )
            Note(
                "0 diopters = infinity. Calibration on this lens is ${caps.focusCalibrationLabel}. Measured on the moto g(60): the lens's farthest " +
                    "position reports 0.22 D, and anything between 0 and 0.22 D lands there (its far end stop). " +
                    "Use Focus check on a bright star or distant light and keep the smallest point.",
            )
        } else {
            Note("This camera has fixed focus.")
        }
    }

    Panel {
        SectionLabel("White balance")
        Segmented(WbMode.entries, s.wbMode, { if (it == WbMode.AUTO) "Auto" else "Kelvin" }, { set(s.copy(wbMode = it)) })
        if (s.wbMode == WbMode.KELVIN) {
            var k by remember(s.kelvin) { mutableFloatStateOf(s.kelvin.toFloat()) }
            Text("${k.roundToInt()} K", color = p.text, fontSize = 20.sp, fontFamily = Mono)
            Slider(
                value = k,
                onValueChange = { k = (it / 100).roundToInt() * 100f },
                onValueChangeFinished = { set(s.copy(kelvin = k.roundToInt())) },
                valueRange = 2500f..8000f,
                colors = SliderDefaults.colors(thumbColor = p.accent, activeTrackColor = p.accent),
            )
            Note("Fixed colour across the whole night (no frame-to-frame drift). 3800–4500 K suits a city-lit sky.")
        }
        SectionLabel("Brightness (exposure compensation)")
        var ev by remember(s.outputEv) { mutableFloatStateOf(s.outputEv) }
        Text("%+.1f EV".format(ev), color = p.text, fontSize = 20.sp, fontFamily = Mono)
        Slider(
            value = ev,
            onValueChange = { ev = (it * 3).roundToInt() / 3f },
            onValueChangeFinished = { set(s.copy(outputEv = ev)) },
            valueRange = -2f..2f,
            colors = SliderDefaults.colors(thumbColor = p.accent, activeTrackColor = p.accent),
        )
        Note("Exposure is fully manual, so this is applied digitally to the finished photo (recorded as exposure bias in EXIF). Flash and HDR are always off.")
    }

    Panel {
        Stepper("Interval (start to start)", INTERVALS, s.intervalSec, { formatSec(it) }, { set(s.copy(intervalSec = it)) })
        if (s.intervalSec < plan.totalNs / 1e9) {
            Note("Shorter than the exposure: photos are taken back to back (every ${formatSec(plan.totalNs / 1e9)}).", p.warn)
        } else if (s.intervalSec - plan.totalNs / 1e9 < 0.05) {
            Note("No gap: photos are back to back, so the sky is covered continuously.")
        } else {
            Note("Gap between photos ≈ ${formatSec(s.intervalSec - plan.totalNs / 1e9)}.")
        }
        Stepper("Session length", DURATIONS, s.durationMin, { if (it == 0) "Until stopped" else hm(it) }, { set(s.copy(durationMin = it)) })
        Stepper("Maximum photos", MAX_PHOTOS, s.maxPhotos, { if (it == 0) "Unlimited" else it.toString() }, { set(s.copy(maxPhotos = it)) })
        if (caps.rawSupported) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    SectionLabel("Also save RAW (DNG)")
                    Note(
                        (if (s.stackMode == StackMode.MAX) "Brightest value per pixel" else "Average") +
                            " of the sub-frames' RAW data, about 24 MB per photo.",
                    )
                }
                Switch(
                    checked = s.saveDng,
                    onCheckedChange = { set(s.copy(saveDng = it)) },
                    colors = SwitchDefaults.colors(checkedThumbColor = p.accent, checkedTrackColor = p.accentDim),
                )
            }
        }
        val effective = maxOf(s.intervalSec, plan.totalNs / 1e9)
        val count = if (s.durationMin > 0) (s.durationMin * 60 / effective).toInt() else null
        val limited = listOfNotNull(count, s.maxPhotos.takeIf { it > 0 }).minOrNull()
        val perPhoto = 4.5e6 + if (s.saveDng && caps.rawSupported) 24.5e6 else 0.0
        Note(
            if (limited != null) "≈ $limited photos, ≈ ${gb((limited * perPhoto).toLong())} of ${gb(state.device.freeBytes)} free"
            else "≈ ${(3600 / effective).toInt()} photos per hour, ≈ ${gb((3600 / effective * perPhoto).toLong())} per hour",
        )
    }

    Panel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                SectionLabel("Keep screen on while shooting")
                Note("Off: the screen may turn off and shooting continues in the background (recommended). On: display stays on; use Dark screen.")
            }
            Switch(
                checked = prefs.keepScreenOn,
                onCheckedChange = actions::setKeepScreenOn,
                colors = SwitchDefaults.colors(checkedThumbColor = p.accent, checkedTrackColor = p.accentDim),
            )
        }
        if (!prefs.batteryExempt) {
            Note("Battery optimisation is on for this app. Motorola may restrict background apps; allowing unrestricted battery use makes overnight sessions safer.", p.warn)
            SmallButton("Allow unrestricted battery use", actions::requestBatteryExemption)
        }
        if (state.device.batteryPct >= 0 && !state.device.charging) Note("The phone is not charging. Connect the charger for an overnight session.", p.warn)
    }

    BigButton("START SHOOTING", actions::start, Modifier.fillMaxWidth(), enabled = prefs.permissionsOk)
    Spacer(Modifier.height(4.dp))
}

@Composable
private fun HardwarePanel(caps: CameraCapabilities, actions: Actions) {
    var open by remember { mutableStateOf(false) }
    Panel {
        Row(Modifier.fillMaxWidth().clickable { open = !open }, verticalAlignment = Alignment.CenterVertically) {
            SectionLabel("Camera hardware report")
            Spacer(Modifier.weight(1f))
            Text(if (open) "▲" else "▼", color = LocalPalette.current.textDim)
        }
        if (open) {
            val lines = listOf(
                "Camera ID" to caps.cameraId,
                "Hardware level" to caps.hardwareLevelLabel,
                "Manual sensor" to caps.manualSensor.toString(),
                "Manual post-processing" to caps.manualPostProcessing.toString(),
                "Advertised exposure" to "${formatSec(caps.advertisedExposureNs.lower / 1e9)} – ${formatSec(caps.advertisedExposureNs.upper / 1e9)}",
                "Verified max per frame" to "${formatSec(caps.maxSubExposureNs / 1e9)} (${caps.maxSubExposureSource})",
                "Vendor-reported range" to (caps.vendorExposureRangeNs?.let { "${formatSec(it[0] / 1e9)} – ${formatSec(it[1] / 1e9)} (not usable by apps)" } ?: "–"),
                "ISO" to "${caps.isoRange.lower} – ${caps.isoRange.upper}",
                "Focus" to "0 – ${caps.minFocusDiopters} D (${caps.focusCalibrationLabel})",
                "RAW" to (caps.rawSize?.let { "${it.width}×${it.height}" } ?: "not supported"),
                "Output" to "${caps.yuvSize.width}×${caps.yuvSize.height}",
                "Lens" to "f/${caps.aperture} · ${caps.focalLengthMm} mm",
            )
            lines.forEach { (k, v) ->
                Row {
                    Text(k, color = LocalPalette.current.textDim, fontSize = 12.sp, modifier = Modifier.weight(1f))
                    Text(v, color = LocalPalette.current.text, fontSize = 12.sp, fontFamily = Mono, modifier = Modifier.weight(1.3f))
                }
            }
            SmallButton("Open Hardware Lab", actions::openLab)
        }
    }
}

@Composable
private fun ErrorLog(errors: List<String>) {
    var open by remember { mutableStateOf(false) }
    Panel {
        Row(Modifier.fillMaxWidth().clickable { open = !open }) {
            SectionLabel("Event log (${errors.size})")
            Spacer(Modifier.weight(1f))
            Text(if (open) "▲" else "▼", color = LocalPalette.current.textDim)
        }
        (if (open) errors else errors.take(1)).forEach { Note(it, LocalPalette.current.warn) }
    }
}

@Composable
private fun DarkScreen(state: UiState, now: Long, onExit: () -> Unit) {
    val p = LocalPalette.current
    Box(
        Modifier
            .fillMaxSize()
            .background(androidx.compose.ui.graphics.Color.Black)
            .clickable(onClick = onExit),
    ) {
        val text = when (state.phase) {
            Phase.PAUSED -> "PAUSED · ${state.record?.photosOk ?: 0}"
            else -> "● ${state.record?.photosOk ?: 0}" + if (state.stackFrames > 0 && state.stackProgress > 0) "  ${state.stackProgress}/${state.stackFrames}" else ""
        }
        Text(
            text, color = p.accentDim.copy(alpha = 0.5f), fontSize = 14.sp, fontFamily = Mono,
            modifier = Modifier.align(Alignment.BottomCenter).padding(32.dp),
        )
    }
}

@Composable
private fun SummaryDialog(r: SessionRecord, plan: String, exportStatus: String?, actions: Actions) {
    val p = LocalPalette.current
    val duration = (if (r.endedAtMs > 0) r.endedAtMs else System.currentTimeMillis()) - r.startedAtMs
    AlertDialog(
        onDismissRequest = actions::dismissSummary,
        title = { Text("Session summary") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SummaryLine("Photos saved", "${r.photosOk}")
                SummaryLine("Failed photos", "${r.photosFailed}")
                SummaryLine("Failed sub-frames", "${r.framesFailed}")
                SummaryLine("Total photos", "${r.photosOk + r.photosFailed}")
                SummaryLine("Duration", hms(duration))
                SummaryLine("Shooting time", hms(r.activeMs))
                SummaryLine("Storage used", gb(r.bytesWritten))
                SummaryLine("Exposure", plan)
                SummaryLine("ISO / focus", "${r.settings.iso} / ${focusLabel(r.settings.focusDiopters)}")
                SummaryLine("Interval", formatSec(r.settings.intervalSec))
                SummaryLine("Ended", r.endReason ?: "–")
                SummaryLine("Folder", "Pictures/GeminidMeteorHunter/${r.folderDate}")
                exportStatus?.let { Note(it, p.accent) }
            }
        },
        confirmButton = { TextButton(onClick = actions::dismissSummary) { Text("Close") } },
        dismissButton = {
            if (r.photosOk > 1) TextButton(onClick = { actions.exportTimelapse(r) }) { Text("Export timelapse") }
        },
        containerColor = p.surface,
    )
}

@Composable
private fun SummaryLine(k: String, v: String) {
    Row {
        Text(k, color = LocalPalette.current.textDim, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Text(v, color = LocalPalette.current.text, fontSize = 13.sp, fontFamily = Mono, modifier = Modifier.weight(1.4f))
    }
}

/** Full-size inspection of a saved photo (decoded off the main thread; the session keeps running). */
@Composable
private fun PhotoViewer(uri: Uri, onClose: () -> Unit) {
    val context = LocalContext.current
    val bitmap by produceState<Bitmap?>(null, uri) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val rotation = context.contentResolver.openInputStream(uri)?.use {
                    androidx.exifinterface.media.ExifInterface(it).rotationDegrees
                } ?: 0
                val raw = context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = 2 })
                } ?: return@runCatching null
                if (rotation == 0) raw else Bitmap.createBitmap(
                    raw, 0, 0, raw.width, raw.height, android.graphics.Matrix().apply { postRotate(rotation.toFloat()) }, true,
                )
            }.getOrNull()
        }
    }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    val transform = rememberTransformableState { zoom, pan, _ ->
        scale = (scale * zoom).coerceIn(1f, 8f)
        offset += pan
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black)) {
            bitmap?.let {
                Image(
                    it.asImageBitmap(), null,
                    Modifier
                        .fillMaxSize()
                        .transformable(transform)
                        .graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y),
                    contentScale = ContentScale.Fit,
                )
            } ?: Text("Loading…", color = LocalPalette.current.textDim, modifier = Modifier.align(Alignment.Center))
            Box(Modifier.align(Alignment.TopEnd).padding(16.dp)) { SmallButton("Close", onClose) }
            Text(
                "Pinch to zoom", color = LocalPalette.current.textDim, fontSize = 11.sp,
                modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp),
            )
        }
    }
}

/** Presets are starting points: fit them to what this sensor supports instead of assuming. */
fun clampToCaps(s: ShootSettings, caps: CameraCapabilities) = s.copy(
    iso = s.iso.coerceIn(caps.isoRange.lower, caps.isoRange.upper),
    focusDiopters = s.focusDiopters.coerceIn(0f, caps.minFocusDiopters),
)

private fun focusLabel(d: Float) = if (d <= 0f) "∞" else "%.2f D".format(d)

private fun gb(bytes: Long) = when {
    bytes >= 1L shl 30 -> "%.1f GB".format(bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> "%.0f MB".format(bytes / (1L shl 20).toDouble())
    else -> "%d KB".format(bytes shr 10)
}

private fun hms(ms: Long): String {
    val s = ms / 1000
    return "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60)
}

private fun hm(min: Int) = if (min < 60) "$min min" else "%d h %02d".format(min / 60, min % 60)

private fun clock(ms: Long) = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(ms))
