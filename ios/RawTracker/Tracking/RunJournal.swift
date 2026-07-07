import Foundation
import os.log

/// Write-ahead journal for the active run — Swift port of Android's
/// `tracking/RunJournal.kt`, using the same JSONL line schema so the format
/// is shared knowledge across both platforms.
///
/// Every accepted GPS fix, lap, pause and resume is appended as one JSON
/// line to active_run.jsonl the moment it happens. If the process dies
/// mid-run, `RunTrackingManager` rebuilds the run from this file.
///
/// Durability: each line is written to the file immediately (survives
/// process death) and F_FULLFSYNC'd every 30 s (survives power loss, minus
/// at most the last few seconds).
final class RunJournal {

    struct Recovered {
        let runState: RunState
        let lapStartDistance: Double
        let lastEventWallMs: Int64
    }

    private static let log = Logger(subsystem: "com.example.rawtracker", category: "RunJournal")
    private static let fileName = "active_run.jsonl"
    private static let syncIntervalMs: Int64 = 30_000

    private static let typeStart = "start"
    private static let typeCrumb = "crumb"
    private static let typeLap = "lap"
    private static let typePause = "pause"
    private static let typeResume = "resume"

    private let fileURL: URL
    private let lock = NSLock()
    private let encoder = JSONEncoder()
    private let decoder = JSONDecoder()
    private var handle: FileHandle?

    /// Bumped by startNew so a deferred delete can't remove a newer run's journal.
    private var generation = 0
    private var lastSyncMs: Int64 = 0

    init(directory: URL) {
        fileURL = directory.appendingPathComponent(Self.fileName)
    }

    // MARK: - writing

    func startNew(startedAtMs: Int64) {
        lock.lock(); defer { lock.unlock() }
        generation += 1
        closeHandle()
        try? FileManager.default.removeItem(at: fileURL)
        FileManager.default.createFile(atPath: fileURL.path, contents: nil)
        handle = try? FileHandle(forWritingTo: fileURL)
        appendLine(Entry(type: Self.typeStart, wallMs: startedAtMs))
    }

    /// Re-attach to an existing journal after a successful recovery.
    func openForAppend() {
        lock.lock(); defer { lock.unlock() }
        guard handle == nil, FileManager.default.fileExists(atPath: fileURL.path) else { return }
        handle = try? FileHandle(forWritingTo: fileURL)
        _ = try? handle?.seekToEnd()
    }

    func appendCrumb(_ crumb: Breadcrumb, totalElapsedMs: Int64) {
        lock.lock(); defer { lock.unlock() }
        appendLine(Entry(
            type: Self.typeCrumb, wallMs: crumb.timestamp,
            lat: crumb.latitude, lon: crumb.longitude, alt: crumb.altitude,
            hr: crumb.heartRate, dist: crumb.distanceMeters,
            totalElapsed: totalElapsedMs
        ))
    }

    func appendLap(_ lap: Lap, totalDistance: Double, totalElapsedMs: Int64) {
        lock.lock(); defer { lock.unlock() }
        appendLine(Entry(
            type: Self.typeLap, wallMs: Self.nowMs(),
            index: lap.index, lapDist: lap.distanceMeters, lapElapsed: lap.elapsedMs,
            totalDist: totalDistance, totalElapsed: totalElapsedMs
        ))
    }

    func appendPause(totalElapsedMs: Int64) {
        lock.lock(); defer { lock.unlock() }
        appendLine(Entry(type: Self.typePause, wallMs: Self.nowMs(), totalElapsed: totalElapsedMs))
    }

    func appendResume() {
        lock.lock(); defer { lock.unlock() }
        appendLine(Entry(type: Self.typeResume, wallMs: Self.nowMs()))
    }

    /// Stop writing (run finished, save in flight). Returns the generation for [delete].
    func close() -> Int {
        lock.lock(); defer { lock.unlock() }
        closeHandle()
        return generation
    }

    /// Delete the journal once its run has been safely persisted. No-ops if
    /// a newer run has started journaling since [close] was called.
    func delete(expectedGeneration: Int) {
        lock.lock(); defer { lock.unlock() }
        guard expectedGeneration == generation else { return }
        closeHandle()
        try? FileManager.default.removeItem(at: fileURL)
    }

    private func closeHandle() {
        try? handle?.close()
        handle = nil
    }

    private func appendLine(_ entry: Entry) {
        guard let handle else { return }
        guard var data = try? encoder.encode(entry) else { return }
        data.append(0x0A) // '\n'
        do {
            try handle.write(contentsOf: data) // into the file — survives process death
            let now = Self.nowMs()
            if now - lastSyncMs > Self.syncIntervalMs {
                lastSyncMs = now
                _ = fcntl(handle.fileDescriptor, F_FULLFSYNC) // onto flash — survives power loss
            }
        } catch {
            Self.log.error("Journal write failed: \(error.localizedDescription)")
        }
    }

    // MARK: - recovery

    /// Rebuild the run recorded in the journal, or nil if there is nothing
    /// usable. Tolerates a truncated final line (crash mid-write).
    func recover() -> Recovered? {
        lock.lock(); defer { lock.unlock() }
        guard let raw = try? String(contentsOf: fileURL, encoding: .utf8) else { return nil }

        var crumbs: [Breadcrumb] = []
        var laps: [Lap] = []
        var paused = false
        var totalElapsed: Int64 = 0
        var totalDist = 0.0
        var lapAnchorElapsed: Int64 = 0
        var lapAnchorDist = 0.0
        var lastWallMs: Int64 = 0

        for line in raw.split(separator: "\n") {
            guard let entry = try? decoder.decode(Entry.self, from: Data(line.utf8)) else {
                continue // truncated/corrupt line — skip
            }
            lastWallMs = max(lastWallMs, entry.wallMs ?? 0)
            switch entry.type {
            case Self.typeCrumb:
                guard let lat = entry.lat, let lon = entry.lon else { continue }
                crumbs.append(Breadcrumb(
                    latitude: lat, longitude: lon,
                    altitude: entry.alt ?? 0,
                    timestamp: entry.wallMs ?? 0,
                    heartRate: entry.hr,
                    distanceMeters: entry.dist ?? totalDist
                ))
                totalDist = entry.dist ?? totalDist
                totalElapsed = entry.totalElapsed ?? totalElapsed
                paused = false // crumbs are only journaled while RUNNING
            case Self.typeLap:
                laps.append(Lap(
                    index: entry.index ?? (laps.count + 1),
                    distanceMeters: entry.lapDist ?? 0,
                    elapsedMs: entry.lapElapsed ?? 0
                ))
                lapAnchorElapsed = entry.totalElapsed ?? totalElapsed
                lapAnchorDist = entry.totalDist ?? totalDist
            case Self.typePause:
                paused = true
                totalElapsed = entry.totalElapsed ?? totalElapsed
            case Self.typeResume:
                paused = false
            default:
                break
            }
        }

        if crumbs.isEmpty {
            // Nothing worth recovering (run never got a GPS fix)
            closeHandle()
            try? FileManager.default.removeItem(at: fileURL)
            return nil
        }

        var state = RunState()
        state.phase = paused ? .paused : .running
        state.totalDistanceMeters = totalDist
        state.totalElapsedMs = totalElapsed
        state.lapIndex = laps.count + 1
        state.lapDistanceMeters = totalDist - lapAnchorDist
        state.lapElapsedMs = totalElapsed - lapAnchorElapsed
        state.completedLaps = laps
        state.breadcrumbs = crumbs
        return Recovered(runState: state, lapStartDistance: lapAnchorDist, lastEventWallMs: lastWallMs)
    }

    private static func nowMs() -> Int64 {
        Int64(Date().timeIntervalSince1970 * 1000)
    }

    /// One journal line. All fields optional; JSONEncoder omits nils,
    /// matching the Android Gson output.
    private struct Entry: Codable {
        var type: String?
        var wallMs: Int64?
        // crumb
        var lat: Double?
        var lon: Double?
        var alt: Double?
        var hr: Int?
        var dist: Double?
        // lap
        var index: Int?
        var lapDist: Double?
        var lapElapsed: Int64?
        var totalDist: Double?
        // crumb + lap + pause
        var totalElapsed: Int64?
    }
}
