import Foundation
import FITSwiftSDK

/// Encodes a finished run as a Garmin .fit activity file — port of Android's
/// `util/FitFileExporter.kt`, producing the same message structure
/// (FileId → Activity → Session → Records) so files from both platforms are
/// interchangeable for Strava and other consumers.
enum FitFileExporter {

    static func export(runState: RunState, to url: URL) throws {
        let encoder = Encoder()

        // File ID
        let fileIdMesg = FileIdMesg()
        try fileIdMesg.setType(.activity)
        try fileIdMesg.setManufacturer(.development)
        try fileIdMesg.setProduct(0)
        try fileIdMesg.setSerialNumber(12345)
        encoder.write(mesg: fileIdMesg)

        // Activity
        let activityMesg = ActivityMesg()
        try activityMesg.setNumSessions(1)
        try activityMesg.setType(.manual)
        try activityMesg.setEvent(.activity)
        try activityMesg.setEventType(.stop)
        encoder.write(mesg: activityMesg)

        // Session
        let startMs = runState.breadcrumbs.first?.timestamp
            ?? Int64(Date().timeIntervalSince1970 * 1000)
        let sessionMesg = SessionMesg()
        try sessionMesg.setStartTime(DateTime(date: Date(timeIntervalSince1970: Double(startMs) / 1000)))
        try sessionMesg.setTotalElapsedTime(Double(runState.totalElapsedMs) / 1000.0)
        try sessionMesg.setTotalTimerTime(Double(runState.totalElapsedMs) / 1000.0)
        try sessionMesg.setTotalDistance(runState.totalDistanceMeters)
        try sessionMesg.setSport(.running)
        encoder.write(mesg: sessionMesg)

        // Records (breadcrumbs) — lat/lon in FIT semicircles: deg * 2^31 / 180
        let semicirclesPerDegree = pow(2.0, 31.0) / 180.0
        for crumb in runState.breadcrumbs {
            let recordMesg = RecordMesg()
            try recordMesg.setTimestamp(DateTime(date: Date(timeIntervalSince1970: Double(crumb.timestamp) / 1000)))
            try recordMesg.setPositionLat(Int32(crumb.latitude * semicirclesPerDegree))
            try recordMesg.setPositionLong(Int32(crumb.longitude * semicirclesPerDegree))
            try recordMesg.setDistance(crumb.distanceMeters)
            try recordMesg.setAltitude(crumb.altitude)
            if let hr = crumb.heartRate, hr > 0, hr <= 255 {
                try recordMesg.setHeartRate(UInt8(hr))
            }
            encoder.write(mesg: recordMesg)
        }

        try encoder.close().write(to: url, options: .atomic)
    }
}
