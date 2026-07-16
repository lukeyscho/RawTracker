package com.lukeyscho.rawtracker.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import java.io.File
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.lukeyscho.rawtracker.R
import com.lukeyscho.rawtracker.ble.HeartRateManager
import com.lukeyscho.rawtracker.model.Breadcrumb
import com.lukeyscho.rawtracker.model.Lap
import com.lukeyscho.rawtracker.model.RunState
import com.lukeyscho.rawtracker.tracking.DistanceCalculator
import com.lukeyscho.rawtracker.tracking.RunJournal
import com.lukeyscho.rawtracker.ui.MainActivity
import com.lukeyscho.rawtracker.util.FitFileExporter
import com.lukeyscho.rawtracker.util.HapticHelper
import com.lukeyscho.rawtracker.util.PermissionHelper
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.gson.Gson
import com.google.android.gms.location.Granularity
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * THE source of truth for the run.
 *
 * Started + bound foreground service:
 *  - Started  -> survives Activity destruction, screen off, app switching.
 *  - Bound    -> Activity binds to observe StateFlow<RunState> and issue commands.
 *
 * Foreground with types location|connectedDevice so Android 14+ permits
 * both GPS polling and the BLE GATT connection while backgrounded.
 *
 * PARTIAL_WAKE_LOCK is held for the duration of the run so the CPU keeps
 * processing 1 Hz location fixes and HR notifications with the screen dark.
 */
class RunTrackingService : Service() {

    companion object {
        const val ACTION_START_STOP = "com.example.runtracker.START_STOP"
        const val ACTION_LAP = "com.example.runtracker.LAP"
        private const val TAG = "RunTrackingService"
        // How recent the journal's last event must be for auto-resume;
        // older journals are saved as completed runs instead.
        private const val RUNNING_RECOVERY_WINDOW_MS = 5 * 60_000L
        private const val PAUSED_RECOVERY_WINDOW_MS = 60 * 60_000L
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "run_tracking"
        private const val LOCATION_INTERVAL_MS = 1000L
        private const val TICK_MS = 250L // UI clock resolution
        private const val WAKELOCK_TAG = "RunTracker:RunWakeLock"
    }

    inner class LocalBinder : Binder() {
        val service: RunTrackingService get() = this@RunTrackingService
    }

    private val binder = LocalBinder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _runState = MutableStateFlow<RunState>(RunState())
    val runState: StateFlow<RunState> = _runState

    private lateinit var fusedClient: FusedLocationProviderClient
    private lateinit var hrManager: HeartRateManager
    private lateinit var powerManager: PowerManager
    private val distanceCalculator = DistanceCalculator()

    private var wakeLock: PowerManager.WakeLock? = null
    private var tickerJob: Job? = null
    private var locationThread: HandlerThread? = null
    private lateinit var journal: RunJournal
    private var isForeground = false

    // Monotonic clocks (immune to wall-clock changes / NTP jumps).
    // Volatile: written on the main thread, read on the location thread.
    @Volatile private var runStartElapsed = 0L
    @Volatile private var lapStartElapsed = 0L
    @Volatile private var lapStartDistance = 0.0

    // ------------------------------------------------------------ lifecycle

    override fun onCreate() {
        super.onCreate()
        fusedClient = LocationServices.getFusedLocationProviderClient(this)
        powerManager = getSystemService(POWER_SERVICE) as PowerManager
        hrManager = HeartRateManager(this)
        journal = RunJournal(filesDir)

        // Start location updates immediately so we have accuracy data in IDLE
        // state. On a fresh install this service is created (via bind) before
        // the user has granted location, so this may no-op; MainActivity calls
        // onLocationPermissionGranted() once the grant comes through.
        requestLocationUpdates()

        // Pipe HR + connection state into RunState
        scope.launch {
            combine(hrManager.heartRate, hrManager.connectionState) { bpm, conn -> bpm to conn }
                .collect { (bpm, conn) ->
                    _runState.value = _runState.value.copy(
                        heartRateBpm = bpm,
                        hrmConnectionState = when (conn) {
                            is HeartRateManager.ConnectionState.Connected -> RunState.HrmState.CONNECTED
                            is HeartRateManager.ConnectionState.Connecting -> RunState.HrmState.CONNECTING
                            HeartRateManager.ConnectionState.Scanning -> RunState.HrmState.SCANNING
                            HeartRateManager.ConnectionState.Disconnected -> RunState.HrmState.DISCONNECTED
                        },
                        hrmDeviceName = when (conn) {
                            is HeartRateManager.ConnectionState.Connected -> conn.deviceName
                            is HeartRateManager.ConnectionState.Connecting -> conn.deviceName
                            else -> null
                        }
                    )
                    if (_runState.value.phase == RunState.Phase.RUNNING) updateNotification()
                }
        }

        // If the process was killed mid-run, rebuild the run from the journal.
        recoverJournaledRun()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_STOP -> toggleStartStop()
            ACTION_LAP -> triggerLap()
        }
        // START_STICKY: if the OS ever kills us under extreme memory
        // pressure, restart the service shell. (For true 0% loss across
        // process death you would also journal fixes to disk — see notes.)
        return START_STICKY
    }

    override fun onDestroy() {
        stopTracking(releaseService = false)
        fusedClient.removeLocationUpdates(locationCallback)
        locationThread?.quitSafely()
        locationThread = null
        hrManager.disconnect()
        // Flush + close only; the file itself stays for recovery if a run is active
        journal.close()
        scope.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------- commands

    fun connectHeartRateMonitor() = hrManager.scanAndConnect()

    fun disconnectHeartRateMonitor() = hrManager.disconnect()

    /** Called by MainActivity when the location permission is first granted. */
    fun onLocationPermissionGranted() = requestLocationUpdates()

    fun toggleStartStop() {
        HapticHelper.vibrate(this)
        when (_runState.value.phase) {
            RunState.Phase.IDLE -> startTracking()
            RunState.Phase.RUNNING -> pauseTracking()
            RunState.Phase.PAUSED -> resumeTracking()
        }
    }

    fun finishAndSaveRun() {
        stopTracking(releaseService = true)
        HapticHelper.vibrate(this, 500) // Longer vibration for save

        // Capture AFTER stopTracking so the closed-out final lap is included
        persistRun(_runState.value)
        _runState.value = RunState() // Reset to IDLE after saving
    }

    private fun persistRun(s: RunState) {
        val journalGeneration = journal.close()
        scope.launch(Dispatchers.IO) {
            try {
                val timestamp = System.currentTimeMillis()

                // 1. Save JSON for history screen
                val jsonFilename = "run_$timestamp.json"
                val json = Gson().toJson(s)
                openFileOutput(jsonFilename, Context.MODE_PRIVATE).use {
                    it.write(json.toByteArray())
                }

                // 2. Save .fit for external use
                val fitFile = File(filesDir, "run_$timestamp.fit")
                FitFileExporter.export(s, fitFile)

                // 3. Run is safely on disk — the journal has served its purpose.
                journal.delete(journalGeneration)
            } catch (e: Exception) {
                // Journal is kept, so the run is recovered on next launch.
                e.printStackTrace()
            }
        }
    }

    fun triggerLap() {
        val s = _runState.value
        if (s.phase != RunState.Phase.RUNNING) return

        HapticHelper.vibrate(this)
        val now = SystemClock.elapsedRealtime()
        val lap = Lap(
            index = s.lapIndex,
            distanceMeters = s.totalDistanceMeters - lapStartDistance,
            elapsedMs = now - lapStartElapsed
        )
        lapStartElapsed = now
        lapStartDistance = s.totalDistanceMeters
        journal.appendLap(lap, s.totalDistanceMeters, now - runStartElapsed)

        _runState.value = s.copy(
            completedLaps = s.completedLaps + lap,
            lapIndex = s.lapIndex + 1,
            lapDistanceMeters = 0.0,
            lapElapsedMs = 0L
        )
    }

    // ------------------------------------------------------------- tracking

    private fun pauseTracking() {
        journal.appendPause(SystemClock.elapsedRealtime() - runStartElapsed)
        _runState.value = _runState.value.copy(phase = RunState.Phase.PAUSED)
        tickerJob?.cancel()
        tickerJob = null
        updateNotification()
    }

    @SuppressLint("WakelockTimeout")
    private fun resumeTracking() {
        val now = SystemClock.elapsedRealtime()
        val s = _runState.value
        runStartElapsed = now - s.totalElapsedMs
        lapStartElapsed = now - s.lapElapsedMs

        distanceCalculator.dropAnchor()
        journal.appendResume()
        _runState.value = s.copy(phase = RunState.Phase.RUNNING)

        // If this run was recovered in the background, the service may not
        // have been able to go foreground yet; the user is here now, so it can.
        if (!isForeground) {
            promoteToForeground()
            if (wakeLock == null) {
                wakeLock = powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG
                ).apply { acquire() }
            }
        }

        requestLocationUpdates()
        startTicker()
        updateNotification()
    }

    @SuppressLint("MissingPermission", "WakelockTimeout")
    private fun startTracking() {
        // 0. Open the write-ahead journal so a process kill can't lose the run
        journal.startNew(System.currentTimeMillis())

        // 1. Promote to started + foreground FIRST
        promoteToForeground()

        // 2. PARTIAL_WAKE_LOCK
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG
        ).apply { acquire() }

        // 3. Reset state machine
        distanceCalculator.reset()
        runStartElapsed = SystemClock.elapsedRealtime()
        lapStartElapsed = runStartElapsed
        lapStartDistance = 0.0
        _runState.value = _runState.value.copy(
            phase = RunState.Phase.RUNNING,
            totalDistanceMeters = 0.0,
            totalElapsedMs = 0L,
            lapIndex = 1,
            lapDistanceMeters = 0.0,
            lapElapsedMs = 0L,
            completedLaps = emptyList()
        )

        // 4. GPS
        requestLocationUpdates()

        // 5. Clock ticker
        startTicker()

        updateNotification()
    }

    /**
     * Marks the service as started (a bound-only service is destroyed on the
     * last unbind even while foreground — startForeground() alone does NOT
     * mark it as started) and promotes it to a foreground service.
     *
     * Returns false if Android refused — starting foreground from the
     * background, e.g. a START_STICKY restart on Android 12+. The caller must
     * then wait for user interaction before full recording continues.
     */
    private fun promoteToForeground(): Boolean {
        return try {
            ContextCompat.startForegroundService(
                this, Intent(this, RunTrackingService::class.java)
            )
            // Only declare the connectedDevice type when Bluetooth permission
            // is granted — on Android 14+ declaring it without a prerequisite
            // permission throws SecurityException.
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            if (PermissionHelper.hasBluetooth(this)) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, buildNotification(), types)
            } else {
                startForeground(NOTIFICATION_ID, buildNotification())
            }
            isForeground = true
            true
        } catch (e: Exception) {
            Log.w(TAG, "Could not enter foreground (app in background?)", e)
            false
        }
    }

    // ------------------------------------------------------------- recovery

    private fun recoverJournaledRun() {
        val recovered = journal.recover() ?: return
        val ageMs = System.currentTimeMillis() - recovered.lastEventWallMs
        val freshWindowMs = if (recovered.runState.phase == RunState.Phase.PAUSED) {
            PAUSED_RECOVERY_WINDOW_MS // paused runners may be stopped a while
        } else {
            RUNNING_RECOVERY_WINDOW_MS
        }
        if (ageMs in 0..freshWindowMs) {
            resumeRecoveredRun(recovered)
        } else {
            // Too old to still be the same run (or the clock changed):
            // save what was recorded so nothing is lost, and start IDLE.
            Log.i(TAG, "Recovering stale journaled run (${ageMs / 1000}s old) as a saved run")
            persistRun(recovered.runState.copy(phase = RunState.Phase.IDLE))
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun resumeRecoveredRun(recovered: RunJournal.Recovered) {
        Log.i(TAG, "Auto-resuming journaled run: ${recovered.runState.totalDistanceMeters}m")
        val s = recovered.runState
        val now = SystemClock.elapsedRealtime()
        // The dead gap is treated like a pause: it adds no time and no distance
        runStartElapsed = now - s.totalElapsedMs
        lapStartElapsed = now - s.lapElapsedMs
        lapStartDistance = recovered.lapStartDistance
        distanceCalculator.restore(s.totalDistanceMeters)
        journal.openForAppend()
        _runState.value = s // before promoting, so the notification shows real stats

        if (promoteToForeground()) {
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG
            ).apply { acquire() }
            if (s.phase == RunState.Phase.RUNNING) startTicker()
        } else {
            // Android 12+ refuses foreground from a background restart. Hold
            // the run PAUSED (no time accrues) and prompt the user; resuming
            // re-attempts the promotion with the app in the foreground.
            _runState.value = s.copy(phase = RunState.Phase.PAUSED)
            postRecoveryNotification()
        }
        requestLocationUpdates()
        // The strap connection died with the process; try to get it back
        if (PermissionHelper.hasBluetooth(this)) hrManager.scanAndConnect()
    }

    private fun postRecoveryNotification() {
        ensureChannel()
        val contentIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        getSystemService(NotificationManager::class.java).notify(
            NOTIFICATION_ID,
            NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_run)
                .setContentTitle("Run recording interrupted")
                .setContentText("Your run was recovered and paused — tap to resume.")
                .setContentIntent(contentIntent)
                .setAutoCancel(true)
                .setCategory(NotificationCompat.CATEGORY_WORKOUT)
                .build()
        )
    }

    @SuppressLint("MissingPermission")
    private fun requestLocationUpdates() {
        // No-op until the user grants location (fresh installs).
        if (!PermissionHelper.hasFineLocation(this)) return
        // Ensure the background thread is running. If called multiple times,
        // the existing thread is reused.
        if (locationThread == null) {
            locationThread = HandlerThread("LocationCallbackThread").also { it.start() }
        }
        val request = LocationRequest.Builder(
            Priority.PRIORITY_HIGH_ACCURACY, LOCATION_INTERVAL_MS
        )
            .setGranularity(Granularity.GRANULARITY_FINE)
            .setMinUpdateIntervalMillis(LOCATION_INTERVAL_MS)
            .setMaxUpdateDelayMillis(LOCATION_INTERVAL_MS)
            .setWaitForAccurateLocation(true)
            .build()
        // Deliver callbacks on a background thread, not the main looper.
        // This keeps the breadcrumb list copy and distance math off the UI thread,
        // preventing ANR when the list grows large during long runs.
        fusedClient.requestLocationUpdates(request, locationCallback, locationThread!!.looper)
    }

    private fun startTicker() {
        tickerJob = scope.launch {
            while (isActive) {
                val now = SystemClock.elapsedRealtime()
                val s = _runState.value
                if (s.phase == RunState.Phase.RUNNING) {
                    _runState.value = s.copy(
                        totalElapsedMs = now - runStartElapsed,
                        lapElapsedMs = now - lapStartElapsed
                    )
                }
                delay(TICK_MS)
            }
        }
    }

    private fun stopTracking(releaseService: Boolean) {
        tickerJob?.cancel()
        tickerJob = null

        // Release the wake lock symmetrically with acquire()
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null

        // Close out the final lap so the summary is complete. The save flow
        // pauses before saving, so this must handle PAUSED as well as RUNNING.
        if (_runState.value.phase != RunState.Phase.IDLE) {
            closeFinalLap()
        }
        _runState.value = _runState.value.copy(phase = RunState.Phase.IDLE)

        if (releaseService) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            isForeground = false
            // Un-mark as started; the service stays alive while the activity
            // is still bound, then gets destroyed on the last unbind.
            stopSelf()
        }
    }

    private fun closeFinalLap() {
        val s = _runState.value
        if (s.totalElapsedMs == 0L && s.totalDistanceMeters == 0.0) return
        // While PAUSED the lap clock is frozen in state; while RUNNING the
        // monotonic clock is fresher than the 250ms ticker snapshot.
        val elapsed = if (s.phase == RunState.Phase.RUNNING) {
            SystemClock.elapsedRealtime() - lapStartElapsed
        } else {
            s.lapElapsedMs
        }
        val lap = Lap(
            index = s.lapIndex,
            distanceMeters = s.totalDistanceMeters - lapStartDistance,
            elapsedMs = elapsed
        )
        _runState.value = s.copy(completedLaps = s.completedLaps + lap)
    }

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val s = _runState.value
            var accuracy: Float? = s.gpsAccuracyMeters
            
            // Track accuracy regardless of phase
            for (fix in result.locations) {
                if (fix.hasAccuracy()) {
                    accuracy = fix.accuracy
                }
            }

            // Only update distance/breadcrumbs if actually RUNNING
            if (s.phase == RunState.Phase.RUNNING) {
                val newBreadcrumbs = s.breadcrumbs.toMutableList()
                for (fix in result.locations) {
                    distanceCalculator.addLocation(fix)
                    val crumb = Breadcrumb(
                        latitude = fix.latitude,
                        longitude = fix.longitude,
                        altitude = if (fix.hasAltitude()) fix.altitude else 0.0,
                        timestamp = System.currentTimeMillis(),
                        heartRate = s.heartRateBpm,
                        distanceMeters = distanceCalculator.totalMeters
                    )
                    newBreadcrumbs.add(crumb)
                    // Write-ahead journal: this fix now survives process death
                    journal.appendCrumb(crumb, SystemClock.elapsedRealtime() - runStartElapsed)
                }
                val total = distanceCalculator.totalMeters
                _runState.value = _runState.value.copy(
                    totalDistanceMeters = total,
                    lapDistanceMeters = total - lapStartDistance,
                    gpsAccuracyMeters = accuracy,
                    breadcrumbs = newBreadcrumbs
                )
                updateNotification()
            } else {
                // Just update accuracy in IDLE/PAUSED
                _runState.value = _runState.value.copy(gpsAccuracyMeters = accuracy)
            }
        }
    }

    // ---------------------------------------------------------- notification

    private fun buildNotification(): Notification {
        ensureChannel()
        val s = _runState.value

        val contentIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val lapIntent = PendingIntent.getService(
            this, 1,
            Intent(this, RunTrackingService::class.java).setAction(ACTION_LAP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 2,
            Intent(this, RunTrackingService::class.java).setAction(ACTION_START_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val hr = s.heartRateBpm?.let { " · $it bpm" } ?: ""
        val status = when (s.phase) {
            RunState.Phase.RUNNING -> "Running"
            RunState.Phase.PAUSED -> "Paused"
            else -> ""
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_run)
            .setContentTitle("Run in progress ($status)")
            .setContentText(
                "${RunState.formatDistance(s.totalDistanceMeters)} km · " +
                "${RunState.formatTime(s.totalElapsedMs)} · " +
                "${RunState.formatPace(s.totalPaceSecPerKm)}/km$hr"
            )
            .setContentIntent(contentIntent)
            .addAction(0, "Lap", lapIntent)
            .addAction(0, "Stop", stopIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_WORKOUT)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private var lastNotifUpdate = 0L
    private fun updateNotification() {
        // Throttle to 1 Hz — notification churn wastes battery.
        val now = SystemClock.elapsedRealtime()
        if (now - lastNotifUpdate < 1000) return
        lastNotifUpdate = now
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Run tracking",
                NotificationManager.IMPORTANCE_LOW // silent, no heads-up
            ).apply { setShowBadge(false) }
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }
    }
}