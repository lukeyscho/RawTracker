import SwiftUI
import MediaPlayer

// MARK: - View model: volume gestures + transient effects
// Port of the interaction logic in Android's MainActivity (dispatchKeyEvent,
// save countdown, lap flash, saved overlay).

@MainActor
final class MainViewModel: ObservableObject {

    let volume = VolumeButtonController()

    @Published var countdownDigit: Int? = nil
    @Published var showSavedOverlay = false
    @Published var savedCheckScale: CGFloat = 0.5
    @Published var savedOverlayOpacity: Double = 1
    @Published var lapFlash: Lap? = nil          // non-nil = gold flash showing this lap
    @Published var showPlayFlash = false         // "▶" for 2 s after start/resume

    private var startPhase: RunState.Phase = .idle
    private var isRunSaved = false
    private var countdownTask: Task<Void, Never>? = nil
    private var playFlashTask: Task<Void, Never>? = nil
    private var lapFlashTask: Task<Void, Never>? = nil
    private weak var tracker: RunTrackingManager?

    var countdownActive: Bool { countdownTask != nil }

    func bind(to tracker: RunTrackingManager) {
        guard self.tracker == nil else { return }
        self.tracker = tracker

        // Same gesture map as Android's dispatchKeyEvent
        volume.onUpPressBegan = { [weak self] in self?.upPressBegan() }
        volume.onUpReleased = { [weak self] heldMs in self?.upReleased(heldMs: heldMs) }
        volume.onDownPressed = { [weak self] in self?.tracker?.triggerLap() }
    }

    private func upPressBegan() {
        guard let tracker else { return }
        startPhase = tracker.runState.phase
        isRunSaved = false

        // Immediately pause if running, or start if idle
        if startPhase == .idle || startPhase == .running {
            tracker.toggleStartStop()
        }
        // Saving is a deliberate two-step gesture: pause first, then hold.
        // Holding mid-run only pauses — never saves.
        if startPhase == .paused {
            startSaveCountdown()
        }
    }

    private func upReleased(heldMs: Int64) {
        if countdownActive {
            countdownTask?.cancel()
            countdownTask = nil
            countdownDigit = nil
        }
        if !isRunSaved && heldMs < 500 && startPhase == .paused {
            tracker?.toggleStartStop() // quick tap while paused = resume
        }
    }

    private func startSaveCountdown() {
        countdownTask?.cancel()
        countdownTask = Task { [weak self] in
            guard let self else { return }
            defer {
                self.countdownDigit = nil
                self.countdownTask = nil
            }
            for i in stride(from: 5, through: 1, by: -1) {
                self.countdownDigit = i
                Haptics.countdownTick()
                try? await Task.sleep(nanoseconds: 1_000_000_000)
                if Task.isCancelled { return }
            }
            self.tracker?.finishAndSaveRun()
            self.isRunSaved = true
            self.triggerSavedConfirmation()
        }
    }

    private func triggerSavedConfirmation() {
        Task { [weak self] in
            guard let self else { return }
            // Shown instantly (no fade-in) so the resetting stats behind it
            // never flash through — same call as the Android overlay.
            self.savedOverlayOpacity = 1
            self.savedCheckScale = 0.5
            self.showSavedOverlay = true
            withAnimation(.spring(response: 0.4, dampingFraction: 0.55)) {
                self.savedCheckScale = 1
            }
            try? await Task.sleep(nanoseconds: 2_400_000_000)
            withAnimation(.easeOut(duration: 0.35)) {
                self.savedOverlayOpacity = 0
            }
            try? await Task.sleep(nanoseconds: 350_000_000)
            self.showSavedOverlay = false
        }
    }

    /// Called when the phase changes: drives the "▶" flash.
    func phaseChanged(to phase: RunState.Phase) {
        guard phase == .running else {
            showPlayFlash = false
            return
        }
        playFlashTask?.cancel()
        showPlayFlash = true
        playFlashTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 2_000_000_000)
            if !Task.isCancelled { self?.showPlayFlash = false }
        }
    }

    /// Called when lapIndex increases: gold summary flash for 5 s.
    func lapCompleted(_ lap: Lap?) {
        guard let lap else { return }
        lapFlashTask?.cancel()
        lapFlash = lap
        lapFlashTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 5_000_000_000)
            if !Task.isCancelled { self?.lapFlash = nil }
        }
    }
}

// MARK: - Main screen

struct MainView: View {
    @EnvironmentObject private var tracker: RunTrackingManager
    @StateObject private var vm = MainViewModel()
    @State private var showHistory = false
    @State private var lastLapIndex = 1

    private var s: RunState { tracker.runState }

    // Colorway logic ported from MainActivity.render()
    private var isGoldFlash: Bool { vm.lapFlash != nil }
    private var isWhiteBackground: Bool { s.phase == .paused || s.phase == .idle }
    private var background: Color {
        if isGoldFlash { return Color(hex: 0xFFD54F) }
        return isWhiteBackground ? .white : .black
    }
    private var primaryText: Color { isGoldFlash ? .black : (isWhiteBackground ? .black : .white) }
    private var secondaryText: Color {
        isGoldFlash ? .black : (isWhiteBackground ? .gray : Color(hex: 0x666666))
    }
    private var lapText: Color {
        if isGoldFlash { return .black }
        return isWhiteBackground ? Color(hex: 0xB8860B) : Color(hex: 0xFFD54F)
    }

    private var isGpsReady: Bool { (s.gpsAccuracyMeters ?? 100) <= 15 }
    private var accuracyText: String {
        "±\(s.gpsAccuracyMeters.map { String(Int($0)) } ?? "--")m"
    }

    var body: some View {
        ZStack {
            background.ignoresSafeArea()

            VStack(alignment: .leading, spacing: 0) {
                lapSection
                if s.phase == .idle || s.lapIndex > 1 { totalsSection }
                Spacer()
                if s.phase == .idle && !vm.countdownActive && !vm.showSavedOverlay {
                    idleHints
                    Spacer()
                }
                heartRateRow
                statusChip
                if s.phase == .idle && !vm.countdownActive && !vm.showSavedOverlay {
                    historyButton
                }
            }
            .padding(24)

            phaseSymbolOverlay
            if s.phase == .running { TouchLockOverlay() }
            if vm.showSavedOverlay { savedOverlay }

            // Hidden MPVolumeView: suppresses the system HUD + enables key capture
            VolumeButtonHost(controller: vm.volume)
                .frame(width: 1, height: 1)
                .allowsHitTesting(false)
        }
        .animation(.easeInOut(duration: 0.15), value: s.phase)
        .onAppear {
            vm.bind(to: tracker)
            tracker.requestPermissions()
            lastLapIndex = s.lapIndex
        }
        .onChange(of: s.phase) { phase in vm.phaseChanged(to: phase) }
        .onChange(of: s.lapIndex) { lapIndex in
            // A new run resets lapIndex to 1; follow it down so laps of the
            // next run still trigger the flash.
            if lapIndex < lastLapIndex { lastLapIndex = lapIndex }
            if lapIndex > lastLapIndex {
                vm.lapCompleted(s.completedLaps.last)
                lastLapIndex = lapIndex
            }
        }
        .sheet(isPresented: $showHistory) { HistoryView() }
    }

    // MARK: sections

    private var lapSection: some View {
        // During the gold flash the stats freeze on the completed lap
        let lap = vm.lapFlash
        let label = lap.map { "LAP \($0.index) DONE" } ?? "LAP \(s.lapIndex)"
        let distance = lap?.distanceMeters ?? s.lapDistanceMeters
        let elapsed = lap?.elapsedMs ?? s.lapElapsedMs
        let pace = lap.map { l in
            l.distanceMeters > 0 ? (Double(l.elapsedMs) / 1000) / (l.distanceMeters / 1000) : 0
        } ?? s.lapPaceSecPerKm

        return VStack(alignment: .leading, spacing: 0) {
            Text(label)
                .font(.system(size: 13, weight: .medium))
                .kerning(2.6)
                .foregroundColor(secondaryText)
            Text("\(RunState.formatDistance(distance)) km")
                .font(.barlow(distance >= 10_000 ? 56 : 72))
                .foregroundColor(lapText)
            HStack(alignment: .firstTextBaseline) {
                Text("\(RunState.formatPace(pace)) /km")
                    .font(.barlow(40))
                    .foregroundColor(lapText)
                Spacer()
                Text(RunState.formatTime(elapsed))
                    .font(.barlow(elapsed >= 3_600_000 ? 56 : 72))
                    .foregroundColor(lapText)
            }
        }
    }

    private var totalsSection: some View {
        VStack(alignment: .leading, spacing: 4) {
            Rectangle()
                .fill(isGoldFlash ? Color.black.opacity(0.2) : Color(hex: 0x222222))
                .frame(height: 1)
                .padding(.top, 20)
                .padding(.bottom, 12)
            Text("TOTAL")
                .font(.system(size: 13, weight: .medium))
                .kerning(2.6)
                .foregroundColor(secondaryText)
            HStack(spacing: 16) {
                Text("\(RunState.formatDistance(s.totalDistanceMeters)) km")
                Text(RunState.formatTime(s.totalElapsedMs))
                Text("\(RunState.formatPace(s.totalPaceSecPerKm)) /km")
            }
            .font(.barlow(24))
            .foregroundColor(primaryText)
        }
    }

    private var idleHints: some View {
        VStack(spacing: 14) {
            hintRow(key: "VOL ↑", label: "START · PAUSE · HOLD TO SAVE")
            hintRow(key: "VOL ↓", label: "LAP")
        }
        .frame(maxWidth: .infinity)
    }

    private func hintRow(key: String, label: String) -> some View {
        HStack(spacing: 12) {
            Text(key)
                .font(.system(size: 13, weight: .medium))
                .foregroundColor(.black)
                .padding(.horizontal, 12)
                .padding(.vertical, 5)
                .background(
                    RoundedRectangle(cornerRadius: 10)
                        .fill(Color(hex: 0xF2F2F2))
                        .overlay(RoundedRectangle(cornerRadius: 10).stroke(Color(hex: 0xD8D8D8), lineWidth: 1))
                )
            Text(label)
                .font(.system(size: 13, weight: .medium))
                .kerning(1)
                .foregroundColor(Color(hex: 0x666666))
        }
    }

    private var heartRateRow: some View {
        HStack(spacing: 10) {
            Text(heartRateText)
                .font(.barlow(heartRateIsNumeric ? 54 : 20))
                .foregroundColor(Color(hex: 0xEF5350))
            Image(systemName: "heart.fill")
                .font(.system(size: 16))
                .foregroundColor(Color(hex: 0xEF5350))
            Spacer()
            if s.phase == .idle && !vm.countdownActive && !vm.showSavedOverlay {
                Button {
                    if s.hrmConnectionState == .connected {
                        tracker.disconnectHeartRateMonitor()
                    } else {
                        tracker.connectHeartRateMonitor()
                    }
                } label: {
                    Text(s.hrmConnectionState == .connected ? "DISCONNECT HRM" : "PAIR HRM")
                        .font(.system(size: 14, weight: .medium))
                        .kerning(1.1)
                        .foregroundColor(.black)
                        .padding(.horizontal, 24)
                        .padding(.vertical, 10)
                        .overlay(Capsule().stroke(Color.black, lineWidth: 1.5))
                }
            }
        }
        .frame(height: 72)
    }

    private var heartRateText: String {
        switch s.hrmConnectionState {
        case .connected: return s.heartRateBpm.map(String.init) ?? "--"
        case .scanning: return "scanning…"
        case .connecting: return "connecting…"
        case .disconnected: return "--"
        }
    }

    private var heartRateIsNumeric: Bool {
        s.hrmConnectionState == .connected || s.hrmConnectionState == .disconnected
    }

    private var statusChip: some View {
        let text: String
        if vm.countdownActive {
            text = "HOLD TO SAVE..."
        } else {
            switch s.phase {
            case .running: text = "RECORDING · \(accuracyText)"
            case .idle: text = "\(isGpsReady ? "GPS READY" : "ACQUIRING GPS") · \(accuracyText)"
            case .paused: text = "PAUSED · \(accuracyText)"
            }
        }
        let chipColor: Color? = s.phase == .idle && !vm.countdownActive
            ? (isGpsReady ? Color(hex: 0x4CAF50) : Color(hex: 0xFFBF00))
            : nil

        return Text(text)
            .font(.system(size: 12, weight: .bold))
            .foregroundColor(chipColor != nil ? .black : secondaryText)
            .padding(.horizontal, 16)
            .padding(.vertical, 6)
            .background(Capsule().fill(chipColor ?? .clear))
            .frame(maxWidth: .infinity)
            .padding(.top, 8)
    }

    private var historyButton: some View {
        Button { showHistory = true } label: {
            Text("VIEW HISTORY")
                .font(.system(size: 14, weight: .medium))
                .kerning(1.1)
                .foregroundColor(.white)
                .frame(maxWidth: .infinity)
                .padding(.vertical, 14)
                .background(Capsule().fill(Color.black))
        }
        .padding(.top, 16)
    }

    @ViewBuilder
    private var phaseSymbolOverlay: some View {
        if let digit = vm.countdownDigit {
            Text(String(digit))
                .font(.system(size: 120, weight: .bold))
                .foregroundColor(isWhiteBackground ? .black : .white)
        } else if s.phase == .paused && !vm.showSavedOverlay {
            Text("Ⅱ")
                .font(.system(size: 120, weight: .bold))
                .foregroundColor(.black)
        } else if vm.showPlayFlash && s.phase == .running {
            Text("▶")
                .font(.system(size: 120, weight: .bold))
                .foregroundColor(.white)
        }
    }

    private var savedOverlay: some View {
        ZStack {
            Color.white.ignoresSafeArea()
            VStack(spacing: 28) {
                Text("✓")
                    .font(.system(size: 56, weight: .bold))
                    .foregroundColor(.white)
                    .frame(width: 104, height: 104)
                    .background(Circle().fill(Color(hex: 0x4CAF50)))
                    .scaleEffect(vm.savedCheckScale)
                Text("Saved")
                    .font(.system(size: 30, weight: .medium))
                    .foregroundColor(.black)
            }
        }
        .opacity(vm.savedOverlayOpacity)
        .zIndex(20)
    }
}

/// Consumes every touch while a run is active — port of Android's
/// TouchLockOverlay. Volume keys are unaffected.
struct TouchLockOverlay: View {
    var body: some View {
        Color.black.opacity(0.001)
            .ignoresSafeArea()
            .contentShape(Rectangle())
            .onTapGesture {}
            .gesture(DragGesture(minimumDistance: 0).onChanged { _ in })
    }
}

// MARK: - shared helpers

extension Font {
    /// Barlow SemiBold — the metrics numeral font shared with Android.
    static func barlow(_ size: CGFloat) -> Font {
        .custom("Barlow-SemiBold", size: size)
    }
}

extension Color {
    init(hex: UInt32) {
        self.init(
            red: Double((hex >> 16) & 0xFF) / 255,
            green: Double((hex >> 8) & 0xFF) / 255,
            blue: Double(hex & 0xFF) / 255
        )
    }
}
