package com.lukeyscho.rawtracker.tracking

import android.location.Location

/**
 * Converts a raw stream of Location fixes into accumulated distance,
 * rejecting GPS jitter with three gates:
 *
 *  1. ACCURACY GATE   — discard fixes whose horizontal accuracy is worse
 *                       than MAX_ACCURACY_M. Under bridges / at start-up
 *                       the Pixel will happily report 50m+ accuracy fixes
 *                       that scatter wildly.
 *
 *  2. DISPLACEMENT GATE — discard movement smaller than a fraction of the
 *                       reported accuracy. This is what stops distance
 *                       from "creeping" while you stand still at a
 *                       traffic light: a 3m drift on a 10m-accuracy fix
 *                       is noise, not motion.
 *
 *  3. SPEED GATE      — discard fixes implying > MAX_SPEED_MPS between
 *                       consecutive points (teleport glitches, multipath
 *                       reflections off buildings).
 *
 * Deliberately NOT a Kalman filter: for running, gating + the 1 Hz update
 * rate gives accurate cumulative distance without smoothing lag, and it's
 * trivially debuggable.
 */
class DistanceCalculator {

    companion object {
        private const val MAX_ACCURACY_M = 20f
        private const val MAX_SPEED_MPS = 12.5f        // 45 km/h — nobody runs this
        private const val DISPLACEMENT_FACTOR = 0.5f   // move > 50% of accuracy to count
        private const val MIN_DISPLACEMENT_M = 1.5f    // absolute floor
    }

    private var lastAccepted: Location? = null

    /** Total accepted distance in metres since reset(). */
    var totalMeters: Double = 0.0
        private set

    /**
     * Feed a new raw fix. Returns the incremental metres accepted
     * (0.0 if the fix was rejected or was the first anchor point).
     */
    @Synchronized
    fun addLocation(fix: Location): Double {
        // Gate 1: accuracy
        if (!fix.hasAccuracy() || fix.accuracy > MAX_ACCURACY_M) return 0.0

        val prev = lastAccepted
        if (prev == null) {
            // First good fix becomes the anchor; contributes no distance.
            lastAccepted = fix
            return 0.0
        }

        val displacement = prev.distanceTo(fix)
        val dtSec = (fix.elapsedRealtimeNanos - prev.elapsedRealtimeNanos) / 1e9

        // Gate 3: speed (guard against dt == 0 from duplicate fixes)
        if (dtSec <= 0.0) return 0.0
        if (displacement / dtSec > MAX_SPEED_MPS) return 0.0

        // Gate 2: displacement must exceed noise floor
        val noiseFloor = maxOf(MIN_DISPLACEMENT_M, fix.accuracy * DISPLACEMENT_FACTOR)
        if (displacement < noiseFloor) {
            // Don't advance the anchor — otherwise slow real movement
            // could be swallowed one sub-threshold step at a time.
            // But DO advance it if we've been "stuck" a long time so a
            // genuinely stationary runner doesn't accumulate a huge jump
            // when they start again.
            if (dtSec > 10.0) lastAccepted = fix
            return 0.0
        }

        totalMeters += displacement
        lastAccepted = fix
        return displacement.toDouble()
    }

    @Synchronized
    fun reset() {
        lastAccepted = null
        totalMeters = 0.0
    }

    /**
     * Seed the accumulated distance when resuming a journaled run after
     * process death. Anchor stays null so the recovery gap adds no distance.
     */
    @Synchronized
    fun restore(meters: Double) {
        totalMeters = meters
        lastAccepted = null
    }

    /** Call when resuming from pause so the pause-gap doesn't count as distance. */
    @Synchronized
    fun dropAnchor() {
        lastAccepted = null
    }
}