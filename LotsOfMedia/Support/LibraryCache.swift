import Foundation
import CryptoKit

/// Disk cache of library responses (sections, items, hubs, playlists), so
/// browsing keeps working without a connection. Entries are scoped to the
/// server *and* the profile's token, so one Home user never sees another's
/// cached library. Artwork is cached separately by ImageLoader's URLCache.
enum LibraryCache {
    /// Only library browsing is cached; play state, transcodes, DVR and
    /// download-queue calls must always hit the server.
    static let cacheablePrefixes = ["/library/", "/hubs", "/playlists"]
    static let maxBytes: Int64 = 80 * 1024 * 1024

    private static let lock = NSLock()
    nonisolated(unsafe) private static var _offline = false
    /// Bumped by `clear()`: a write submitted before it (an old session's response) is dropped.
    nonisolated(unsafe) private static var _generation = 0
    /// Taken when a request starts and passed to `write`, so a response that arrives after a
    /// sign-out (an old session's request) is discarded.
    static var generation: Int { lock.withLock { _generation } }

    /// Set when the device or the server is unreachable: reads go straight to
    /// the cache instead of waiting for a request to time out.
    static var isOffline: Bool {
        get { lock.withLock { _offline } }
        set { lock.withLock { _offline = newValue } }
    }

    static var directory: URL = {
        let dir = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("LibraryCache", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }()

    /// Set while work must see the server's current state (e.g. syncing a
    /// downloaded playlist, where a stale list could delete the wrong songs).
    @TaskLocal static var requireFresh = false

    static func isCacheable(path: String, method: String) -> Bool {
        // Search results are one-off: caching each query would push out the library itself.
        method == "GET" && !requireFresh && !path.hasPrefix("/hubs/search") && cacheablePrefixes.contains { path.hasPrefix($0) }
    }

    static func key(serverID: String, token: String?, path: String, query: [URLQueryItem]) -> String {
        let q = query.filter { $0.name != "X-Plex-Token" }
            .map { "\($0.name)=\($0.value ?? "")" }.sorted().joined(separator: "&")
        let raw = [serverID, token ?? "", path, q].joined(separator: "\u{1F}")
        return SHA256.hash(data: Data(raw.utf8)).map { String(format: "%02x", $0) }.joined()
    }

    static func read(_ key: String, maxAge: TimeInterval? = nil) -> Data? {
        let url = directory.appendingPathComponent(key)
        if let maxAge {
            guard let changed = try? url.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate,
                  Date().timeIntervalSince(changed) <= maxAge else { return nil }
        }
        return try? Data(contentsOf: url)
    }

    // The index stores searchable metadata only. The original responses still back offline browsing.
    private struct SearchItem: Codable {
        let item: PlexMetadata
        let title: String
        let terms: String

        init(_ metadata: PlexMetadata) {
            var compact = metadata.trimmedForStorage()
            compact.summary = nil
            compact.tagline = nil
            compact.roles = []
            compact.directors = []
            compact.genres = []
            compact.chapters = []
            compact.markers = []
            compact.ratings = []
            item = compact
            title = LibraryCache.searchText(metadata.title)
            terms = LibraryCache.searchText([metadata.title, metadata.originalTitle,
                                             metadata.parentTitle, metadata.grandparentTitle]
                .compactMap { $0 }.joined(separator: " "))
        }

        func rank(query: String, words: [Substring]) -> Int? {
            if title == query { return 0 }
            if title.hasPrefix(query) { return 1 }
            if words.allSatisfy({ title.contains($0) }) { return 2 }
            return words.allSatisfy { terms.contains($0) } ? 3 : nil
        }
    }

    private static let searchTypes = [
        ("artist", "Artists"), ("album", "Albums"), ("track", "Songs"), ("playlist", "Playlists"),
        ("movie", "Movies"), ("show", "TV Shows"), ("season", "Seasons"), ("episode", "Episodes"),
        ("collection", "Collections"), ("clip", "Videos")
    ]
    private static let indexedTypes = Set(searchTypes.map(\.0))
    private static let searchItemLimit = 8_000
    private static let searchByteLimit = 8 * 1024 * 1024
    private final class SearchSnapshot {
        let entries: [SearchItem]
        init(_ entries: [SearchItem]) { self.entries = entries }
    }
    // All index state, encoding, and searching runs on maintenance.
    private static let searchSnapshots: NSCache<NSString, SearchSnapshot> = {
        let cache = NSCache<NSString, SearchSnapshot>()
        cache.countLimit = 2
        return cache
    }()
    nonisolated(unsafe) private static var pendingSearchIndexes: [String: [SearchItem]] = [:]

    private static func searchText(_ text: String) -> String {
        text.folding(options: [.caseInsensitive, .diacriticInsensitive, .widthInsensitive],
                     locale: Locale(identifier: "en_US_POSIX"))
    }

    private static func searchKey(serverID: String, token: String?) -> String {
        "search-" + key(serverID: serverID, token: token, path: "library-index", query: [])
    }

    private static func searchIndex(_ key: String) -> [SearchItem] {
        if let pending = pendingSearchIndexes[key] { return pending }
        if let snapshot = searchSnapshots.object(forKey: key as NSString) { return snapshot.entries }
        let entries = read(key).flatMap { try? JSONDecoder().decode([SearchItem].self, from: $0) } ?? []
        searchSnapshots.setObject(SearchSnapshot(entries), forKey: key as NSString)
        return entries
    }

    static func index(_ items: [PlexMetadata], serverID: String, token: String?, generation submitted: Int) {
        guard !items.isEmpty, submitted == generation else { return }
        let key = searchKey(serverID: serverID, token: token)
        maintenance.async {
            guard submitted == generation else { return }
            var seen = Set<String>()
            let additions = items.suffix(searchItemLimit).filter {
                !$0.ratingKey.isEmpty && !$0.title.isEmpty && indexedTypes.contains($0.type ?? "")
                    && seen.insert($0.ratingKey).inserted
            }
            guard !additions.isEmpty else { return }
            let wasPending = pendingSearchIndexes[key] != nil
            let previous = searchIndex(key).filter { !seen.contains($0.item.ratingKey) }
            pendingSearchIndexes[key] = Array((previous + additions.map(SearchItem.init)).suffix(searchItemLimit))
            guard !wasPending else { return }
            maintenance.asyncAfter(deadline: .now() + .milliseconds(600)) {
                guard submitted == generation, var entries = pendingSearchIndexes.removeValue(forKey: key) else { return }
                let encoder = JSONEncoder()
                while let data = try? encoder.encode(entries) {
                    if data.count <= searchByteLimit {
                        try? data.write(to: directory.appendingPathComponent(key), options: .atomic)
                        searchSnapshots.setObject(SearchSnapshot(entries), forKey: key as NSString)
                        trim()
                        return
                    }
                    entries.removeFirst(max(1, entries.count / 4))
                }
            }
        }
    }

    static func search(_ query: String, serverID: String, token: String?) async -> [PlexHub] {
        let normalized = searchText(query.trimmingCharacters(in: .whitespacesAndNewlines))
        let words = normalized.split(whereSeparator: \.isWhitespace)
        guard normalized.count >= 2, !words.isEmpty, !Task.isCancelled else { return [] }
        let key = searchKey(serverID: serverID, token: token)
        let requested = generation
        return await withCheckedContinuation { continuation in
            maintenance.async {
                guard requested == generation else { return continuation.resume(returning: []) }
                let matches = searchIndex(key).compactMap { record in
                    record.rank(query: normalized, words: words).map { (item: record.item, rank: $0) }
                }
                var groups: [String: [(item: PlexMetadata, rank: Int)]] = [:]
                for match in matches { groups[match.item.type ?? "", default: []].append(match) }
                let results = searchTypes.compactMap { type, title -> PlexHub? in
                    guard let group = groups[type] else { return nil }
                    let ranked = group.sorted { a, b in
                        if a.rank != b.rank { return a.rank < b.rank }
                        return a.item.title.localizedStandardCompare(b.item.title) == .orderedAscending
                    }
                    return PlexHub(cachedTitle: title, type: type, items: ranked.prefix(20).map(\.item))
                }
                continuation.resume(returning: requested == generation ? results : [])
            }
        }
    }

    static func write(_ data: Data, key: String, generation requestGeneration: Int? = nil) {
        // Responses arrive concurrently: write, count and trim on one serial queue, off the caller
        // (an offline fallback, so a read just before the write lands simply misses).
        let url = directory.appendingPathComponent(key)
        let submitted = requestGeneration ?? generation
        guard submitted == generation else { return }
        maintenance.async {
            guard submitted == generation else { return }
            try? data.write(to: url, options: .atomic)
            writesSinceTrim += 1
            guard writesSinceTrim >= 50 else { return }
            writesSinceTrim = 0
            trim()
        }
    }
    /// Blocks until queued writes have landed (tests).
    static func waitForPendingWrites() { maintenance.sync {} }
    /// Serializes the write counter and trimming.
    private static let maintenance = DispatchQueue(label: "net.jwalter.LotsOfMedia.libraryCache", qos: .utility)
    /// Only touched on `maintenance`.
    nonisolated(unsafe) private static var writesSinceTrim = 0

    /// Drops the least recently written entries once the cache passes its size cap.
    static func trim(limit: Int64 = maxBytes) {
        let fm = FileManager.default
        let keys: [URLResourceKey] = [.fileSizeKey, .contentModificationDateKey]
        guard let files = try? fm.contentsOfDirectory(at: directory, includingPropertiesForKeys: keys) else { return }
        var entries = files.compactMap { url -> (URL, Int64, Date)? in
            guard let v = try? url.resourceValues(forKeys: Set(keys)) else { return nil }
            return (url, Int64(v.fileSize ?? 0), v.contentModificationDate ?? .distantPast)
        }
        var total = entries.reduce(0) { $0 + $1.1 }
        guard total > limit else { return }
        entries.sort { $0.2 < $1.2 }
        for (url, size, _) in entries where total > limit {
            try? fm.removeItem(at: url)
            total -= size
        }
    }

    /// Empties the cache (sign-out), keeping the directory.
    /// Runs in order with queued writes; writes from before the clear are discarded.
    static func clear() {
        lock.withLock { _generation += 1 }
        maintenance.sync {
            pendingSearchIndexes.removeAll()
            searchSnapshots.removeAllObjects()
            let fm = FileManager.default
            for url in (try? fm.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil)) ?? [] {
                try? fm.removeItem(at: url)
            }
        }
    }

    /// Network failures (as opposed to server errors) fall back to the cache.
    static func isConnectivityError(_ error: Error) -> Bool {
        guard let e = error as? URLError else { return false }
        return [.notConnectedToInternet, .timedOut, .cannotConnectToHost, .networkConnectionLost,
                .cannotFindHost, .dnsLookupFailed, .secureConnectionFailed, .dataNotAllowed,
                .internationalRoamingOff].contains(e.code)
    }
}

#if os(iOS)
/// A resumable, optional song index. Its pages and the normal browse cache share one
/// eviction budget. A missing or evicted page is fetched again on the next Wi-Fi pass.
struct SongCatalog: Sendable {
    struct Page: Codable {
        let tracks: [PlexMetadata]
        let next: Int
        let total: Int?
        let finished: Bool
    }

    let serverID: String
    let token: String?
    let section: String
    private let generation = LibraryCache.generation
    private let prefix: String
    init(api: PlexServerAPI, section: String) {
        serverID = api.serverID
        token = api.token
        self.section = section
        prefix = "songs-" + LibraryCache.key(serverID: api.serverID, token: api.token, path: section, query: []) + "-"
    }

    private func cachedPage(_ offset: Int, recent: Bool = false) -> Page? {
        guard generation == LibraryCache.generation,
              let data = LibraryCache.read(prefix + String(offset), maxAge: recent ? 86400 : nil),
              let json = try? (data as NSData).decompressed(using: .lzfse),
              let page = try? JSONDecoder().decode(Page.self, from: json as Data),
              page.next > offset || page.finished else { return nil }
        return page
    }

    func matches(_ query: String, limit: Int = 200) async -> [PlexMetadata] {
        guard !query.isEmpty, limit > 0 else { return [] }
        var matches: [PlexMetadata] = []
        var start = 0
        while !Task.isCancelled, let page = cachedPage(start) {
            for item in page.tracks where LibrarySongFilter.matches(item, query: query) {
                matches.append(item)
                if matches.count == limit { return matches }
            }
            if page.finished { break }
            start = page.next
        }
        return matches
    }

    func populate(api: PlexServerAPI, progress: @MainActor @Sendable (Int, Int?) -> Void) async throws {
        guard api.serverID == serverID, api.token == token else { throw CancellationError() }
        var start = 0, total: Int?
        var previous: String?
        while true {
            try Task.checkCancellation()
            guard generation == LibraryCache.generation, ServerDirectory.shared.authorizes(api) else { throw CancellationError() }
            // Resume even if a previous session was interrupted. Avoid a second full page cache
            // and repeated global search-index rewrites for this background job.
            let page: Page
            if let saved = cachedPage(start, recent: true), total == nil || saved.total == total {
                page = saved
            } else {
                guard await MainActor.run(body: { Self.permitsIndexing }) else { throw CancellationError() }
                let result = try await LibraryCache.$requireFresh.withValue(true) {
                    try await api.page("/library/sections/\(section)/all", start: start, size: 300, query: [
                        .init(name: "type", value: "10"), .init(name: "sort", value: "titleSort")
                    ])
                }
                try Task.checkCancellation()
                guard generation == LibraryCache.generation, ServerDirectory.shared.authorizes(api) else { throw CancellationError() }
                total = result.totalSize ?? total
                let end = start + result.metadata.count
                guard !(result.metadata.isEmpty && start < (total ?? 0)),
                      result.metadata.first?.ratingKey == nil || result.metadata.first?.ratingKey != previous else { throw PlexError.invalidResponse }
                page = Page(tracks: result.metadata.filter { $0.kind == .track }.map { $0.trimmedForStorage() },
                            next: end, total: total, finished: result.metadata.isEmpty || total.map { end >= $0 } == true)
                let data = try JSONEncoder().encode(page)
                let compressed = try (data as NSData).compressed(using: .lzfse)
                LibraryCache.write(compressed as Data, key: prefix + String(start), generation: generation)
            }
            previous = page.tracks.first?.ratingKey
            start = page.next
            total = page.total ?? total
            await progress(start, total)
            if page.finished { return }
        }
    }

    @MainActor static var permitsIndexing: Bool {
        let network = NetworkMonitor.shared
        return network.isConnected && network.usesWiFi && !network.usesCellular && !network.isConstrained && !network.isExpensive
    }
}
#endif
