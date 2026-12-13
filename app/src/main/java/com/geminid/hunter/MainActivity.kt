package com.geminid.hunter

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.geminid.hunter.camera.CameraCapabilities
import com.geminid.hunter.export.TimelapseExporter
import com.geminid.hunter.lab.LabActivity
import com.geminid.hunter.service.ShootingService
import com.geminid.hunter.session.ExposurePlan
import com.geminid.hunter.session.Phase
import com.geminid.hunter.session.SessionHub
import com.geminid.hunter.session.SessionRecord
import com.geminid.hunter.session.SessionRepository
import com.geminid.hunter.session.SessionStatus
import com.geminid.hunter.session.SessionSummary
import com.geminid.hunter.session.ShootSettings
import com.geminid.hunter.session.validate
import com.geminid.hunter.ui.Actions
import com.geminid.hunter.ui.EmeraldPalette
import com.geminid.hunter.ui.HunterTheme
import com.geminid.hunter.ui.LocalPrefs
import com.geminid.hunter.ui.MainScreen
import com.geminid.hunter.ui.RedPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject

class MainActivity : ComponentActivity(), Actions {
    private var service: ShootingService? = null
    private var caps: CameraCapabilities? = null
    private var prefsState by mutableStateOf(LocalPrefs(false, false, false, false, false))
    private val prefs by lazy { getSharedPreferences("setup", Context.MODE_PRIVATE) }

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refreshPrefs()
        if (cameraGranted()) service?.controller?.setPreviewWanted(true)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = (binder as ShootingService.LocalBinder).service
            service = svc
            val phase = SessionHub.state.value.phase
            if (phase != Phase.SHOOTING && phase != Phase.PAUSED) svc.controller.applySettings(savedSettings())
            if (cameraGranted()) svc.controller.setPreviewWanted(true)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        caps = runCatching { CameraCapabilities.load(this) }.getOrNull()
        if (SessionHub.state.value.phase == Phase.IDLE) SessionHub.update { it.copy(settings = savedSettings()) }
        refreshPrefs()
        val needed = buildList {
            if (!cameraGranted()) add(Manifest.permission.CAMERA)
            if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) permissionLauncher.launch(needed.toTypedArray())

        setContent {
            val state by SessionHub.state.collectAsStateWithLifecycle()
            val preview by SessionHub.preview.collectAsStateWithLifecycle()
            val active = state.phase == Phase.SHOOTING || state.phase == Phase.PAUSED
            applyWindow(active)
            HunterTheme(if (prefsState.nightMode) RedPalette else EmeraldPalette) {
                MainScreen(state, preview, caps, prefsState, this)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDebugIntent()
    }

    /**
     * Debug builds only: lets an ADB test script apply settings and start/stop a session, e.g.
     * `am start -n com.geminid.hunter/.MainActivity --es debug_settings '{"exposureSec":10}' --ez debug_start true`.
     */
    private fun handleDebugIntent() {
        if (!BuildConfig.DEBUG) return
        val i = intent ?: return
        i.getStringExtra("debug_settings")?.let { json ->
            updateSettings(ShootSettings.fromJson(savedSettings().toJson().also { base ->
                val o = JSONObject(json)
                o.keys().forEach { k -> base.put(k, o.get(k)) }
            }))
            i.removeExtra("debug_settings")
        }
        if (i.getBooleanExtra("debug_start", false)) {
            i.removeExtra("debug_start")
            window.decorView.postDelayed({ start() }, 1500)
        }
        if (i.getBooleanExtra("debug_stop", false)) {
            i.removeExtra("debug_stop")
            stop()
        }
        if (i.getBooleanExtra("debug_pause", false)) {
            i.removeExtra("debug_pause")
            pause()
        }
        if (i.getBooleanExtra("debug_resume", false)) {
            i.removeExtra("debug_resume")
            resume()
        }
        if (i.getBooleanExtra("debug_export", false)) {
            i.removeExtra("debug_export")
            SessionRepository(this).current()?.let { exportTimelapse(it) }
        }
    }

    override fun onStart() {
        super.onStart()
        bindService(Intent(this, ShootingService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    override fun onResume() {
        super.onResume()
        refreshPrefs()
        handleDebugIntent()
    }

    override fun onStop() {
        service?.controller?.setPreviewWanted(false)
        unbindService(connection)
        service = null
        super.onStop()
    }

    // ------------------------------------------------------------------ actions

    override fun updateSettings(s: ShootSettings) {
        prefs.edit().putString("settings", s.toJson().toString()).apply()
        SessionHub.update { it.copy(settings = s) }
        service?.controller?.applySettings(s)
    }

    override fun start() {
        val c = caps ?: return
        val s = SessionHub.state.value.settings
        val problems = s.validate(c)
        if (problems.isNotEmpty()) {
            Toast.makeText(this, problems.joinToString("\n"), Toast.LENGTH_LONG).show()
            return
        }
        startService(ShootingService.ACTION_START) { putExtra(ShootingService.EXTRA_SETTINGS, s.toJson().toString()) }
    }

    override fun pause() = startService(ShootingService.ACTION_PAUSE)
    override fun resume() = startService(ShootingService.ACTION_RESUME)
    override fun stop() {
        service?.controller?.stop("Stopped by user") ?: startService(ShootingService.ACTION_STOP)
    }

    override fun setFocusCheck(on: Boolean) {
        service?.controller?.setFocusCheck(on)
    }

    override fun openLab() {
        val phase = SessionHub.state.value.phase
        if (phase == Phase.SHOOTING || phase == Phase.PAUSED) {
            Toast.makeText(this, "Stop the session before using the Hardware Lab", Toast.LENGTH_SHORT).show()
            return
        }
        startActivity(Intent(this, LabActivity::class.java))
    }

    @SuppressLint("BatteryLife")
    override fun requestBatteryExemption() {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        runCatching { startActivity(intent) }.onFailure {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    override fun resumeRecovered(record: SessionRecord) {
        SessionHub.update { it.copy(recovery = null, settings = record.settings) }
        startService(ShootingService.ACTION_START) {
            putExtra(ShootingService.EXTRA_SETTINGS, record.settings.toJson().toString())
            putExtra(ShootingService.EXTRA_RESUME, record.toJson().toString())
        }
    }

    override fun finishRecovered(record: SessionRecord) {
        val end = if (record.lastPhotoAtMs > 0) record.lastPhotoAtMs else record.updatedAtMs
        val finished = record.copy(status = SessionStatus.FINISHED, endedAtMs = end, endReason = "Interrupted (app was closed by Android)")
        SessionRepository(this).save(finished)
        SessionHub.update { it.copy(recovery = null, summary = SessionSummary(finished, planText(finished.settings))) }
    }

    override fun dismissSummary() = SessionHub.update { it.copy(summary = null, exportStatus = null) }

    override fun exportTimelapse(record: SessionRecord) {
        val phase = SessionHub.state.value.phase
        if (phase == Phase.SHOOTING || phase == Phase.PAUSED) return
        SessionHub.update { it.copy(exportStatus = "Preparing timelapse…") }
        lifecycleScope.launch(Dispatchers.Default) {
            val status = runCatching {
                val name = TimelapseExporter(applicationContext).export(record) { done, total ->
                    if (done % 10 == 0 || done == total) SessionHub.update { it.copy(exportStatus = "Encoding $done / $total") }
                }
                "Saved Movies/GeminidMeteorHunter/$name"
            }.getOrElse { "Export failed: ${it.message}" }
            SessionHub.update { it.copy(exportStatus = status) }
        }
    }

    override fun setDarkScreen(on: Boolean) {
        prefsState = prefsState.copy(darkScreen = on)
    }

    override fun setNightMode(on: Boolean) {
        prefs.edit().putBoolean("night", on).apply()
        refreshPrefs()
    }

    override fun setKeepScreenOn(on: Boolean) {
        prefs.edit().putBoolean("keepScreenOn", on).apply()
        refreshPrefs()
    }

    // ------------------------------------------------------------------ helpers

    private fun applyWindow(active: Boolean) {
        val keepOn = active && (prefsState.keepScreenOn || prefsState.darkScreen)
        if (keepOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Dims only this app's window; the system brightness setting is never changed.
        val lp = window.attributes
        val target = if (active && prefsState.darkScreen) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        if (lp.screenBrightness != target) {
            lp.screenBrightness = target
            window.attributes = lp
        }
    }

    private fun startService(action: String, extras: Intent.() -> Unit = {}) {
        val intent = Intent(this, ShootingService::class.java).setAction(action).apply(extras)
        if (action == ShootingService.ACTION_START) ContextCompat.startForegroundService(this, intent) else startService(intent)
    }

    private fun savedSettings(): ShootSettings =
        prefs.getString("settings", null)?.let { runCatching { ShootSettings.fromJson(JSONObject(it)) }.getOrNull() } ?: ShootSettings()

    private fun refreshPrefs() {
        prefsState = prefsState.copy(
            nightMode = prefs.getBoolean("night", false),
            keepScreenOn = prefs.getBoolean("keepScreenOn", false),
            batteryExempt = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName),
            permissionsOk = cameraGranted(),
        )
    }

    private fun planText(s: ShootSettings) =
        caps?.let { ExposurePlan.of(s.exposureSec, it).describe(s.stackMode) } ?: "${s.exposureSec} s exposures"

    private fun cameraGranted() = granted(Manifest.permission.CAMERA)
    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED
}
