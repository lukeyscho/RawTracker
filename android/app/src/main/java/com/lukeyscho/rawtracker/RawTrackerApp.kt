package com.lukeyscho.rawtracker

import android.app.Application

/**
 * Application class — declared in AndroidManifest.xml as android:name=".RunTrackerApp"
 *
 * Kept intentionally minimal. Its main job is to exist so the manifest
 * reference resolves. Add any app-wide initialisation here if needed later
 * (e.g. a logging library, crash reporter, etc.).
 */
class RawTrackerApp : Application() {

    override fun onCreate() {
        super.onCreate()
        // Nothing needed here for now — all state lives in RunTrackingService.
    }
}
