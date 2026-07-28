package com.lukeyscho.rawtracker.ui

import android.content.ComponentName
import android.content.Context
import android.content.res.ColorStateList
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import android.graphics.Color
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.ViewCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.lukeyscho.rawtracker.R
import com.lukeyscho.rawtracker.model.RunState
import com.lukeyscho.rawtracker.service.RunTrackingService
import com.lukeyscho.rawtracker.util.BatteryHelper
import com.lukeyscho.rawtracker.util.HapticHelper
import com.lukeyscho.rawtracker.util.PermissionHelper
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Dumb renderer + hardware button handler.
 */
class MainActivity : AppCompatActivity() {

    private var service: RunTrackingService? = null
    private var bound = false

    private lateinit var totalDistance: TextView
    private lateinit var totalPace: TextView
    private lateinit var totalTime: TextView
    private lateinit var lapLabel: TextView
    private lateinit var lapDistance: TextView
    private lateinit var lapPace: TextView
    private lateinit var lapTime: TextView
    private lateinit var heartRate: TextView
    private lateinit var heartIcon: ImageView
    private lateinit var hrmButton: Button
    private lateinit var hrmName: TextView
    private lateinit var statusLine: TextView
    private lateinit var phaseSymbol: TextView
    private lateinit var phaseHint: TextView
    private lateinit var historyButton: Button
    private lateinit var lockOverlay: TouchLockOverlay
    private lateinit var mainRoot: View
    private lateinit var totalSection: View
    private lateinit var idleHints: View
    private lateinit var savedOverlay: View
    private lateinit var savedCheck: View

    private var screenLocked = false
    private var lastLapIndex = 1
    private var lastPhase: RunState.Phase? = null
    private var lapEffectJob: Job? = null
    private var symbolEffectJob: Job? = null

    private var volumeUpPressTime = 0L
    private var countdownJob: Job? = null
    private var isRunSaved = false
    private var startPhase: RunState.Phase? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service = (binder as RunTrackingService.LocalBinder).service
            bound = true
            // Sync so a recovered mid-run state doesn't fire a stale lap flash
            lastLapIndex = (binder.service.runState.value.lapIndex)
            observeState()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        totalDistance = findViewById(R.id.totalDistance)
        totalPace = findViewById(R.id.totalPace)
        totalTime = findViewById(R.id.totalTime)
        lapLabel = findViewById(R.id.lapLabel)
        lapDistance = findViewById(R.id.lapDistance)
        lapPace = findViewById(R.id.lapPace)
        lapTime = findViewById(R.id.lapTime)
        heartRate = findViewById(R.id.heartRate)
        heartIcon = findViewById(R.id.heartIcon)
        hrmButton = findViewById(R.id.hrmButton)
        hrmName = findViewById(R.id.hrmName)
        statusLine = findViewById(R.id.statusLine)
        phaseSymbol = findViewById(R.id.phaseSymbol)
        phaseHint = findViewById(R.id.phaseHint)
        historyButton = findViewById(R.id.historyButton)
        lockOverlay = findViewById(R.id.lockOverlay)
        mainRoot = findViewById(R.id.mainRoot)
        totalSection = findViewById(R.id.totalSection)
        idleHints = findViewById(R.id.idleHints)
        savedOverlay = findViewById(R.id.savedOverlay)
        savedCheck = findViewById(R.id.savedCheck)

        val mainContainer = findViewById<View>(R.id.mainContainer)
        ViewCompat.setOnApplyWindowInsetsListener(mainRoot) { v, insets ->
            // Use getInsetsIgnoringVisibility so the padding stays constant
            // even when the status bar is hidden during recording.
            val systemBars = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars())
            mainContainer.updatePadding(
                top = systemBars.top + (24 * resources.displayMetrics.density).toInt(),
                bottom = systemBars.bottom + (24 * resources.displayMetrics.density).toInt()
            )
            insets
        }

        hrmButton.setOnClickListener {
            val s = service?.runState?.value ?: return@setOnClickListener
            if (s.hrmConnectionState == RunState.HrmState.CONNECTED) {
                service?.disconnectHeartRateMonitor()
            } else {
                if (PermissionHelper.hasBluetooth(this)) {
                    service?.connectHeartRateMonitor()
                } else {
                    PermissionHelper.requestAuxiliaryPermissions(this)
                }
            }
        }

        historyButton.setOnClickListener {
            startActivity(Intent(this, HistoryActivity::class.java))
        }

        runPermissionFlow()
    }

    override fun onStart() {
        super.onStart()
        bindService(Intent(this, RunTrackingService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        if (bound) unbindService(connection)
        bound = false
        super.onStop()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> {
                val svc = service ?: return true
                val currentPhase = svc.runState.value.phase

                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (event.repeatCount == 0) {
                        volumeUpPressTime = System.currentTimeMillis()
                        isRunSaved = false
                        startPhase = currentPhase
                        
                        // Immediately Pause if running, or Start if idle.
                        // This makes the transition to White background instant for the countdown.
                        if (currentPhase == RunState.Phase.IDLE || currentPhase == RunState.Phase.RUNNING) {
                            onStartStopPressed()
                        }

                        // Saving is a deliberate two-step gesture: pause first,
                        // then hold. Holding mid-run only pauses — never saves.
                        if (startPhase == RunState.Phase.PAUSED) {
                            startSaveCountdown()
                        }
                    }
                } else if (event.action == KeyEvent.ACTION_UP) {
                    if (countdownJob?.isActive == true) {
                        countdownJob?.cancel()
                        phaseSymbol.visibility = View.GONE
                        // Re-trigger the persistent pause icon if we were paused
                        service?.runState?.value?.let { if (it.phase == RunState.Phase.PAUSED) triggerPhaseSymbolEffect(it.phase) }
                    }
                    countdownJob = null
                    
                    if (!isRunSaved) {
                        val duration = System.currentTimeMillis() - volumeUpPressTime
                        // Only "Resume" if it was a quick tap AND we were originally paused.
                        // If we were running, we already paused it on Down, so a tap or hold both leave it paused.
                        if (duration < 500 && startPhase == RunState.Phase.PAUSED) {
                            onStartStopPressed() // This will Resume
                        }
                    }
                    // Refresh UI to clean up any countdown text
                    if (currentPhase != RunState.Phase.IDLE && !isRunSaved) {
                        render(svc.runState.value)
                    }
                }
                return true
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (event.action == KeyEvent.ACTION_UP && event.repeatCount == 0) {
                    service?.triggerLap()
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun startSaveCountdown() {
        countdownJob = lifecycleScope.launch {
            phaseSymbol.visibility = View.VISIBLE
            phaseHint.visibility = View.GONE
            historyButton.visibility = View.GONE
            hrmButton.visibility = View.GONE
            // Use same color logic as other symbols
            val isWhiteBackground = service?.runState?.value?.let { it.phase == RunState.Phase.PAUSED || it.phase == RunState.Phase.IDLE } ?: false
            phaseSymbol.setTextColor(if (isWhiteBackground) Color.BLACK else Color.WHITE)

            for (i in 5 downTo 1) {
                statusLine.text = "HOLD TO SAVE..."
                phaseSymbol.text = i.toString()
                HapticHelper.vibrate(this@MainActivity, 50)
                delay(1000)
            }
            statusLine.text = "RUN SAVED"
            phaseSymbol.visibility = View.GONE
            
            // Set to null before calling service method so render() can see it is no longer active
            countdownJob = null
            
            service?.finishAndSaveRun()
            isRunSaved = true
            
            // Show "Saved!" in the center of the screen
            triggerSavedConfirmation()
        }
    }

    private fun triggerSavedConfirmation() {
        symbolEffectJob?.cancel()
        symbolEffectJob = lifecycleScope.launch {
            try {
                phaseSymbol.visibility = View.GONE
                phaseHint.visibility = View.GONE

                // Full-screen white overlay: only the check + "Saved" visible.
                // Shown instantly (no fade-in) so the resetting stats behind
                // it never flash through.
                savedOverlay.alpha = 1f
                savedOverlay.visibility = View.VISIBLE

                // Pop the check circle in
                savedCheck.scaleX = 0.5f
                savedCheck.scaleY = 0.5f
                savedCheck.animate().scaleX(1f).scaleY(1f)
                    .setDuration(400)
                    .setInterpolator(OvershootInterpolator(2f))
                    .start()

                delay(2400)
                savedOverlay.animate().alpha(0f).setDuration(350).start()
                delay(350)
            } finally {
                // Also runs on cancellation so the overlay can never get stuck
                savedOverlay.visibility = View.GONE
                savedOverlay.alpha = 1f
            }

            // Set to null and refresh UI to show history button
            symbolEffectJob = null
            service?.runState?.value?.let { render(it) }
        }
    }

    private fun onStartStopPressed() {
        val svc = service ?: return
        if (!PermissionHelper.hasFineLocation(this)) {
            runPermissionFlow()
            return
        }
        svc.toggleStartStop()
    }

    private fun observeState() {
        val svc = service ?: return
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                svc.runState.collect { render(it) }
            }
        }
    }

    private fun render(s: RunState) {
        // 1. Button visibility (History & HRM)
        val isSavingOrSaved = countdownJob?.isActive == true || symbolEffectJob?.isActive == true
        val showIdleButtons = s.phase == RunState.Phase.IDLE && !isSavingOrSaved
        historyButton.visibility = if (showIdleButtons) View.VISIBLE else View.GONE
        hrmButton.visibility = if (showIdleButtons) View.VISIBLE else View.GONE
        // INVISIBLE, not GONE: this block is the layout's flexible spacer
        idleHints.visibility = if (showIdleButtons) View.VISIBLE else View.INVISIBLE
        
        // HRM Button Text
        hrmButton.text = if (s.hrmConnectionState == RunState.HrmState.CONNECTED) "DISCONNECT HRM" else "PAIR HRM"

        // HRM Name visibility: Only show when IDLE and connected/connecting
        val hasHrmInfo = !s.hrmDeviceName.isNullOrEmpty()
        hrmName.visibility = if (s.phase == RunState.Phase.IDLE && hasHrmInfo) View.VISIBLE else View.GONE
        hrmName.text = s.hrmDeviceName ?: ""

        // Dynamic visibility of Totals
        // IDLE: Show
        // RUNNING/PAUSED Lap 1: Hide
        // RUNNING/PAUSED Lap > 1: Show
        totalSection.visibility = if (s.phase == RunState.Phase.IDLE || s.lapIndex > 1) View.VISIBLE else View.GONE

        // 2. Effect Triggers (Lap/Phase)
        // A new run resets lapIndex to 1; follow it down so laps of the
        // next run still trigger the flash.
        if (s.lapIndex < lastLapIndex) lastLapIndex = s.lapIndex
        if (s.lapIndex > lastLapIndex) {
            triggerLapVisualEffect(s)
            lastLapIndex = s.lapIndex
        }

        // If we are currently counting down to save, don't let anything else touch the phase symbol
        if (countdownJob?.isActive == true) {
            // Do nothing, countdown has control
        } else {
            if (s.phase != lastPhase && lastPhase != null) {
                triggerPhaseSymbolEffect(s.phase)
            } else if (s.phase == RunState.Phase.PAUSED && symbolEffectJob?.isActive != true && lapEffectJob?.isActive != true) {
                // Restore persistent pause symbol
                phaseSymbol.text = "Ⅱ"
                phaseSymbol.setTextColor(Color.BLACK)
                phaseSymbol.visibility = View.VISIBLE
                phaseHint.visibility = View.VISIBLE
            } else if (s.phase == RunState.Phase.RUNNING && symbolEffectJob?.isActive != true) {
                // Hide play symbol after 2s flash
                phaseSymbol.visibility = View.GONE
                phaseHint.visibility = View.GONE
            }
        }
        lastPhase = s.phase

        // 3. COLORWAY LOGIC - MUST happen before early returns to fix invisible symbols
        // Only skip if a GOLD flash (Lap summary) is explicitly overriding colors
        if (lapEffectJob?.isActive != true) {
            val isWhiteBackground = s.phase == RunState.Phase.PAUSED || s.phase == RunState.Phase.IDLE
            val bgColor = if (isWhiteBackground) Color.WHITE else Color.BLACK
            val primaryTextColor = if (isWhiteBackground) Color.BLACK else Color.WHITE
            val secondaryTextColor = if (isWhiteBackground) Color.GRAY else Color.parseColor("#666666")
            val lapTextColor = Color.parseColor("#FFC107")

            mainRoot.setBackgroundColor(bgColor)
            totalDistance.setTextColor(primaryTextColor)
            totalPace.setTextColor(primaryTextColor)
            totalTime.setTextColor(primaryTextColor)
            findViewById<TextView>(R.id.totalLabel).setTextColor(secondaryTextColor)
            lapLabel.setTextColor(secondaryTextColor)
            lapDistance.setTextColor(lapTextColor)
            lapPace.setTextColor(lapTextColor)
            lapTime.setTextColor(lapTextColor)
            hrmName.setTextColor(secondaryTextColor)

            // Status chip - colored only in IDLE
            // (tint, not setBackgroundColor, to keep the pill shape)
            if (s.phase == RunState.Phase.IDLE) {
                val isGpsReady = (s.gpsAccuracyMeters ?: 100f) <= 15f
                val chipColor = if (isGpsReady) Color.parseColor("#4CAF50") else Color.parseColor("#FFC107")
                statusLine.backgroundTintList = ColorStateList.valueOf(chipColor)
                statusLine.setTextColor(Color.BLACK)
            } else {
                statusLine.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
                statusLine.setTextColor(secondaryTextColor)
            }
        }

        // 4. Early return for Lap Summary (stat freeze)
        if (lapEffectJob?.isActive == true) return

        // 5. Update live text fields
        totalDistance.text = "${RunState.formatDistance(s.totalDistanceMeters)} km"
        totalPace.text = "${RunState.formatPace(s.totalPaceSecPerKm)} /km"
        totalTime.text = RunState.formatTime(s.totalElapsedMs)

        lapLabel.text = "LAP ${s.lapIndex}"
        lapDistance.text = "${RunState.formatDistance(s.lapDistanceMeters)} km"
        lapPace.text = "${RunState.formatPace(s.lapPaceSecPerKm)} /km"
        lapTime.text = RunState.formatTime(s.lapElapsedMs)

        // Barlow is wider than the old condensed font: shrink the big
        // numerals once they grow an extra digit ("1:00:00", "10.00 km")
        // so hour-plus / 10km-plus laps never clip.
        lapTime.textSize = if (s.lapElapsedMs >= 3_600_000L) 56f else 72f
        lapDistance.textSize = if (s.lapDistanceMeters >= 10_000) 56f else 72f

        // No monitor paired: hide the "--" reading and heart symbol entirely
        // (keep the icon INVISIBLE, not GONE, so its weight still right-aligns
        // the PAIR HRM button while IDLE). Any active state shows the reading.
        val hasHrm = s.hrmConnectionState != RunState.HrmState.DISCONNECTED
        heartRate.visibility = if (hasHrm) View.VISIBLE else View.GONE
        heartIcon.visibility = if (hasHrm) View.VISIBLE else View.INVISIBLE

        heartRate.text = when (s.hrmConnectionState) {
            RunState.HrmState.CONNECTED -> "${s.heartRateBpm ?: "--"}"
            RunState.HrmState.SCANNING -> "scanning…"
            RunState.HrmState.CONNECTING -> "connecting…"
            RunState.HrmState.DISCONNECTED -> "--"
        }

        // Dynamically adjust text size to prevent layout shifting
        heartRate.textSize = when (s.hrmConnectionState) {
            RunState.HrmState.CONNECTED, RunState.HrmState.DISCONNECTED -> 54f
            else -> 20f // Much smaller for "scanning..." and "connecting..."
        }

        val isGpsReady = (s.gpsAccuracyMeters ?: 100f) <= 15f
        val gpsStatus = if (isGpsReady) "GPS READY" else "ACQUIRING GPS"
        val accuracyText = "±${s.gpsAccuracyMeters?.toInt() ?: "--"}m"

        if (countdownJob?.isActive != true) {
            statusLine.text = when (s.phase) {
                RunState.Phase.RUNNING -> "RECORDING · $accuracyText"
                RunState.Phase.IDLE -> "$gpsStatus · $accuracyText"
                RunState.Phase.PAUSED -> "PAUSED · $accuracyText"
            }
        }

        // 6. Lock Management - IMMERSIVE ONLY
        // We remove startLockTask() entirely to get rid of the "App is pinned" toast.
        setScreenLocked(s.phase == RunState.Phase.RUNNING)
    }

    private fun triggerLapVisualEffect(s: RunState) {
        lapEffectJob?.cancel()
        phaseSymbol.visibility = View.GONE // Hide play/pause if gold flash starts
        val completedLap = s.completedLaps.lastOrNull()
        
        lapEffectJob = lifecycleScope.launch {
            mainRoot.setBackgroundColor(Color.parseColor("#FFC107"))
            val black = Color.BLACK
            totalDistance.setTextColor(black)
            totalPace.setTextColor(black)
            totalTime.setTextColor(black)
            lapLabel.setTextColor(black)
            lapDistance.setTextColor(black)
            lapPace.setTextColor(black)
            lapTime.setTextColor(black)
            findViewById<TextView>(R.id.totalLabel).setTextColor(black)
            
            if (completedLap != null) {
                lapLabel.text = "LAP ${completedLap.index} DONE"
                lapDistance.text = "${RunState.formatDistance(completedLap.distanceMeters)} km"
                lapTime.text = RunState.formatTime(completedLap.elapsedMs)
                val lapPaceVal = (completedLap.elapsedMs / 1000.0) / (completedLap.distanceMeters / 1000.0)
                lapPace.text = "${RunState.formatPace(lapPaceVal)} /km"
                // Same long-value shrink as render(), for the frozen summary
                lapTime.textSize = if (completedLap.elapsedMs >= 3_600_000L) 56f else 72f
                lapDistance.textSize = if (completedLap.distanceMeters >= 10_000) 56f else 72f
            }

            delay(5000)
            service?.runState?.value?.let { render(it) }
        }
    }

    private fun triggerPhaseSymbolEffect(phase: RunState.Phase) {
        // Don't trigger phase animations if we are in the middle of a save countdown
        if (countdownJob?.isActive == true) return

        symbolEffectJob?.cancel()
        symbolEffectJob = lifecycleScope.launch {
            val symbol = when (phase) {
                RunState.Phase.RUNNING -> "▶"
                RunState.Phase.PAUSED -> "Ⅱ"
                else -> return@launch
            }
            
            phaseSymbol.text = symbol
            // Force Black text if Paused (White bg), Force White text if Running (Black bg)
            phaseSymbol.setTextColor(if (phase == RunState.Phase.PAUSED) Color.BLACK else Color.WHITE)
            phaseSymbol.visibility = View.VISIBLE
            // Save hint only makes sense while paused (hold volume-up to save)
            phaseHint.visibility = if (phase == RunState.Phase.PAUSED) View.VISIBLE else View.GONE

            if (phase == RunState.Phase.RUNNING) {
                delay(2000)
                // Double check we haven't changed phase during the delay
                if (service?.runState?.value?.phase == RunState.Phase.RUNNING) {
                    phaseSymbol.visibility = View.GONE
                }
            }
        }
    }

    private fun setScreenLocked(locked: Boolean) {
        screenLocked = locked
        lockOverlay.visibility = if (locked) View.VISIBLE else View.GONE
        
        val windowInsetsController = WindowCompat.getInsetsController(window, window.decorView)
        if (locked) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            // Hide Status Bar and Navigation Bar
            windowInsetsController.hide(WindowInsetsCompat.Type.systemBars())
            windowInsetsController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            // Show Status Bar and Navigation Bar
            windowInsetsController.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun runPermissionFlow() {
        when {
            !PermissionHelper.hasFineLocation(this) -> PermissionHelper.requestForegroundLocation(this)
            !PermissionHelper.hasBluetooth(this) || !PermissionHelper.hasNotifications(this) -> PermissionHelper.requestAuxiliaryPermissions(this)
            !PermissionHelper.hasBackgroundLocation(this) -> PermissionHelper.requestBackgroundLocation(this)
            !BatteryHelper.isUnrestricted(this) -> BatteryHelper.promptDisableOptimizations(this)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            PermissionHelper.REQ_FOREGROUND -> if (PermissionHelper.hasFineLocation(this)) {
                // Service was created before the grant; start IDLE GPS now
                service?.onLocationPermissionGranted()
                runPermissionFlow()
            }
            PermissionHelper.REQ_AUX -> runPermissionFlow()
            PermissionHelper.REQ_BACKGROUND -> runPermissionFlow()
        }
    }
}
