import Foundation

/// The run's full state — Swift port of Android's `model/RunState.kt`.
/// Codable field names match the Android Gson output so saved-run JSON is
/// format-compatible across platforms.
struct RunState: Codable, Equatable {

    enum Phase: String, Codable {
        case idle = "IDLE"
        case running = "RUNNING"
        case paused = "PAUSED"
    }

    enum HrmState: String, Codable {
        case disconnected = "DISCONNECTED"
        case scanning = "SCANNING"
        case connecting = "CONNECTING"
        case connected = "CONNECTED"
    }

    var phase: Phase = .idle
    var totalDistanceMeters: Double = 0
    var totalElapsedMs: Int64 = 0
    var lapIndex: Int = 1
    var lapDistanceMeters: Double = 0
    var lapElapsedMs: Int64 = 0
    var completedLaps: [Lap] = []
    var heartRateBpm: Int? = nil
    var hrmConnectionState: HrmState = .disconnected
    var hrmDeviceName: String? = nil
    var gpsAccuracyMeters: Double? = nil
    var breadcrumbs: [Breadcrumb] = []

    var totalPaceSecPerKm: Double {
        totalDistanceMeters > 0
            ? (Double(totalElapsedMs) / 1000.0) / (totalDistanceMeters / 1000.0)
            : 0
    }

    var lapPaceSecPerKm: Double {
        lapDistanceMeters > 0
            ? (Double(lapElapsedMs) / 1000.0) / (lapDistanceMeters / 1000.0)
            : 0
    }

    // MARK: formatting (same output as the Android companion object)

    static func formatDistance(_ meters: Double) -> String {
        String(format: "%.2f", meters / 1000.0)
    }

    static func formatTime(_ ms: Int64) -> String {
        let totalSeconds = ms / 1000
        let hours = totalSeconds / 3600
        let minutes = (totalSeconds % 3600) / 60
        let seconds = totalSeconds % 60
        return hours > 0
            ? String(format: "%d:%02d:%02d", hours, minutes, seconds)
            : String(format: "%02d:%02d", minutes, seconds)
    }

    static func formatPace(_ paceSecPerKm: Double) -> String {
        if paceSecPerKm <= 0 || paceSecPerKm > 3600 { return "--" }
        let minutes = Int(paceSecPerKm / 60)
        let seconds = Int(paceSecPerKm.truncatingRemainder(dividingBy: 60))
        return String(format: "%d:%02d", minutes, seconds)
    }
}

struct Lap: Codable, Equatable {
    let index: Int
    let distanceMeters: Double
    let elapsedMs: Int64
}

struct Breadcrumb: Codable, Equatable {
    let latitude: Double
    let longitude: Double
    let altitude: Double
    /// Wall-clock epoch milliseconds (matches Android's System.currentTimeMillis()).
    let timestamp: Int64
    let heartRate: Int?
    let distanceMeters: Double
}
