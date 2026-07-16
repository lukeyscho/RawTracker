package com.lukeyscho.rawtracker.tracking

import android.util.Log
import com.lukeyscho.rawtracker.model.Breadcrumb
import com.lukeyscho.rawtracker.model.Lap
import com.lukeyscho.rawtracker.model.RunState
import com.google.gson.Gson
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Write-ahead journal for the active run.
 *
 * Every accepted GPS fix, lap, pause and resume is appended as one JSON line
 * to active_run.jsonl the moment it happens, so the on-disk file is never
 * more than one fix behind reality. If the process is killed mid-run,
 * RunTrackingService rebuilds the run from this file via [recover].
 *
 * Durability: each line is flushed to the kernel immediately (survives
 * process death and crashes) and fsync'd every 30 s (survives power loss,
 * minus at most the last few seconds).
 *
 * The file deliberately does not end in ".json" so HistoryActivity's
 * listFiles filter never picks it up.
 */
class RunJournal(dir: File) {

    data class Recovered(
        val runState: RunState,
        val lapStartDistance: Double,
        val lastEventWallMs: Long
    )

    private val gson = Gson()
    private val file = File(dir, FILE_NAME)
    private var stream: FileOutputStream? = null

    /** Bumped by startNew so a deferred delete can't remove a newer run's journal. */
    private var generation = 0
    private var lastSyncMs = 0L

    // ------------------------------------------------------------- writing

    @Synchronized
    fun startNew(startedAtMs: Long) {
        generation++
        closeStream()
        file.delete()
        openStream(append = false)
        appendLine(Entry(type = TYPE_START, wallMs = startedAtMs))
    }

    /** Re-attach to an existing journal after a successful recovery. */
    @Synchronized
    fun openForAppend() {
        if (stream == null && file.exists()) openStream(append = true)
    }

    @Synchronized
    fun appendCrumb(crumb: Breadcrumb, totalElapsedMs: Long) {
        appendLine(
            Entry(
                type = TYPE_CRUMB, wallMs = crumb.timestamp,
                lat = crumb.latitude, lon = crumb.longitude, alt = crumb.altitude,
                hr = crumb.heartRate, dist = crumb.distanceMeters,
                totalElapsed = totalElapsedMs
            )
        )
    }

    @Synchronized
    fun appendLap(lap: Lap, totalDistance: Double, totalElapsedMs: Long) {
        appendLine(
            Entry(
                type = TYPE_LAP, wallMs = System.currentTimeMillis(),
                index = lap.index, lapDist = lap.distanceMeters, lapElapsed = lap.elapsedMs,
                totalDist = totalDistance, totalElapsed = totalElapsedMs
            )
        )
    }

    @Synchronized
    fun appendPause(totalElapsedMs: Long) {
        appendLine(Entry(type = TYPE_PAUSE, wallMs = System.currentTimeMillis(), totalElapsed = totalElapsedMs))
    }

    @Synchronized
    fun appendResume() {
        appendLine(Entry(type = TYPE_RESUME, wallMs = System.currentTimeMillis()))
    }

    /** Stop writing (e.g. run finished, save in flight). Returns the generation for [delete]. */
    @Synchronized
    fun close(): Int {
        closeStream()
        return generation
    }

    /**
     * Delete the journal once its run has been safely persisted. No-ops if a
     * newer run has started journaling since [close] was called.
     */
    @Synchronized
    fun delete(expectedGeneration: Int) {
        if (expectedGeneration != generation) return
        closeStream()
        file.delete()
    }

    private fun openStream(append: Boolean) {
        try {
            stream = FileOutputStream(file, append)
        } catch (e: IOException) {
            Log.e(TAG, "Cannot open journal — running without crash recovery", e)
            stream = null
        }
    }

    private fun closeStream() {
        try {
            stream?.close()
        } catch (e: IOException) {
            // ignore
        }
        stream = null
    }

    private fun appendLine(entry: Entry) {
        val s = stream ?: return
        try {
            s.write((gson.toJson(entry) + "\n").toByteArray())
            s.flush() // into the kernel — survives process death
            val now = System.currentTimeMillis()
            if (now - lastSyncMs > SYNC_INTERVAL_MS) {
                lastSyncMs = now
                s.fd.sync() // onto flash — survives power loss
            }
        } catch (e: IOException) {
            Log.e(TAG, "Journal write failed", e)
        }
    }

    // ------------------------------------------------------------ recovery

    /**
     * Rebuild the run recorded in the journal, or null if there is nothing
     * usable. Tolerates a truncated final line (crash mid-write).
     */
    @Synchronized
    fun recover(): Recovered? {
        if (!file.exists()) return null

        val crumbs = mutableListOf<Breadcrumb>()
        val laps = mutableListOf<Lap>()
        var paused = false
        var totalElapsed = 0L
        var totalDist = 0.0
        var lapAnchorElapsed = 0L
        var lapAnchorDist = 0.0
        var lastWallMs = 0L

        try {
            file.forEachLine { line ->
                val e = try {
                    gson.fromJson(line, Entry::class.java)
                } catch (ex: Exception) {
                    null // truncated/corrupt line — skip
                } ?: return@forEachLine
                lastWallMs = maxOf(lastWallMs, e.wallMs ?: 0L)
                when (e.type) {
                    TYPE_CRUMB -> {
                        val lat = e.lat ?: return@forEachLine
                        val lon = e.lon ?: return@forEachLine
                        crumbs.add(
                            Breadcrumb(
                                latitude = lat, longitude = lon,
                                altitude = e.alt ?: 0.0,
                                timestamp = e.wallMs ?: 0L,
                                heartRate = e.hr,
                                distanceMeters = e.dist ?: totalDist
                            )
                        )
                        totalDist = e.dist ?: totalDist
                        totalElapsed = e.totalElapsed ?: totalElapsed
                        paused = false // crumbs are only journaled while RUNNING
                    }
                    TYPE_LAP -> {
                        laps.add(Lap(e.index ?: (laps.size + 1), e.lapDist ?: 0.0, e.lapElapsed ?: 0L))
                        lapAnchorElapsed = e.totalElapsed ?: totalElapsed
                        lapAnchorDist = e.totalDist ?: totalDist
                    }
                    TYPE_PAUSE -> {
                        paused = true
                        totalElapsed = e.totalElapsed ?: totalElapsed
                    }
                    TYPE_RESUME -> paused = false
                }
            }
        } catch (ex: IOException) {
            Log.e(TAG, "Journal unreadable", ex)
            return null
        }

        if (crumbs.isEmpty()) {
            // Nothing worth recovering (run never got a GPS fix)
            closeStream()
            file.delete()
            return null
        }

        val state = RunState(
            phase = if (paused) RunState.Phase.PAUSED else RunState.Phase.RUNNING,
            totalDistanceMeters = totalDist,
            totalElapsedMs = totalElapsed,
            lapIndex = laps.size + 1,
            lapDistanceMeters = totalDist - lapAnchorDist,
            lapElapsedMs = totalElapsed - lapAnchorElapsed,
            completedLaps = laps,
            breadcrumbs = crumbs
        )
        return Recovered(state, lapAnchorDist, lastWallMs)
    }

    private data class Entry(
        val type: String? = null,
        val wallMs: Long? = null,
        // crumb
        val lat: Double? = null,
        val lon: Double? = null,
        val alt: Double? = null,
        val hr: Int? = null,
        val dist: Double? = null,
        // lap
        val index: Int? = null,
        val lapDist: Double? = null,
        val lapElapsed: Long? = null,
        val totalDist: Double? = null,
        // crumb + lap + pause
        val totalElapsed: Long? = null
    )

    companion object {
        private const val TAG = "RunJournal"
        private const val FILE_NAME = "active_run.jsonl"
        private const val SYNC_INTERVAL_MS = 30_000L
        private const val TYPE_START = "start"
        private const val TYPE_CRUMB = "crumb"
        private const val TYPE_LAP = "lap"
        private const val TYPE_PAUSE = "pause"
        private const val TYPE_RESUME = "resume"
    }
}
