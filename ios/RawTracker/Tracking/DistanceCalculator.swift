import CoreLocation

/// Converts a raw stream of location fixes into accumulated distance,
/// rejecting GPS jitter with three gates — direct port of Android's
/// `tracking/DistanceCalculator.kt`:
///
///  1. ACCURACY GATE     — discard fixes with horizontal accuracy worse than
///                         `maxAccuracyM` (or invalid, i.e. negative).
///  2. DISPLACEMENT GATE — discard movement smaller than a fraction of the
///                         reported accuracy, so distance doesn't creep
///                         while standing at a traffic light.
///  3. SPEED GATE        — discard fixes implying more than `maxSpeedMps`
///                         between consecutive points (multipath teleports).
///
/// Deliberately NOT a Kalman filter — gating at 1 Hz gives accurate
/// cumulative distance without smoothing lag and is trivially debuggable.
final class DistanceCalculator {

    private static let maxAccuracyM: CLLocationAccuracy = 20
    private static let maxSpeedMps = 12.5      // 45 km/h — nobody runs this
    private static let displacementFactor = 0.5 // move > 50% of accuracy to count
    private static let minDisplacementM = 1.5   // absolute floor

    private let lock = NSLock()
    private var lastAccepted: CLLocation?

    /// Total accepted distance in metres since reset().
    private(set) var totalMeters: Double = 0

    /// Feed a new raw fix. Returns the incremental metres accepted
    /// (0 if the fix was rejected or was the first anchor point).
    @discardableResult
    func addLocation(_ fix: CLLocation) -> Double {
        lock.lock(); defer { lock.unlock() }

        // Gate 1: accuracy (negative means invalid on iOS)
        guard fix.horizontalAccuracy > 0, fix.horizontalAccuracy <= Self.maxAccuracyM else {
            return 0
        }

        guard let prev = lastAccepted else {
            // First good fix becomes the anchor; contributes no distance.
            lastAccepted = fix
            return 0
        }

        let displacement = fix.distance(from: prev)
        let dtSec = fix.timestamp.timeIntervalSince(prev.timestamp)

        // Gate 3: speed (guard against dt == 0 from duplicate fixes)
        guard dtSec > 0 else { return 0 }
        if displacement / dtSec > Self.maxSpeedMps { return 0 }

        // Gate 2: displacement must exceed noise floor
        let noiseFloor = max(Self.minDisplacementM, fix.horizontalAccuracy * Self.displacementFactor)
        if displacement < noiseFloor {
            // Don't advance the anchor — otherwise slow real movement could
            // be swallowed one sub-threshold step at a time. But DO advance
            // it after a long stall so a stationary runner doesn't
            // accumulate a huge jump when they start again.
            if dtSec > 10 { lastAccepted = fix }
            return 0
        }

        totalMeters += displacement
        lastAccepted = fix
        return displacement
    }

    func reset() {
        lock.lock(); defer { lock.unlock() }
        lastAccepted = nil
        totalMeters = 0
    }

    /// Call when resuming from pause so the pause-gap doesn't count as distance.
    func dropAnchor() {
        lock.lock(); defer { lock.unlock() }
        lastAccepted = nil
    }

    /// Seed accumulated distance when resuming a journaled run after process
    /// death. Anchor stays nil so the recovery gap adds no distance.
    func restore(_ meters: Double) {
        lock.lock(); defer { lock.unlock() }
        totalMeters = meters
        lastAccepted = nil
    }
}
