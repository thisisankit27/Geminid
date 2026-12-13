package com.geminid.hunter.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.geminid.hunter.MainActivity
import com.geminid.hunter.R
import com.geminid.hunter.session.PauseReason
import com.geminid.hunter.session.Phase
import com.geminid.hunter.session.SessionHub
import com.geminid.hunter.session.SessionRecord
import com.geminid.hunter.session.SessionRepository
import com.geminid.hunter.session.SessionStatus
import com.geminid.hunter.session.ShootSettings
import org.json.JSONObject

/**
 * Keeps a shooting session alive with the screen off: a foreground service of type "camera"
 * (Android only lets a background app keep using the camera this way), a partial wake lock so
 * the CPU keeps processing frames, and thermal/battery watchdogs.
 *
 * The activity binds to it for the setup preview; START turns it into a started foreground service.
 * START_NOT_STICKY: if Android kills the process, shooting never restarts without the user.
 */
class ShootingService : Service(), SessionController.Callbacks {

    inner class LocalBinder : Binder() {
        val service: ShootingService get() = this@ShootingService
    }

    private val binder = LocalBinder()
    lateinit var controller: SessionController
        private set
    private lateinit var notifications: NotificationManager
    private lateinit var power: PowerManager
    private var wakeLock: PowerManager.WakeLock? = null
    private var foreground = false
    private var lastNotifyElapsed = 0L
    private var lastNotifiedPhase: Phase? = null
    private var thermalPaused = false
    private var unplugWarned = false

    override fun onCreate() {
        super.onCreate()
        notifications = getSystemService(NotificationManager::class.java)
        power = getSystemService(PowerManager::class.java)
        createChannels()
        // Any session still marked active here belongs to a process that died: offer recovery.
        val previous = SessionRepository(this).current()
        if (previous != null && previous.status != SessionStatus.FINISHED) {
            SessionHub.update { it.copy(recovery = previous) }
        }
        controller = SessionController(this, this)
        ContextCompat.registerReceiver(this, batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        power.addThermalStatusListener(mainExecutor, thermalListener)
        updateThermal(power.currentThermalStatus)
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val settings = ShootSettings.fromJson(JSONObject(intent.getStringExtra(EXTRA_SETTINGS) ?: "{}"))
                val resume = intent.getStringExtra(EXTRA_RESUME)?.let { SessionRecord.fromJson(JSONObject(it)) }
                if (!goForeground()) return START_NOT_STICKY
                acquireWakeLock()
                thermalPaused = false
                unplugWarned = false
                controller.startSession(settings, resume)
            }
            ACTION_PAUSE -> controller.pause(PauseReason.USER)
            ACTION_RESUME -> {
                thermalPaused = false
                controller.resume()
            }
            ACTION_STOP -> controller.stop("Stopped from notification")
        }
        return START_NOT_STICKY
    }

    private fun goForeground(): Boolean = try {
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, buildNotification(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0,
        )
        foreground = true
        true
    } catch (e: Exception) {
        // Android refuses a camera foreground service unless the app is visible when it starts.
        Log.e(TAG, "startForeground", e)
        SessionHub.addError("Android refused to start the background camera service: ${e.message}")
        stopSelf()
        false
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GeminidHunter:session").apply {
            setReferenceCounted(false)
            acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    // ------------------------------------------------------------------ controller callbacks

    override fun onSessionFinished(record: SessionRecord) {
        releaseWakeLock()
        if (foreground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            foreground = false
        }
        val text = "${record.photosOk} photos saved, ${record.photosFailed} failed. ${record.endReason ?: ""}"
        notifications.notify(SUMMARY_ID, alertBuilder("Session finished", text).build())
        stopSelf()
    }

    override fun onStartRejected(problems: List<String>) {
        SessionHub.addError("Cannot start: ${problems.joinToString(" ")}")
        releaseWakeLock()
        if (foreground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            foreground = false
        }
        stopSelf()
    }

    override fun onAlert(title: String, text: String) {
        notifications.notify(ALERT_ID, alertBuilder(title, text).build())
    }

    override fun onStatusChanged() {
        if (!foreground) return
        val phase = SessionHub.state.value.phase
        val now = SystemClock.elapsedRealtime()
        // Android drops notification updates that come too fast; phase changes always go through.
        if (phase == lastNotifiedPhase && now - lastNotifyElapsed < 5_000) return
        lastNotifiedPhase = phase
        lastNotifyElapsed = now
        notifications.notify(NOTIFICATION_ID, buildNotification())
    }

    // ------------------------------------------------------------------ monitors

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            val pct = if (level >= 0) level * 100 / scale else -1
            val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
            val temp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f
            SessionHub.update { it.copy(device = it.device.copy(batteryPct = pct, charging = plugged, batteryTempC = temp)) }
            onDeviceChanged()
            val phase = SessionHub.state.value.phase
            val active = phase == Phase.SHOOTING || phase == Phase.PAUSED
            if (!active) return
            if (!plugged && !unplugWarned) {
                unplugWarned = true
                onAlert("Charger disconnected", "Running on battery ($pct%). The session stops at $LOW_BATTERY_PCT%.")
            }
            if (plugged) unplugWarned = false
            if (!plugged && pct in 0..LOW_BATTERY_PCT) {
                onAlert("Battery low", "Session stopped at $pct% to protect the phone. All photos are kept.")
                controller.stop("Battery low ($pct%)")
            }
        }
    }

    private val thermalListener = PowerManager.OnThermalStatusChangedListener { updateThermal(it) }

    private fun updateThermal(status: Int) {
        SessionHub.update { it.copy(device = it.device.copy(thermalStatus = status)) }
        onDeviceChanged()
    }

    /** Pause when hot; resume automatically only a pause this policy caused, once cooled down. */
    private fun onDeviceChanged() {
        val s = SessionHub.state.value
        val hot = s.device.thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE || s.device.batteryTempC >= HOT_BATTERY_C
        val cool = s.device.thermalStatus <= PowerManager.THERMAL_STATUS_MODERATE && s.device.batteryTempC < COOL_BATTERY_C
        if (s.phase == Phase.SHOOTING && hot && !thermalPaused) {
            thermalPaused = true
            controller.pause(PauseReason.THERMAL)
            onAlert(
                "Phone too hot: shooting paused",
                "Thermal status ${thermalLabel(s.device.thermalStatus)}, battery ${"%.1f".format(s.device.batteryTempC)} °C. Resumes when cool.",
            )
        } else if (s.phase == Phase.PAUSED && thermalPaused && s.pauseReason == PauseReason.THERMAL && cool) {
            thermalPaused = false
            controller.resume()
            onAlert("Cooled down: shooting resumed", "Battery ${"%.1f".format(s.device.batteryTempC)} °C.")
        }
    }

    // ------------------------------------------------------------------ notifications

    private fun createChannels() {
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL_SESSION, "Shooting session", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Progress of the running photo session"
                setShowBadge(false)
            },
        )
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL_ALERTS, "Session alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Overheating, storage, charger and camera problems"
            },
        )
    }

    private fun openAppIntent() = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun actionIntent(action: String, code: Int) = PendingIntent.getService(
        this, code, Intent(this, ShootingService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun buildNotification(): Notification {
        val s = SessionHub.state.value
        val r = s.record
        val title = when (s.phase) {
            Phase.SHOOTING -> "Shooting · ${r?.photosOk ?: 0} photos"
            Phase.PAUSED -> "${s.pauseReason?.label ?: "Paused"} · ${r?.photosOk ?: 0} photos"
            else -> "Geminid Meteor Hunter"
        }
        val text = "${s.planDescription} · ISO ${s.settings.iso}" + (r?.let { " · failed ${it.photosFailed}" } ?: "")
        val b = NotificationCompat.Builder(this, CHANNEL_SESSION)
            .setSmallIcon(R.drawable.ic_stat_meteor)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text + "\n" + s.cameraStatus))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openAppIntent())
        if (s.phase == Phase.PAUSED) {
            b.addAction(0, "Resume", actionIntent(ACTION_RESUME, 2))
        } else {
            b.addAction(0, "Pause", actionIntent(ACTION_PAUSE, 1))
        }
        b.addAction(0, "Stop", actionIntent(ACTION_STOP, 3))
        return b.build()
    }

    private fun alertBuilder(title: String, text: String) = NotificationCompat.Builder(this, CHANNEL_ALERTS)
        .setSmallIcon(R.drawable.ic_stat_meteor)
        .setContentTitle(title)
        .setContentText(text)
        .setStyle(NotificationCompat.BigTextStyle().bigText(text))
        .setAutoCancel(true)
        .setContentIntent(openAppIntent())

    override fun onDestroy() {
        unregisterReceiver(batteryReceiver)
        power.removeThermalStatusListener(thermalListener)
        releaseWakeLock()
        controller.release()
        super.onDestroy()
    }

    companion object {
        const val TAG = "GMH-Service"
        const val ACTION_START = "com.geminid.hunter.START"
        const val ACTION_PAUSE = "com.geminid.hunter.PAUSE"
        const val ACTION_RESUME = "com.geminid.hunter.RESUME"
        const val ACTION_STOP = "com.geminid.hunter.STOP"
        const val EXTRA_SETTINGS = "settings"
        const val EXTRA_RESUME = "resume"
        private const val CHANNEL_SESSION = "session"
        private const val CHANNEL_ALERTS = "alerts"
        private const val NOTIFICATION_ID = 1
        private const val ALERT_ID = 2
        private const val SUMMARY_ID = 3
        private const val WAKE_LOCK_TIMEOUT_MS = 16 * 60 * 60 * 1000L
        const val LOW_BATTERY_PCT = 15
        const val HOT_BATTERY_C = 45f
        const val COOL_BATTERY_C = 40f

        fun thermalLabel(status: Int) = when (status) {
            PowerManager.THERMAL_STATUS_NONE -> "normal"
            PowerManager.THERMAL_STATUS_LIGHT -> "light"
            PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
            PowerManager.THERMAL_STATUS_SEVERE -> "severe"
            PowerManager.THERMAL_STATUS_CRITICAL -> "critical"
            PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "shutdown"
            else -> "unknown"
        }
    }
}
