import Foundation
import AuthenticationServices
import UIKit

/// Strava OAuth + activity upload — port of Android's `strava/StravaManager.kt`.
///
/// Flow:
///  1. Not connected → `connect()` opens Strava's login page in an
///     ASWebAuthenticationSession; the rawtracker://localhost redirect is
///     delivered back in-process (no app relaunch, unlike Android).
///  2. The code is exchanged for access/refresh tokens (UserDefaults).
///  3. `uploadActivity` posts the .fit file and polls until processed.
final class StravaManager: NSObject, ObservableObject {

    static let shared = StravaManager()

    enum UploadResult {
        case success
        case duplicate(String)
        case failure(String)
        case notConnected
    }

    enum ConnectError: LocalizedError {
        case missingCredentials
        case cancelled
        case missingScope
        case server(String)

        var errorDescription: String? {
            switch self {
            case .missingCredentials:
                return "Strava API credentials missing — set them in ios/Config/Secrets.xcconfig"
            case .cancelled:
                return "Strava connection cancelled"
            case .missingScope:
                return "Upload permission not granted — reconnect and keep \"Upload your activities\" checked"
            case .server(let message):
                return message
            }
        }
    }

    @Published private(set) var isConnected: Bool
    @Published private(set) var postedTimestamps: Set<String>

    private static let redirectURI = "rawtracker://localhost"
    private static let tokenURL = URL(string: "https://www.strava.com/oauth/token")!
    private static let uploadsURL = URL(string: "https://www.strava.com/api/v3/uploads")!
    private static let pollAttempts = 15
    private static let pollIntervalS: TimeInterval = 1.5
    private static let expiryMarginS: TimeInterval = 60

    private let defaults = UserDefaults.standard
    private var clientId: String { Self.infoValue("STRAVA_CLIENT_ID") }
    private var clientSecret: String { Self.infoValue("STRAVA_CLIENT_SECRET") }

    private static func infoValue(_ key: String) -> String {
        (Bundle.main.object(forInfoDictionaryKey: key) as? String) ?? ""
    }

    var hasCredentials: Bool {
        !clientId.isEmpty && clientId != "YOUR_CLIENT_ID"
    }

    var athleteName: String? {
        defaults.string(forKey: Keys.athleteName)
    }

    override private init() {
        isConnected = defaults.string(forKey: Keys.refreshToken) != nil
        postedTimestamps = Set(defaults.stringArray(forKey: Keys.postedRuns) ?? [])
        super.init()
    }

    func isPosted(_ runTimestamp: String) -> Bool {
        postedTimestamps.contains(runTimestamp)
    }

    private func markPosted(_ runTimestamp: String) {
        DispatchQueue.main.async {
            self.postedTimestamps.insert(runTimestamp)
            self.defaults.set(Array(self.postedTimestamps), forKey: Keys.postedRuns)
        }
    }

    func disconnect() {
        defaults.removeObject(forKey: Keys.accessToken)
        defaults.removeObject(forKey: Keys.refreshToken)
        defaults.removeObject(forKey: Keys.expiresAt)
        defaults.removeObject(forKey: Keys.athleteName)
        DispatchQueue.main.async { self.isConnected = false }
    }

    // MARK: - OAuth

    /// Runs the full browser OAuth round-trip and stores tokens.
    /// Returns the athlete name (if Strava provided one).
    @MainActor
    func connect() async throws -> String? {
        guard hasCredentials else { throw ConnectError.missingCredentials }

        var components = URLComponents(string: "https://www.strava.com/oauth/mobile/authorize")!
        components.queryItems = [
            URLQueryItem(name: "client_id", value: clientId),
            URLQueryItem(name: "redirect_uri", value: Self.redirectURI),
            URLQueryItem(name: "response_type", value: "code"),
            URLQueryItem(name: "approval_prompt", value: "auto"),
            URLQueryItem(name: "scope", value: "read,activity:write"),
        ]

        let callback: URL = try await withCheckedThrowingContinuation { continuation in
            let session = ASWebAuthenticationSession(
                url: components.url!,
                callbackURLScheme: "rawtracker"
            ) { url, error in
                if let url {
                    continuation.resume(returning: url)
                } else {
                    continuation.resume(throwing: ConnectError.cancelled)
                    _ = error
                }
            }
            session.presentationContextProvider = self
            session.start()
        }

        let items = URLComponents(url: callback, resolvingAgainstBaseURL: false)?.queryItems ?? []
        func query(_ name: String) -> String? { items.first { $0.name == name }?.value }

        if query("error") != nil { throw ConnectError.cancelled }
        guard let code = query("code") else { throw ConnectError.cancelled }
        guard (query("scope") ?? "").contains("activity:write") else { throw ConnectError.missingScope }

        try await exchangeCode(code)
        return athleteName
    }

    private func exchangeCode(_ code: String) async throws {
        let body = [
            "client_id": clientId,
            "client_secret": clientSecret,
            "code": code,
            "grant_type": "authorization_code",
        ]
        let (data, response) = try await URLSession.shared.data(for: Self.formRequest(url: Self.tokenURL, fields: body))
        guard let http = response as? HTTPURLResponse, http.statusCode == 200 else {
            throw ConnectError.server("Strava rejected the login")
        }
        let token = try JSONDecoder().decode(TokenResponse.self, from: data)
        storeTokens(token)
    }

    private func storeTokens(_ token: TokenResponse) {
        defaults.set(token.accessToken, forKey: Keys.accessToken)
        defaults.set(token.refreshToken, forKey: Keys.refreshToken)
        defaults.set(token.expiresAt, forKey: Keys.expiresAt)
        if let athlete = token.athlete {
            let name = [athlete.firstname, athlete.lastname].compactMap { $0 }.joined(separator: " ")
            defaults.set(name, forKey: Keys.athleteName)
        }
        DispatchQueue.main.async { self.isConnected = true }
    }

    /// Returns a non-expired access token, refreshing if needed; nil if not connected.
    private func validAccessToken() async -> String? {
        guard let refreshToken = defaults.string(forKey: Keys.refreshToken) else { return nil }
        let accessToken = defaults.string(forKey: Keys.accessToken)
        let expiresAt = defaults.double(forKey: Keys.expiresAt)
        let now = Date().timeIntervalSince1970
        if let accessToken, now < expiresAt - Self.expiryMarginS { return accessToken }

        let body = [
            "client_id": clientId,
            "client_secret": clientSecret,
            "grant_type": "refresh_token",
            "refresh_token": refreshToken,
        ]
        guard let (data, response) = try? await URLSession.shared.data(for: Self.formRequest(url: Self.tokenURL, fields: body)),
              let http = response as? HTTPURLResponse else { return nil }
        guard http.statusCode == 200 else {
            // Refresh token revoked (user deauthorized the app on Strava)
            if http.statusCode == 400 || http.statusCode == 401 { disconnect() }
            return nil
        }
        guard let token = try? JSONDecoder().decode(TokenResponse.self, from: data) else { return nil }
        storeTokens(token)
        return token.accessToken
    }

    // MARK: - upload

    /// Uploads a .fit file as a new Strava activity and waits for Strava to
    /// finish processing it. Marks the run as posted on success or duplicate.
    func uploadActivity(fitURL: URL, runTimestamp: String) async -> UploadResult {
        guard let accessToken = await validAccessToken() else { return .notConnected }
        guard let fitData = try? Data(contentsOf: fitURL) else {
            return .failure("FIT file not found")
        }

        // multipart/form-data: data_type, external_id, file
        let boundary = "rawtracker-\(UUID().uuidString)"
        var body = Data()
        func field(_ name: String, _ value: String) {
            body.append(Data("--\(boundary)\r\nContent-Disposition: form-data; name=\"\(name)\"\r\n\r\n\(value)\r\n".utf8))
        }
        field("data_type", "fit")
        field("external_id", fitURL.lastPathComponent)
        body.append(Data("--\(boundary)\r\nContent-Disposition: form-data; name=\"file\"; filename=\"\(fitURL.lastPathComponent)\"\r\nContent-Type: application/octet-stream\r\n\r\n".utf8))
        body.append(fitData)
        body.append(Data("\r\n--\(boundary)--\r\n".utf8))

        var request = URLRequest(url: Self.uploadsURL)
        request.httpMethod = "POST"
        request.setValue("Bearer \(accessToken)", forHTTPHeaderField: "Authorization")
        request.setValue("multipart/form-data; boundary=\(boundary)", forHTTPHeaderField: "Content-Type")
        request.httpBody = body

        guard let (data, response) = try? await URLSession.shared.data(for: request),
              let http = response as? HTTPURLResponse else {
            return .failure("Network error")
        }
        guard http.statusCode < 300 else {
            let status = try? JSONDecoder().decode(UploadStatus.self, from: data)
            switch http.statusCode {
            case 401: return .failure("Strava authorization expired — reconnect")
            case 403: return .failure("Missing upload permission — reconnect and allow uploads")
            default: return .failure(status?.error ?? "Upload failed (HTTP \(http.statusCode))")
            }
        }
        guard let started = try? JSONDecoder().decode(UploadStatus.self, from: data) else {
            return .failure("Unexpected response from Strava")
        }
        if let error = started.error { return .failure(error) }

        return await pollUpload(id: started.id, accessToken: accessToken, runTimestamp: runTimestamp)
    }

    /// Strava processes uploads asynchronously; poll until success or error.
    private func pollUpload(id: Int64, accessToken: String, runTimestamp: String) async -> UploadResult {
        for _ in 0..<Self.pollAttempts {
            try? await Task.sleep(nanoseconds: UInt64(Self.pollIntervalS * 1_000_000_000))
            var request = URLRequest(url: Self.uploadsURL.appendingPathComponent(String(id)))
            request.setValue("Bearer \(accessToken)", forHTTPHeaderField: "Authorization")
            guard let (data, response) = try? await URLSession.shared.data(for: request),
                  let http = response as? HTTPURLResponse, http.statusCode == 200,
                  let status = try? JSONDecoder().decode(UploadStatus.self, from: data) else {
                continue
            }
            if let error = status.error {
                if error.localizedCaseInsensitiveContains("duplicate") {
                    markPosted(runTimestamp)
                    return .duplicate("Already on Strava (duplicate)")
                }
                return .failure(error)
            }
            if status.activityId != nil {
                markPosted(runTimestamp)
                return .success
            }
        }
        // Strava accepted the file but processing outlived our polling
        // window; the activity will appear shortly — treat as posted.
        markPosted(runTimestamp)
        return .success
    }

    // MARK: - plumbing

    private static func formRequest(url: URL, fields: [String: String]) -> URLRequest {
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        request.httpBody = fields
            .map { "\($0.key)=\($0.value.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? $0.value)" }
            .joined(separator: "&")
            .data(using: .utf8)
        return request
    }

    private enum Keys {
        static let accessToken = "strava_access_token"
        static let refreshToken = "strava_refresh_token"
        static let expiresAt = "strava_expires_at"
        static let athleteName = "strava_athlete_name"
        static let postedRuns = "strava_posted_runs"
    }

    private struct TokenResponse: Decodable {
        let accessToken: String
        let refreshToken: String
        let expiresAt: Double
        let athlete: Athlete?

        enum CodingKeys: String, CodingKey {
            case accessToken = "access_token"
            case refreshToken = "refresh_token"
            case expiresAt = "expires_at"
            case athlete
        }

        struct Athlete: Decodable {
            let firstname: String?
            let lastname: String?
        }
    }

    private struct UploadStatus: Decodable {
        let id: Int64
        let error: String?
        let status: String?
        let activityId: Int64?

        enum CodingKeys: String, CodingKey {
            case id, error, status
            case activityId = "activity_id"
        }
    }
}

extension StravaManager: ASWebAuthenticationPresentationContextProviding {
    func presentationAnchor(for session: ASWebAuthenticationSession) -> ASPresentationAnchor {
        UIApplication.shared.connectedScenes
            .compactMap { ($0 as? UIWindowScene)?.keyWindow }
            .first ?? ASPresentationAnchor()
    }
}
