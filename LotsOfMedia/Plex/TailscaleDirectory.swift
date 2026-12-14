import Foundation

/// Optional, read-only device lookup. The OAuth client is kept in this device's Keychain once it has
/// worked; the short-lived access token and the device list are never saved.
enum TailscaleDirectory {
    struct Device: Identifiable, Equatable, Sendable {
        let name: String
        let address: String
        var id: String { address }
    }

    struct Credentials: Codable, Equatable, Sendable {
        let clientID: String
        let secret: String
    }

    private static let savedKey = "tailscaleOAuthClient"

    /// The OAuth client last used successfully. Set to nil to forget it.
    static var saved: Credentials? {
        get { Keychain.data(for: savedKey).flatMap { try? JSONDecoder().decode(Credentials.self, from: $0) } }
        set { Keychain.set(newValue.flatMap { try? JSONEncoder().encode($0) }, for: savedKey) }
    }

    private struct Token: Decodable {
        let access_token: String
        let token_type: String?
        let scope: String?
    }

    private struct Directory: Decodable {
        struct Entry: Decodable {
            let name: String?
            let hostname: String?
            let addresses: [String]?
            let authorized: Bool?

            var displayName: String? {
                for value in [name, hostname].compactMap({ $0 }) {
                    let label = value.prefix { $0 != "." }.prefix(64)
                    let clean = label.components(separatedBy: .controlCharacters).joined()
                        .trimmingCharacters(in: .whitespacesAndNewlines)
                    if !clean.isEmpty { return clean }
                }
                return nil
            }
        }
        let devices: [Entry]
    }

    enum Failure: LocalizedError {
        case credentials, refused, unavailable, response
        var errorDescription: String? {
            switch self {
            case .credentials: return "Use a Tailscale OAuth client ID and its matching client secret."
            case .refused: return "Check the OAuth credentials and grant Devices Core read access."
            case .unavailable: return "Couldn’t reach Tailscale. Check your connection and try again."
            case .response: return "Tailscale didn’t return a valid device list. Please try again."
            }
        }
    }

    private final class DirectOnly: NSObject, URLSessionTaskDelegate {
        func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
            completionHandler(nil)
        }
    }

    private static let apiSession: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.urlCache = nil
        config.httpCookieStorage = nil
        config.urlCredentialStorage = nil
        config.timeoutIntervalForResource = 20
        return URLSession(configuration: config)
    }()

    static func devices(clientID: String, secret: String, session: URLSession = apiSession) async throws -> [Device] {
        try Task.checkCancellation()
        let id = clientID.trimmingCharacters(in: .whitespacesAndNewlines)
        let key = secret.trimmingCharacters(in: .whitespacesAndNewlines)
        func valid(_ text: String) -> Bool {
            !text.isEmpty && text.allSatisfy { $0.isASCII && ($0.isLetter || $0.isNumber || $0 == "-" || $0 == "_") }
        }
        guard valid(id), !id.hasPrefix("tskey-"), valid(key), key.hasPrefix("tskey-client-"),
              key.count > "tskey-client-".count else { throw Failure.credentials }

        func fetch<T: Decodable>(_ request: URLRequest) async throws -> T {
            try Task.checkCancellation()
            let pair: (Data, URLResponse)
            do { pair = try await session.data(for: request, delegate: DirectOnly()) }
            catch is CancellationError { throw CancellationError() }
            catch URLError.cancelled { throw CancellationError() }
            catch { throw Failure.unavailable }
            try Task.checkCancellation()
            guard let http = pair.1 as? HTTPURLResponse, http.url == request.url else { throw Failure.response }
            if [400, 401, 403].contains(http.statusCode) { throw Failure.refused }
            guard http.statusCode == 200, let value = try? JSONDecoder().decode(T.self, from: pair.0) else {
                throw Failure.response
            }
            return value
        }

        let scope = "devices:core:read"
        var auth = URLRequest(url: URL(string: "https://api.tailscale.com/api/v2/oauth/token")!)
        auth.httpMethod = "POST"
        auth.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        // id and key have only unreserved ASCII characters, never form delimiters.
        auth.httpBody = Data("grant_type=client_credentials&scope=devices%3Acore%3Aread&client_id=\(id)&client_secret=\(key)".utf8)
        let token: Token = try await fetch(auth)
        guard valid(token.access_token), (token.token_type ?? "Bearer").lowercased() == "bearer",
              (token.scope ?? scope) == scope else { throw Failure.refused }

        var list = URLRequest(url: URL(string: "https://api.tailscale.com/api/v2/tailnet/-/devices")!)
        list.setValue("Bearer " + token.access_token, forHTTPHeaderField: "Authorization")
        let directory: Directory = try await fetch(list)
        var seen: Set<String> = []
        var result: [Device] = []
        for item in directory.devices {
            try Task.checkCancellation()
            guard item.authorized != false, let address = item.addresses?.first(where: PlexDiscovery.isDeviceIP),
                  seen.insert(address).inserted else { continue }
            result.append(Device(name: item.displayName ?? address, address: address))
        }
        return result.sorted { $0.name.localizedStandardCompare($1.name) == .orderedAscending }
    }
}
