import Foundation
import CoreLocation
import UIKit
import os.log

/// THE source of truth for the run — iOS port of Android's
/// `RunTrackingService`. App-lifetime singleton owned by the App struct.
///
/// Background behaviour: instead of Android's foreground service, iOS keeps
/// the process alive while `startUpdatingLocation()` is active and the
/// `location` background mode + Always authorization are present. The BLE
/// heart-rate link persists via the `bluetooth-central` background mode.
final class RunTrackingManager: NSObject, ObservableObject {

    static let shared = RunTrackingManager()

    @Published private(set) var runState = RunState()
    @Published private(set) var authorizationStatus: CLAuthorizationStatus = .notDetermined

    let heartRateManager = HeartRateManager()

    private static let log = Logger(subsystem: "com.example.rawtracker", category: "RunTracking")
    private static let tickMs: Int64 = 250
    // Same auto-resume windows as Android
    private static let runningRecoveryWindowMs: Int64 = 5 * 60_000
    private static let pausedRecoveryWindowMs: Int64 = 60 * 60_000

    private let locationManager = CLLocationManager()
    private let distanceCalculator = DistanceCalculator()
    private let journal: RunJournal
    private var ticker: Timer?

    // Monotonic clocks (mach_continuous_time keeps counting through device
    // sleep — the equivalent of Android's SystemClock.elapsedRealtime()).
    private var runStartElapsed: Int64 = 0
    private var lapStartElapsed: Int64 = 0
    private var lapStartDistance: Double = 0

    override private init() {
        journal = RunJournal(directory: Self.documentsURL)
        super.init()

        locationManager.delegate = self
        locationManager.desiredAccuracy = kCLLocationAccuracyBest
        locationManager.distanceFilter = kCLDistanceFilterNone
        locationManager.activityType = .fitness
        locationManager.pausesLocationUpdatesAutomatically = false
        authorizationStatus = locationManager.authorizationStatus

        // Pipe HR + connection state into RunState (same as the Android
        // combine collector in RunTrackingService.onCreate)
        heartRateManager.onStateChange = { [weak self] bpm, connection in
            DispatchQueue.main.async {
                guard let self else { return }
                self.runState.heartRateBpm = bpm
                switch connection {
                case .connected(let name):
                    self.runState.hrmConnectionState = .connected
                    self.runState.hrmDeviceName = name
                case .connecting(let name):
                    self.runState.hrmConnectionState = .connecting
                    self.runState.hrmDeviceName = name
                case .scanning:
                    self.runState.hrmConnectionState = .scanning
                    self.runState.hrmDeviceName = nil
                case .disconnected:
                    self.runState.hrmConnectionState = .disconnected
                    self.runState.hrmDeviceName = nil
                }
            }
        }

        startLocationUpdatesIfAuthorized()

        // If the app was killed mid-run, rebuild the run from the journal.
        recoverJournaledRun()
    }

    // MARK: - clocks

    private static let timebase: mach_timebase_info_data_t = {
        var tb = mach_timebase_info_data_t()
        mach_timebase_info(&tb)
        return tb
    }()

    static func nowElapsedMs() -> Int64 {
        let ns = mach_continuous_time() * UInt64(timebase.numer) / UInt64(timebase.denom)
        return Int64(ns / 1_000_000)
    }

    static var documentsURL: URL {
        FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
    }

    // MARK: - permissions

    /// Staged flow ported from Android's PermissionHelper: when-in-use first
    /// (a normal dialog), then the Always upgrade (iOS decides when to show it).
    func requestPermissions() {
        switch locationManager.authorizationStatus {
        case .notDetermined:
            locationManager.requestWhenInUseAuthorization()
        case .authorizedWhenInUse:
            locationManager.requestAlwaysAuthorization()
        default:
            break
        }
    }

    private func startLocationUpdatesIfAuthorized() {
        let status = locationManager.authorizationStatus
        guard status == .authorizedWhenInUse || status == .authorizedAlways else { return }
        if status == .authorizedAlways {
            locationManager.allowsBackgroundLocationUpdates = true
            locationManager.showsBackgroundLocationIndicator = true
        }
        locationManager.startUpdatingLocation()
    }

    // MARK: - commands (same surface as the Android service)

    func connectHeartRateMonitor() { heartRateManager.scanAndConnect() }
    func disconnectHeartRateMonitor() { heartRateManager.disconnect() }

    func toggleStartStop() {
        Haptics.tap()
        switch runState.phase {
        case .idle: startTracking()
        case .running: pauseTracking()
        case .paused: resumeTracking()
        }
    }

    func triggerLap() {
        guard runState.phase == .running else { return }
        Haptics.tap()
        let now = Self.nowElapsedMs()
        let lap = Lap(
            index: runState.lapIndex,
            distanceMeters: runState.totalDistanceMeters - lapStartDistance,
            elapsedMs: now - lapStartElapsed
        )
        lapStartElapsed = now
        lapStartDistance = runState.totalDistanceMeters
        journal.appendLap(lap, totalDistance: runState.totalDistanceMeters, totalElapsedMs: now - runStartElapsed)

        runState.completedLaps.append(lap)
        runState.lapIndex += 1
        runState.lapDistanceMeters = 0
        runState.lapElapsedMs = 0
    }

    func finishAndSaveRun() {
        stopTracking()
        Haptics.save()
        // Capture AFTER stopTracking so the closed-out final lap is included
        persistRun(runState)
        runState = RunState() // Reset to IDLE after saving
    }

    // MARK: - tracking

    private func startTracking() {
        // Write-ahead journal so a process kill can't lose the run
        journal.startNew(startedAtMs: Int64(Date().timeIntervalSince1970 * 1000))

        distanceCalculator.reset()
        runStartElapsed = Self.nowElapsedMs()
        lapStartElapsed = runStartElapsed
        lapStartDistance = 0

        var s = runState
        s.phase = .running
        s.totalDistanceMeters = 0
        s.totalElapsedMs = 0
        s.lapIndex = 1
        s.lapDistanceMeters = 0
        s.lapElapsedMs = 0
        s.completedLaps = []
        s.breadcrumbs = []
        runState = s

        startLocationUpdatesIfAuthorized()
        startTicker()
        applyPhaseSideEffects()
    }

    private func pauseTracking() {
        journal.appendPause(totalElapsedMs: Self.nowElapsedMs() - runStartElapsed)
        runState.phase = .paused
        stopTicker()
        applyPhaseSideEffects()
    }

    private func resumeTracking() {
        let now = Self.nowElapsedMs()
        runStartElapsed = now - runState.totalElapsedMs
        lapStartElapsed = now - runState.lapElapsedMs

        distanceCalculator.dropAnchor()
        journal.appendResume()
        runState.phase = .running

        startLocationUpdatesIfAuthorized()
        startTicker()
        applyPhaseSideEffects()
    }

    private func stopTracking() {
        stopTicker()
        // Close out the final lap so the summary is complete. The save flow
        // pauses before saving, so this handles PAUSED as well as RUNNING.
        if runState.phase != .idle {
            closeFinalLap()
        }
        runState.phase = .idle
        applyPhaseSideEffects()
    }

    private func closeFinalLap() {
        let s = runState
        if s.totalElapsedMs == 0 && s.totalDistanceMeters == 0 { return }
        let elapsed = s.phase == .running
            ? Self.nowElapsedMs() - lapStartElapsed
            : s.lapElapsedMs
        let lap = Lap(
            index: s.lapIndex,
            distanceMeters: s.totalDistanceMeters - lapStartDistance,
            elapsedMs: elapsed
        )
        runState.completedLaps.append(lap)
    }

    private func startTicker() {
        stopTicker()
        ticker = Timer.scheduledTimer(withTimeInterval: Double(Self.tickMs) / 1000.0, repeats: true) { [weak self] _ in
            guard let self, self.runState.phase == .running else { return }
            let now = Self.nowElapsedMs()
            self.runState.totalElapsedMs = now - self.runStartElapsed
            self.runState.lapElapsedMs = now - self.lapStartElapsed
        }
    }

    private func stopTicker() {
        ticker?.invalidate()
        ticker = nil
    }

    /// Keep the screen awake during runs (the Android FLAG_KEEP_SCREEN_ON
    /// equivalent — also what makes volume-button control usable, since the
    /// volume workaround only receives events while the app is frontmost).
    private func applyPhaseSideEffects() {
        UIApplication.shared.isIdleTimerDisabled = (runState.phase == .running)
    }

    // MARK: - persistence

    private func persistRun(_ s: RunState) {
        let journalGeneration = journal.close()
        DispatchQueue.global(qos: .utility).async { [journal] in
            do {
                let timestamp = Int64(Date().timeIntervalSince1970 * 1000)

                // 1. JSON for the history screen (same naming as Android)
                let jsonURL = Self.documentsURL.appendingPathComponent("run_\(timestamp).json")
                let data = try JSONEncoder().encode(s)
                try data.write(to: jsonURL, options: .atomic)

                // 2. .fit for external use / Strava
                let fitURL = Self.documentsURL.appendingPathComponent("run_\(timestamp).fit")
                try FitFileExporter.export(runState: s, to: fitURL)

                // 3. Run is safely on disk — the journal has served its purpose.
                journal.delete(expectedGeneration: journalGeneration)
            } catch {
                // Journal is kept, so the run is recovered on next launch.
                Self.log.error("Failed to persist run: \(error.localizedDescription)")
            }
        }
    }

    // MARK: - recovery

    private func recoverJournaledRun() {
        guard let recovered = journal.recover() else { return }
        let ageMs = Int64(Date().timeIntervalSince1970 * 1000) - recovered.lastEventWallMs
        let window = recovered.runState.phase == .paused
            ? Self.pausedRecoveryWindowMs
            : Self.runningRecoveryWindowMs
        if ageMs >= 0 && ageMs <= window {
            resumeRecoveredRun(recovered)
        } else {
            // Too old to still be the same run: save what was recorded so
            // nothing is lost, and start IDLE.
            Self.log.info("Recovering stale journaled run (\(ageMs / 1000)s old) as a saved run")
            var s = recovered.runState
            s.phase = .idle
            persistRun(s)
        }
    }

    private func resumeRecoveredRun(_ recovered: RunJournal.Recovered) {
        Self.log.info("Auto-resuming journaled run: \(recovered.runState.totalDistanceMeters)m")
        let s = recovered.runState
        let now = Self.nowElapsedMs()
        // The dead gap is treated like a pause: no time and no distance accrue
        runStartElapsed = now - s.totalElapsedMs
        lapStartElapsed = now - s.lapElapsedMs
        lapStartDistance = recovered.lapStartDistance
        distanceCalculator.restore(s.totalDistanceMeters)
        journal.openForAppend()
        runState = s

        startLocationUpdatesIfAuthorized()
        if s.phase == .running { startTicker() }
        applyPhaseSideEffects()
        // The strap connection died with the process; try to get it back
        heartRateManager.scanAndConnect()
    }
}

// MARK: - CLLocationManagerDelegate

extension RunTrackingManager: CLLocationManagerDelegate {

    func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        authorizationStatus = manager.authorizationStatus
        startLocationUpdatesIfAuthorized()
        // Stage 2 of the permission flow: upgrade when-in-use → always
        if manager.authorizationStatus == .authorizedWhenInUse {
            manager.requestAlwaysAuthorization()
        }
    }

    func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        var accuracy = runState.gpsAccuracyMeters

        // Track accuracy regardless of phase
        for fix in locations where fix.horizontalAccuracy > 0 {
            accuracy = fix.horizontalAccuracy
        }

        // Only update distance/breadcrumbs if actually RUNNING
        if runState.phase == .running {
            for fix in locations {
                distanceCalculator.addLocation(fix)
                let crumb = Breadcrumb(
                    latitude: fix.coordinate.latitude,
                    longitude: fix.coordinate.longitude,
                    altitude: fix.verticalAccuracy > 0 ? fix.altitude : 0,
                    timestamp: Int64(Date().timeIntervalSince1970 * 1000),
                    heartRate: runState.heartRateBpm,
                    distanceMeters: distanceCalculator.totalMeters
                )
                runState.breadcrumbs.append(crumb)
                // Write-ahead journal: this fix now survives process death
                journal.appendCrumb(crumb, totalElapsedMs: Self.nowElapsedMs() - runStartElapsed)
            }
            let total = distanceCalculator.totalMeters
            runState.totalDistanceMeters = total
            runState.lapDistanceMeters = total - lapStartDistance
            runState.gpsAccuracyMeters = accuracy
        } else {
            runState.gpsAccuracyMeters = accuracy
        }
    }
}

/// Small wrapper over UIKit haptics, replacing Android's HapticHelper.
enum Haptics {
    static func tap() {
        UIImpactFeedbackGenerator(style: .heavy).impactOccurred()
    }
    static func save() {
        UINotificationFeedbackGenerator().notificationOccurred(.success)
    }
    static func countdownTick() {
        UIImpactFeedbackGenerator(style: .light).impactOccurred()
    }
}
