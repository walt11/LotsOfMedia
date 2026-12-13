import Foundation

/// A numeric address in the shared IPv4 range is not proof that a VPN is running.
/// Only remember it after Plex identifies itself and returns a live library response.
struct PlexRoute {
    let server: PlexServer
    let api: PlexServerAPI
    let sections: [PlexDirectory]

    static func isTailscaleIP(_ url: URL?) -> Bool {
        guard let host = url?.host else { return false }
        let parts = host.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 4, parts.allSatisfy({ UInt8($0) != nil }),
              parts[0] == "100", let second = UInt8(parts[1]) else { return false }
        return (64...127).contains(second)
    }

    /// Whether what the user typed or chose is a Tailscale address or MagicDNS name.
    static func isTailscaleEntry(_ address: String) -> Bool {
        guard let url = try? baseURL(address) else { return false }
        return isTailscaleIP(url) || url.host?.lowercased().hasSuffix(".ts.net") == true
    }

    /// A full web address typed without a port means the web's own port (a reverse proxy), not Plex's
    /// 32400. Plain HTTP to an IP address, a short name or a MagicDNS name still means Plex itself.
    static func keepingWebPort(_ address: String) -> String {
        let raw = address.trimmingCharacters(in: .whitespacesAndNewlines)
        guard var parts = URLComponents(string: raw), parts.port == nil,
              let host = parts.host?.lowercased(), !host.isEmpty else { return address }
        switch parts.scheme?.lowercased() {
        case "https": parts.port = 443
        case "http" where host.contains(".") && host.contains(where: \.isLetter) && !host.contains(":") && !host.hasSuffix(".ts.net"):
            parts.port = 80
        default: return address
        }
        return parts.string ?? address
    }

    static func baseURL(_ address: String) throws -> URL {
        var raw = address.trimmingCharacters(in: .whitespacesAndNewlines)
        if !raw.contains("://") { raw = "http://" + raw }
        guard var parts = URLComponents(string: raw), let scheme = parts.scheme?.lowercased(),
              ["http", "https"].contains(scheme), let host = parts.host, !host.isEmpty,
              parts.user == nil, parts.password == nil, parts.query == nil, parts.fragment == nil,
              (1...65535).contains(parts.port ?? 32400) else {
            throw PlexError.unsupported("Enter the server address and port without a password or web link.")
        }
        parts.scheme = scheme
        if parts.port == nil { parts.port = 32400 }
        while parts.path.hasSuffix("/") { parts.path.removeLast() }
        if parts.path == "/web" { parts.path = "" }
        guard let url = parts.url else { throw PlexError.invalidResponse }
        return url
    }

    /// A numeric Tailscale route must answer directly. Keep normal proxy
    /// redirects working for servers added with their regular web address.
    final class DirectOnly: NSObject, URLSessionTaskDelegate {
        func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
            completionHandler(nil)
        }
    }

    static func verify(address: String, explicitToken: String?, accountToken: String?, servers: [PlexServer],
                       expectedID: String? = nil, session: URLSession = .shared) async throws -> PlexRoute {
        let url = try baseURL(address)
        let sharedIP = isTailscaleIP(url)
        func read(_ path: String, token: String?) async throws -> PlexContainer {
            var request = URLRequest(url: url.appendingPathComponent(path), cachePolicy: .reloadIgnoringLocalCacheData,
                                     timeoutInterval: 10)
            PlexClient.headers(token: token).forEach { request.setValue($1, forHTTPHeaderField: $0) }
            let (data, response) = try await session.data(for: request, delegate: sharedIP ? DirectOnly() : nil)
            guard let http = response as? HTTPURLResponse else { throw PlexError.invalidResponse }
            guard http.statusCode == 200 else { throw PlexError.http(http.statusCode, nil) }
            return try JSONDecoder().decode(PlexResponse.self, from: data).MediaContainer
        }

        let supplied = explicitToken?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let originalToken = supplied.isEmpty ? accountToken : supplied
        let identity = try await read("identity", token: sharedIP ? nil : originalToken)
        let id = identity.machineIdentifier ?? (sharedIP ? "" : url.absoluteString)
        guard !id.isEmpty, !id.hasPrefix(JellyfinBridge.idPrefix) else {
            throw PlexError.unsupported("This address did not return a Plex server ID. Check the address and port.")
        }
        if let expectedID, expectedID != id {
            throw PlexError.unsupported("This address now belongs to a different Plex server. Scan again.")
        }
        let known = servers.first { $0.id == id }
        // Never send a general account token to an unrecognized shared-network IP.
        let fallback = sharedIP && known == nil ? nil : accountToken
        let token = supplied.isEmpty ? (known?.accessToken ?? fallback) : supplied
        try Task.checkCancellation()
        let library: PlexContainer
        do {
            library = try await read("library/sections", token: token)
        } catch PlexError.http(let status, _) where sharedIP && known == nil && token == nil && [401, 403].contains(status) {
            throw PlexError.unsupported("Plex answered. Sign in and refresh the server list, then add this address again.")
        }
        if sharedIP, let returnedID = library.machineIdentifier, returnedID != id { throw PlexError.invalidResponse }
        var server = known ?? PlexServer(name: identity.friendlyName ?? url.host ?? "Plex Server",
                                         clientIdentifier: id, accessToken: token, owned: true,
                                         connections: [], isManual: true)
        let uri = url.absoluteString
        var route = PlexConnection(uri: uri, local: AppStateLocality.looksLocal(uri), relay: false)
        if sharedIP { route.addedByUser = true }
        server.connections = [route] + server.connections.filter { $0.uri != uri && $0.addedByUser != true }
        server.accessToken = token
        return PlexRoute(server: server, api: PlexServerAPI(baseURL: url, token: token, serverID: id),
                           sections: library.directories)
    }
}
