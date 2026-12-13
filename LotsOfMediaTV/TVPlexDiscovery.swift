import Foundation
import Darwin

/// Collect only addresses associated with a Plex server. Tailscale does not
/// carry Plex's LAN discovery broadcasts. Never enumerate the shared subnet.
enum TVPlexDiscovery {
    struct Match: Identifiable, Hashable, Sendable {
        let name: String
        let url: URL
        let serverID: String
        var id: String { url.absoluteString }
    }

    static func isDeviceIP(_ host: String) -> Bool {
        let parts = host.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 4, parts[0] == "100", let second = UInt8(parts[1]),
              (64...127).contains(second), parts.allSatisfy({ UInt8($0).map(String.init) == String($0) })
        else { return false }
        // Tailscale reserves internal services, Quad100, tshello and ChromeOS.
        return !host.hasPrefix("100.100.0.") && !host.hasPrefix("100.100.100.") &&
            !host.hasPrefix("100.115.92.") && !host.hasPrefix("100.115.93.") && host != "100.101.102.103"
    }

    private static func numericHost(_ raw: String) -> String? {
        if isDeviceIP(raw) { return raw }
        guard raw.lowercased().hasSuffix(".plex.direct"), let label = raw.split(separator: ".").first else { return nil }
        let ip = label.replacingOccurrences(of: "-", with: ".")
        return isDeviceIP(ip) ? ip : nil
    }

    private static func deviceName(_ name: String) -> String? {
        let normalized = name.lowercased().split { !($0.isASCII && ($0.isLetter || $0.isNumber)) }
            .joined(separator: "-")
        guard (1...63).contains(normalized.count), normalized.contains(where: \.isLetter) else { return nil }
        return normalized
    }

    private static func candidates(_ server: PlexServer, lookup: @Sendable (String) async -> String?) async -> [URL] {
        var urls: [URL] = []
        var names: [String] = []
        func include(_ ip: String, port: Int) {
            guard isDeviceIP(ip), (1...65535).contains(port),
                  let url = URL(string: "http://\(ip):\(port)"), !urls.contains(url) else { return }
            urls.append(url)
        }
        var defaultPort = 32400
        for connection in server.connections where !connection.relay {
            let base = URLComponents(string: connection.uri)
            let port = base?.port ?? connection.port ?? 32400
            if connection.local && (1...65535).contains(port) { defaultPort = port }
            let host = base?.host?.lowercased() ?? ""
            if isDeviceIP(host) {
                // Keep an explicitly saved scheme, port and reverse-proxy prefix.
                if let url = try? TVPlexRoute.baseURL(connection.uri), !urls.contains(url) { urls.append(url) }
            } else if let ip = numericHost(host) ?? connection.address.flatMap(numericHost) {
                include(ip, port: port)
            } else if host.hasSuffix(".ts.net") && base?.scheme == "http" {
                names.append(host)
                defaultPort = port
            }
        }
        // Don't send private server names through DNS if Plex already gave us an IP.
        if urls.isEmpty {
            if server.owned, let name = deviceName(server.name) { names.append(name) }
            for name in names.prefix(3) {
                guard !Task.isCancelled else { return [] }
                if let ip = await lookup(name), isDeviceIP(ip) {
                    include(ip, port: defaultPort)
                    break
                }
            }
        }
        return urls
    }

    /// The device list is advisory. Only display verified account matches as
    /// Plex servers. Check the same ID again before authenticating on selection.
    static func scan(servers: [PlexServer], session: URLSession = .shared,
                     lookup: @escaping @Sendable (String) async -> String? = { await resolve($0) },
                     onMatch: @escaping @MainActor @Sendable (Match) -> Void) async {
        var remaining = servers.filter { !$0.isJellyfin }.makeIterator()
        var seen = Set<String>()
        let deadline = ContinuousClock.now.advanced(by: .seconds(9))
        await withTaskGroup(of: [Match].self) { group in
            func schedule(_ server: PlexServer) {
                group.addTask {
                    var hits: [Match] = []
                    let urls = await candidates(server, lookup: lookup)
                    for url in urls {
                        guard !Task.isCancelled, ContinuousClock.now < deadline else { break }
                        var request = URLRequest(url: url.appendingPathComponent("identity"),
                                                 cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 3)
                        request.setValue("application/json", forHTTPHeaderField: "Accept")
                        request.httpShouldHandleCookies = false
                        guard let (data, response) = try? await session.data(for: request, delegate: TVPlexRoute.DirectOnly()),
                              (response as? HTTPURLResponse)?.statusCode == 200,
                              let identity = try? JSONDecoder().decode(PlexResponse.self, from: data).MediaContainer,
                              !server.id.isEmpty, identity.machineIdentifier == server.id else { continue }
                        hits.append(Match(name: server.name, url: url, serverID: server.id))
                    }
                    return hits
                }
            }
            for _ in 0..<4 { if let server = remaining.next() { schedule(server) } }
            for await matches in group {
                guard !Task.isCancelled else { group.cancelAll(); return }
                for match in matches where seen.insert(match.id).inserted { await onMatch(match) }
                if ContinuousClock.now < deadline, let next = remaining.next() { schedule(next) }
            }
        }
    }

    /// User-entered MagicDNS names use the numeric route for HTTP. Keep HTTPS
    /// hostnames intact for certificate verification.
    static func addressForEntry(_ raw: String,
                                lookup: @escaping @Sendable (String) async -> String? = { await resolve($0) }) async throws -> String {
        let url = try TVPlexRoute.baseURL(raw)
        guard url.scheme == "http", let host = url.host?.lowercased(),
              (host.hasSuffix(".ts.net") || (!host.contains(".") && !host.contains(":") && host != "localhost")),
              var parts = URLComponents(url: url, resolvingAgainstBaseURL: false) else { return url.absoluteString }
        if let ip = await lookup(host), isDeviceIP(ip) {
            parts.host = ip
            return parts.url?.absoluteString ?? url.absoluteString
        }
        if host.hasSuffix(".ts.net") {
            throw PlexError.unsupported("Check the Tailscale connection and the device’s MagicDNS name.")
        }
        return url.absoluteString
    }

    /// Let the system resolve short names through its normal VPN search domains.
    /// A slow DNS response shouldn't keep the server picker waiting.
    private static let resolverQueue: OperationQueue = {
        let queue = OperationQueue()
        queue.qualityOfService = .utility
        queue.maxConcurrentOperationCount = 4
        return queue
    }()

    private final class Answer: @unchecked Sendable {
        private let lock = NSLock()
        private var continuation: CheckedContinuation<String?, Never>?
        init(_ continuation: CheckedContinuation<String?, Never>) { self.continuation = continuation }
        func finish(_ ip: String?) {
            let reply = lock.withLock { let value = continuation; continuation = nil; return value }
            reply?.resume(returning: ip)
        }
    }

    static func resolve(_ host: String) async -> String? {
        guard !Task.isCancelled else { return nil }
        return await withCheckedContinuation { continuation in
            let answer = Answer(continuation)
            let job = BlockOperation {
                var hints = addrinfo()
                hints.ai_family = AF_INET
                hints.ai_socktype = SOCK_STREAM
                var result: UnsafeMutablePointer<addrinfo>?
                guard getaddrinfo(host, nil, &hints, &result) == 0, let first = result else {
                    answer.finish(nil)
                    return
                }
                defer { freeaddrinfo(first) }
                for node in sequence(first: first, next: { $0.pointee.ai_next }) {
                    guard let addr = node.pointee.ai_addr else { continue }
                    var buffer = [CChar](repeating: 0, count: Int(NI_MAXHOST))
                    if getnameinfo(addr, node.pointee.ai_addrlen, &buffer, socklen_t(buffer.count), nil, 0, NI_NUMERICHOST) == 0 {
                        let ip = String(cString: buffer)
                        if isDeviceIP(ip) { answer.finish(ip); return }
                    }
                }
                answer.finish(nil)
            }
            resolverQueue.addOperation(job)
            DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 2) {
                job.cancel()
                answer.finish(nil)
            }
        }
    }
}
