package com.lukeyscho.rawtracker.util

import com.lukeyscho.rawtracker.model.RunState
import com.garmin.fit.*
import java.io.File
import java.util.Date

object FitFileExporter {

    fun export(runState: RunState, file: File) {
        val encoder = FileEncoder(file, Fit.ProtocolVersion.V2_0)

        // File ID
        val fileIdMesg = FileIdMesg()
        fileIdMesg.type = com.garmin.fit.File.ACTIVITY
        fileIdMesg.manufacturer = Manufacturer.DEVELOPMENT
        fileIdMesg.product = 0
        fileIdMesg.serialNumber = 12345L
        encoder.write(fileIdMesg)

        // Activity
        val activityMesg = ActivityMesg()
        activityMesg.numSessions = 1
        activityMesg.type = Activity.MANUAL
        activityMesg.event = Event.ACTIVITY
        activityMesg.eventType = EventType.STOP
        encoder.write(activityMesg)

        // Session
        val sessionMesg = SessionMesg()
        sessionMesg.startTime = DateTime(Date(runState.breadcrumbs.firstOrNull()?.timestamp ?: System.currentTimeMillis()))
        sessionMesg.totalElapsedTime = runState.totalElapsedMs / 1000f
        sessionMesg.totalTimerTime = runState.totalElapsedMs / 1000f
        sessionMesg.totalDistance = runState.totalDistanceMeters.toFloat()
        sessionMesg.sport = Sport.RUNNING
        encoder.write(sessionMesg)

        // Records (Breadcrumbs)
        runState.breadcrumbs.forEach { breadcrumb ->
            val recordMesg = RecordMesg()
            recordMesg.timestamp = DateTime(Date(breadcrumb.timestamp))
            recordMesg.positionLat = (breadcrumb.latitude * (Math.pow(2.0, 31.0) / 180.0)).toInt()
            recordMesg.positionLong = (breadcrumb.longitude * (Math.pow(2.0, 31.0) / 180.0)).toInt()
            recordMesg.distance = breadcrumb.distanceMeters.toFloat()
            recordMesg.altitude = breadcrumb.altitude.toFloat()
            breadcrumb.heartRate?.let { recordMesg.heartRate = it.toShort() }
            encoder.write(recordMesg)
        }

        encoder.close()
    }
}
