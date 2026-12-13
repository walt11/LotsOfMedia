import Foundation

/// Races every advertised connection for a server and picks the best one that
/// answers. Local direct connections win, then remote direct, then relay.
enum ConnectionResolver {
    struct Result { let uri: String; let rank: Int }
    /// How long a better (local or https) address may still answer after a worse one has.
    static let graceAfterFirstAnswer: Duration = .milliseconds(400)

    private struct Check {
        let id = UUID()
        let generation: Int
        let token: String?
        let connections: [PlexConnection]
        let task: Task<String, Error>
    }
    @MainActor private static var checks: [String: Check] = [:]

    /// Foreground UI, CarPlay and a stalled song can all need a route at once.
    @MainActor static func resolve(_ server: PlexServer) async throws -> String {
        let network = NetworkMonitor.shared
        guard network.isConnected else { throw URLError(.notConnectedToInternet) }
        let generation = network.pathGeneration
        let check: Check
        if let existing = checks[server.id], existing.generation == generation,
           existing.token == server.accessToken, existing.connections == server.connections {
            check = existing
        } else {
            checks[server.id]?.task.cancel()
            check = Check(generation: generation, token: server.accessToken, connections: server.connections,
                          task: Task { try await findEndpoint(for: server) })
            checks[server.id] = check
        }
        defer { if checks[server.id]?.id == check.id { checks[server.id] = nil } }
        let uri = try await check.task.value
        try Task.checkCancellation()
        guard generation == network.pathGeneration, network.isConnected else { throw CancellationError() }
        if let current = ServerDirectory.shared.server(id: server.id), current.accessToken == server.accessToken,
           current.connections == server.connections {
            ServerDirectory.shared.setEndpoint(uri, for: server.id)
        }
        return uri
    }

    /// Re-resolve only the original server and profile. A failed probe must not switch accounts.
    @MainActor static func playbackRoute(replacing api: PlexServerAPI) async throws -> PlexServerAPI {
        let directory = ServerDirectory.shared
        guard directory.authorizes(api), let server = directory.server(id: api.serverID) else {
            throw URLError(.userAuthenticationRequired)
        }
        let uri = try await resolve(server)
        guard directory.authorizes(api), let url = URL(string: uri) else {
            throw URLError(.userAuthenticationRequired)
        }
        return PlexServerAPI(baseURL: url, token: api.token, serverID: api.serverID)
    }

    private static func findEndpoint(for server: PlexServer) async throws -> String {
        var candidates = server.connections
        if let last = ServerDirectory.shared.endpointURI(for: server.id), !candidates.contains(where: { $0.uri == last }) {
            candidates.append(PlexConnection(uri: last, local: false, relay: false))
        }
        guard !candidates.isEmpty else { throw PlexError.noReachableConnection }

        enum Outcome { case answered(Result), failed, graceOver }
        let best: Result? = await withTaskGroup(of: Outcome.self) { group in
            let preferred = candidates.first { $0.addedByUser == true }
            for conn in candidates {
                group.addTask {
                    let pinned = conn.addedByUser == true
                    let skipID = server.isManual && !server.isJellyfin && !pinned
                    let ok = await probe(uri: conn.uri, timeout: conn.local ? 4 : 8,
                                         expectedID: skipID ? nil : server.clientIdentifier, requireID: pinned)
                    return ok ? .answered(Result(uri: conn.uri, rank: pinned ? -1 : conn.rank)) : .failed
                }
            }
            var best: Result?
            var graceStarted = false
            for await outcome in group {
                switch outcome {
                case .answered(let r):
                    if best == nil || r.rank < best!.rank { best = r }
                    if r.rank < 0 || (preferred == nil && r.rank <= 1) { group.cancelAll(); return best }
                    // One address works. Give a preferred one a moment, instead of waiting for
                    // every unreachable address (away from home) to time out.
                    if !graceStarted {
                        graceStarted = true
                        group.addTask { try? await Task.sleep(for: ConnectionResolver.graceAfterFirstAnswer); return .graceOver }
                    }
                case .graceOver:
                    group.cancelAll()
                    return best
                case .failed:
                    continue
                }
            }
            return best
        }
        guard let best else { throw PlexError.noReachableConnection }
        try Task.checkCancellation()
        return best.uri
    }

    /// `/identity` needs no sign-in, so the token isn't sent to an address not yet known to be this server.
    static func probe(uri: String, timeout: TimeInterval, expectedID: String?, requireID: Bool = false) async -> Bool {
        if let expectedID, expectedID.hasPrefix(JellyfinBridge.idPrefix) {
            return await probeJellyfin(uri: uri, timeout: timeout, expectedID: String(expectedID.dropFirst(JellyfinBridge.idPrefix.count)))
        }
        guard let url = URL(string: uri)?.appendingPathComponent("identity") else { return false }
        var req = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: timeout)
        PlexClient.headers(token: nil).forEach { req.setValue($1, forHTTPHeaderField: $0) }
        do {
            let (data, resp) = try await URLSession.shared.data(for: req)
            guard (resp as? HTTPURLResponse)?.statusCode == 200 else { return false }
            guard let expectedID else { return true }
            let container = try JSONDecoder().decode(PlexResponse.self, from: data).MediaContainer
            return container.machineIdentifier == expectedID || (!requireID && container.machineIdentifier == nil)
        } catch {
            return false
        }
    }

    /// A Jellyfin server answers its public info with its ID.
    static func probeJellyfin(uri: String, timeout: TimeInterval, expectedID: String) async -> Bool {
        guard let url = URL(string: uri + "/System/Info/Public") else { return false }
        do {
            let (data, resp) = try await URLSession.shared.data(for: JellyfinBridge.request(url, token: nil, timeout: timeout))
            guard (resp as? HTTPURLResponse)?.statusCode == 200 else { return false }
            let id = (try JSONSerialization.jsonObject(with: data) as? [String: Any])?["Id"] as? String
            return id == nil || id == expectedID
        } catch {
            return false
        }
    }

    /// Validates a manually-entered server URL and returns its identity.
    static func identify(uri: String, token: String?) async throws -> PlexContainer {
        guard let url = URL(string: uri)?.appendingPathComponent("identity") else { throw PlexError.invalidResponse }
        var req = URLRequest(url: url, timeoutInterval: 10)
        PlexClient.headers(token: token).forEach { req.setValue($1, forHTTPHeaderField: $0) }
        let (data, resp) = try await URLSession.shared.data(for: req)
        guard let http = resp as? HTTPURLResponse else { throw PlexError.invalidResponse }
        guard http.statusCode == 200 else { throw PlexError.http(http.statusCode, nil) }
        let identity = try JSONDecoder().decode(PlexResponse.self, from: data).MediaContainer
        // /identity is unauthenticated; confirm the token actually grants library access.
        var libReq = URLRequest(url: URL(string: uri)!.appendingPathComponent("library/sections"), timeoutInterval: 10)
        PlexClient.headers(token: token).forEach { libReq.setValue($1, forHTTPHeaderField: $0) }
        let (_, libResp) = try await URLSession.shared.data(for: libReq)
        if let code = (libResp as? HTTPURLResponse)?.statusCode, code != 200 { throw PlexError.http(code, nil) }
        return identity
    }
}
