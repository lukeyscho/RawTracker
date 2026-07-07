import Foundation
import AVFoundation
import MediaPlayer
import SwiftUI
import os.log

/// Turns the hardware volume keys into run controls — the iOS stand-in for
/// Android's `dispatchKeyEvent` handling in MainActivity.
///
/// iOS has no public volume-key API, so this uses the well-known
/// AVAudioSession workaround:
///  - KVO on `outputVolume` detects presses (up = increase, down = decrease)
///  - a hidden MPVolumeView (a) suppresses the system volume HUD and
///    (b) provides the slider used to snap volume back to 0.5 after every
///    press, so both directions always produce a delta — even at the rails
///  - held keys autorepeat volume changes, so a "hold" is synthesized from
///    events arriving in a tight cluster; a gap of `releaseGapMs` ends it
///
/// Known limitations (accepted by design — this build is for sideloading,
/// not App Store review):
///  - events only arrive while the app is foreground with the screen on
///    (the app keeps the screen awake during runs, so this matches usage)
///  - media volume is pinned to 50% while the app is open
final class VolumeButtonController: NSObject, ObservableObject {

    /// Fired once when a volume-up press begins (Android ACTION_DOWN, repeatCount 0).
    var onUpPressBegan: (() -> Void)?
    /// Fired when the up press ends; heldMs is the full press duration
    /// (Android ACTION_UP). Approximate to within `releaseGapMs`.
    var onUpReleased: ((_ heldMs: Int64) -> Void)?
    /// Fired once per volume-down press (Android ACTION_UP for VOLUME_DOWN).
    var onDownPressed: (() -> Void)?

    private static let log = Logger(subsystem: "com.example.rawtracker", category: "VolumeButtons")
    private static let neutralVolume: Float = 0.5
    /// Autorepeat events while held arrive every ~100–300 ms; a gap longer
    /// than this means the button was released.
    private static let releaseGapMs: Int64 = 600

    private let session = AVAudioSession.sharedInstance()
    private var observation: NSKeyValueObservation?
    private weak var volumeSlider: UISlider?

    private var lastVolume: Float = VolumeButtonController.neutralVolume
    private var suppressEvents = false

    private var upPressStartMs: Int64 = 0
    private var lastDownEventMs: Int64 = 0
    private var releaseWork: DispatchWorkItem?

    // MARK: - lifecycle

    func start(with volumeView: MPVolumeView) {
        volumeSlider = volumeView.subviews.compactMap { $0 as? UISlider }.first
        do {
            try session.setCategory(.ambient, options: [.mixWithOthers])
            try session.setActive(true)
        } catch {
            Self.log.error("AVAudioSession activation failed: \(error.localizedDescription)")
        }
        lastVolume = session.outputVolume
        observation = session.observe(\.outputVolume, options: [.new]) { [weak self] _, change in
            guard let newValue = change.newValue else { return }
            DispatchQueue.main.async { self?.handleVolumeChange(newValue) }
        }
        // Snap to neutral so the first press registers in either direction
        resetVolume()

        // The session deactivates on interruptions (calls, Siri) and some
        // app switches; reactivate whenever we return to the foreground.
        NotificationCenter.default.addObserver(
            self, selector: #selector(reactivate),
            name: UIApplication.didBecomeActiveNotification, object: nil
        )
    }

    func stop() {
        observation?.invalidate()
        observation = nil
        NotificationCenter.default.removeObserver(self)
    }

    @objc private func reactivate() {
        try? session.setActive(true)
        resetVolume()
    }

    // MARK: - press synthesis

    private func handleVolumeChange(_ newValue: Float) {
        if suppressEvents {
            // Our own programmatic reset echoing back through KVO
            suppressEvents = false
            lastVolume = newValue
            return
        }
        guard abs(newValue - lastVolume) > 0.001 else { return }
        let isUp = newValue > lastVolume
        lastVolume = newValue
        resetVolume()

        if isUp {
            handleUpEvent()
        } else {
            handleDownEvent()
        }
    }

    private func handleUpEvent() {
        let now = Self.nowMs()
        if upPressStartMs == 0 {
            upPressStartMs = now
            onUpPressBegan?()
        }
        // (Re)arm the release detector: no autorepeat within the gap = released
        releaseWork?.cancel()
        let work = DispatchWorkItem { [weak self] in
            guard let self, self.upPressStartMs != 0 else { return }
            let held = Self.nowMs() - self.upPressStartMs
            self.upPressStartMs = 0
            self.onUpReleased?(held)
        }
        releaseWork = work
        DispatchQueue.main.asyncAfter(
            deadline: .now() + Double(Self.releaseGapMs) / 1000.0, execute: work
        )
    }

    private func handleDownEvent() {
        let now = Self.nowMs()
        // Collapse autorepeat clusters into a single lap press
        guard now - lastDownEventMs > Self.releaseGapMs else {
            lastDownEventMs = now
            return
        }
        lastDownEventMs = now
        onDownPressed?()
    }

    private func resetVolume() {
        guard let slider = volumeSlider else { return }
        guard abs(slider.value - Self.neutralVolume) > 0.001 else { return }
        suppressEvents = true
        slider.value = Self.neutralVolume
    }

    private static func nowMs() -> Int64 {
        Int64(Date().timeIntervalSince1970 * 1000)
    }
}

/// Hosts the hidden MPVolumeView in the SwiftUI hierarchy. Its presence in
/// the window is what suppresses the system volume HUD, and it supplies the
/// slider the controller uses to reset the volume between presses.
struct VolumeButtonHost: UIViewRepresentable {
    let controller: VolumeButtonController

    func makeUIView(context: Context) -> MPVolumeView {
        let view = MPVolumeView(frame: CGRect(x: 0, y: 0, width: 1, height: 1))
        view.alpha = 0.0001 // must not be fully hidden or iOS shows the HUD
        view.clipsToBounds = true
        DispatchQueue.main.async {
            controller.start(with: view)
        }
        return view
    }

    func updateUIView(_ uiView: MPVolumeView, context: Context) {}

    static func dismantleUIView(_ uiView: MPVolumeView, coordinator: ()) {}
}
