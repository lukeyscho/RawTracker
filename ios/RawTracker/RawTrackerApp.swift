import SwiftUI

@main
struct RawTrackerApp: App {
    /// Source of truth for the run — the iOS counterpart of Android's
    /// RunTrackingService. App-lifetime singleton so tracking survives
    /// view teardown; background location keeps the process alive.
    @StateObject private var tracker = RunTrackingManager.shared

    var body: some Scene {
        WindowGroup {
            MainView()
                .environmentObject(tracker)
                .preferredColorScheme(.light)
                .statusBarHidden(tracker.runState.phase == .running)
        }
    }
}
