import SwiftUI

/// Past runs: share the .fit file or post it to Strava — port of Android's
/// HistoryActivity, including the per-run Strava button state machine
/// (Connect with Strava → POST TO STRAVA → UPLOADING… → POSTED ✓).
struct HistoryView: View {

    struct RunEntry: Identifiable {
        let id: String        // run timestamp string from the filename
        let state: RunState
        let fitURL: URL
    }

    @ObservedObject private var strava = StravaManager.shared
    @State private var runs: [RunEntry] = []
    @State private var uploading: Set<String> = []
    @State private var toast: String? = nil

    var body: some View {
        ZStack(alignment: .bottom) {
            Color.black.ignoresSafeArea()

            ScrollView {
                VStack(alignment: .leading, spacing: 10) {
                    Text("HISTORY")
                        .font(.system(size: 18, weight: .medium))
                        .kerning(3.6)
                        .foregroundColor(Color(hex: 0x666666))
                        .padding(.bottom, 6)

                    if runs.isEmpty {
                        Text("No runs yet.\nRecorded runs will appear here.")
                            .font(.system(size: 16))
                            .foregroundColor(Color(hex: 0x666666))
                            .frame(maxWidth: .infinity)
                            .multilineTextAlignment(.center)
                            .padding(.top, 48)
                    }

                    ForEach(runs) { run in
                        runCard(run)
                    }
                }
                .padding(16)
            }

            if let toast {
                Text(toast)
                    .font(.system(size: 14, weight: .medium))
                    .foregroundColor(.white)
                    .padding(.horizontal, 20)
                    .padding(.vertical, 12)
                    .background(Capsule().fill(Color(hex: 0x333333)))
                    .padding(.bottom, 24)
                    .transition(.opacity)
            }
        }
        .onAppear(perform: loadRuns)
    }

    // MARK: - card

    private func runCard(_ run: RunEntry) -> some View {
        let timestamp = run.state.breadcrumbs.first?.timestamp ?? 0
        let date = timestamp > 0
            ? Date(timeIntervalSince1970: Double(timestamp) / 1000)
                .formatted(.dateTime.weekday(.abbreviated).month(.abbreviated).day().year().hour().minute())
            : "Unknown Date"

        return VStack(alignment: .leading, spacing: 4) {
            Text(date)
                .font(.system(size: 12))
                .foregroundColor(Color(hex: 0x888888))
            HStack {
                Text("\(RunState.formatDistance(run.state.totalDistanceMeters)) km")
                    .font(.barlow(24))
                    .foregroundColor(.white)
                Spacer()
                Text(RunState.formatTime(run.state.totalElapsedMs))
                    .font(.barlow(24))
                    .foregroundColor(.white)
            }
            Text("\(RunState.formatPace(run.state.totalPaceSecPerKm)) /km")
                .font(.barlow(14))
                .foregroundColor(Color(hex: 0xFFD54F))

            HStack(spacing: 8) {
                Spacer()
                ShareLink(item: run.fitURL) {
                    Text("SHARE .FIT")
                        .font(.system(size: 13, weight: .medium))
                        .kerning(0.8)
                        .foregroundColor(Color(hex: 0xFFD54F))
                        .padding(.horizontal, 20)
                        .padding(.vertical, 10)
                        .overlay(Capsule().stroke(Color(hex: 0xFFD54F).opacity(0.23), lineWidth: 1.5))
                }
                if strava.isConnected {
                    stravaTextButton(run)
                }
            }
            .padding(.top, 12)

            if !strava.isConnected {
                // Official Strava-branded OAuth entry point (brand guidelines)
                Button { connectThenUpload(run) } label: {
                    Image("ConnectWithStrava")
                        .resizable()
                        .aspectRatio(contentMode: .fit)
                        .frame(height: 48)
                }
                .frame(maxWidth: .infinity, alignment: .trailing)
                .padding(.top, 8)
            }
        }
        .padding(18)
        .background(
            RoundedRectangle(cornerRadius: 20)
                .fill(Color(hex: 0x141414))
                .overlay(RoundedRectangle(cornerRadius: 20).stroke(Color(hex: 0x262626), lineWidth: 1))
        )
    }

    @ViewBuilder
    private func stravaTextButton(_ run: RunEntry) -> some View {
        let posted = strava.isPosted(run.id)
        let isUploading = uploading.contains(run.id)
        let label = posted ? "POSTED ✓" : (isUploading ? "UPLOADING…" : "POST TO STRAVA")
        let color = posted ? Color(hex: 0x2E7D32) : Color(hex: 0xFC4C02)

        Button { upload(run) } label: {
            Text(label)
                .font(.system(size: 13, weight: .medium))
                .kerning(0.8)
                .foregroundColor(.white)
                .padding(.horizontal, 20)
                .padding(.vertical, 10)
                .background(Capsule().fill(color))
                .opacity(isUploading ? 0.55 : 1)
        }
        .disabled(posted || isUploading)
    }

    // MARK: - actions

    private func loadRuns() {
        let docs = RunTrackingManager.documentsURL
        let files = (try? FileManager.default.contentsOfDirectory(at: docs, includingPropertiesForKeys: nil)) ?? []
        runs = files
            .filter { $0.lastPathComponent.hasPrefix("run_") && $0.pathExtension == "json" }
            .sorted { $0.lastPathComponent > $1.lastPathComponent }
            .compactMap { url in
                guard let data = try? Data(contentsOf: url),
                      let state = try? JSONDecoder().decode(RunState.self, from: data) else { return nil }
                let timestamp = url.deletingPathExtension().lastPathComponent
                    .replacingOccurrences(of: "run_", with: "")
                return RunEntry(
                    id: timestamp,
                    state: state,
                    fitURL: docs.appendingPathComponent("run_\(timestamp).fit")
                )
            }
    }

    private func connectThenUpload(_ run: RunEntry) {
        Task {
            do {
                let name = try await strava.connect()
                showToast("Connected to Strava\(name.map { " as \($0)" } ?? "")")
                upload(run) // finish the upload the user originally tapped
            } catch {
                showToast(error.localizedDescription)
            }
        }
    }

    private func upload(_ run: RunEntry) {
        guard !strava.isPosted(run.id), !uploading.contains(run.id) else { return }
        guard FileManager.default.fileExists(atPath: run.fitURL.path) else {
            showToast("FIT file not found")
            return
        }
        uploading.insert(run.id)
        Task {
            let result = await strava.uploadActivity(fitURL: run.fitURL, runTimestamp: run.id)
            uploading.remove(run.id)
            switch result {
            case .success: showToast("✓ Posted to Strava")
            case .duplicate(let message): showToast("✓ \(message)")
            case .failure(let message): showToast("Strava upload failed: \(message)")
            case .notConnected: showToast("Strava connection expired — tap again to reconnect")
            }
        }
    }

    private func showToast(_ message: String) {
        withAnimation { toast = message }
        Task {
            try? await Task.sleep(nanoseconds: 3_500_000_000)
            withAnimation { toast = nil }
        }
    }
}
