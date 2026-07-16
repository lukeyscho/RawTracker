package com.lukeyscho.rawtracker.model

import java.util.Locale

data class RunState(
    val phase: Phase = Phase.IDLE,
    val totalDistanceMeters: Double = 0.0,
    val totalElapsedMs: Long = 0L,
    val lapIndex: Int = 1,
    val lapDistanceMeters: Double = 0.0,
    val lapElapsedMs: Long = 0L,
    val completedLaps: List<Lap> = emptyList(),
    val heartRateBpm: Int? = null,
    val hrmConnectionState: HrmState = HrmState.DISCONNECTED,
    val hrmDeviceName: String? = null,
    val gpsAccuracyMeters: Float? = null,
    val breadcrumbs: List<Breadcrumb> = emptyList()
) {
    enum class Phase { IDLE, RUNNING, PAUSED }
    enum class HrmState { DISCONNECTED, SCANNING, CONNECTING, CONNECTED }

    val totalPaceSecPerKm: Double
        get() = if (totalDistanceMeters > 0) (totalElapsedMs / 1000.0) / (totalDistanceMeters / 1000.0) else 0.0

    val lapPaceSecPerKm: Double
        get() = if (lapDistanceMeters > 0) (lapElapsedMs / 1000.0) / (lapDistanceMeters / 1000.0) else 0.0

    companion object {
        fun formatDistance(meters: Double): String = String.format(Locale.US, "%.2f", meters / 1000.0)

        fun formatTime(ms: Long): String {
            val totalSeconds = ms / 1000
            val hours = totalSeconds / 3600
            val minutes = (totalSeconds % 3600) / 60
            val seconds = totalSeconds % 60
            return if (hours > 0) {
                String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
            } else {
                String.format(Locale.US, "%02d:%02d", minutes, seconds)
            }
        }

        fun formatPace(paceSecPerKm: Double): String {
            if (paceSecPerKm <= 0 || paceSecPerKm > 3600) return "--"
            val minutes = (paceSecPerKm / 60).toInt()
            val seconds = (paceSecPerKm % 60).toInt()
            return String.format(Locale.US, "%d:%02d", minutes, seconds)
        }
    }
}

data class Lap(
    val index: Int,
    val distanceMeters: Double,
    val elapsedMs: Long
)

data class Breadcrumb(
    val latitude: Double,
    val longitude: Double,
    val altitude: Double,
    val timestamp: Long, // System.currentTimeMillis()
    val heartRate: Int?,
    val distanceMeters: Double
)
