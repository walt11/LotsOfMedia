import CarPlay
import UIKit

/// CarPlay audio app: Home, Library, Playlists and Downloads, playing through
/// the shared AudioPlayer (which already feeds Now Playing).
final class CarPlaySceneDelegate: UIResponder, CPTemplateApplicationSceneDelegate {
    private var controller: CarPlayController?

    func templateApplicationScene(_ templateApplicationScene: CPTemplateApplicationScene,
                                  didConnect interfaceController: CPInterfaceController) {
        MainActor.assumeIsolated {
            DownloadManager.shared.start()
            let c = CarPlayController(interface: interfaceController)
            controller = c
            c.start()
        }
    }

    func templateApplicationScene(_ templateApplicationScene: CPTemplateApplicationScene,
                                  didDisconnectInterfaceController interfaceController: CPInterfaceController) {
        MainActor.assumeIsolated { controller?.stop() }
        controller = nil
    }
}

/// Groups an A–Z list by first letter (of the sort title, so "The Climb" is under C).
enum CarPlayAlphabet {
    static func letter(for item: PlexMetadata) -> String {
        let name = (item.titleSort ?? item.title).folding(options: [.diacriticInsensitive, .caseInsensitive], locale: nil)
        guard let first = name.first(where: { !$0.isWhitespace }), first.isLetter, first.isASCII else { return "#" }
        return String(first).uppercased()
    }

    static func hasMore(start: Int, displayed: Int, received: Int, total: Int?, upperBound: Int,
                        probe: () async -> Bool) async -> Bool {
        let end = start + displayed
        guard displayed > 0, end < upperBound else { return false }
        if let total { return end < total }
        if received > displayed { return true }
        return await probe()
    }

    /// The Plex index describes offsets in the server's sort order. Ignore a stale or differently filtered index.
    static func ranges(_ data: Data, total: Int?) -> [(letter: String, range: Range<Int>)]? {
        guard let total, total > 0,
              let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let container = root["MediaContainer"] as? [String: Any],
              let entries = container["Directory"] as? [[String: Any]] else { return nil }
        var offset = 0
        var letters: [(String, Range<Int>)] = []
        for entry in entries {
            guard let name = entry["title"] as? String,
                  let size = (entry["size"] as? Int) ?? Int(entry["size"] as? String ?? ""),
                  size >= 0, size <= total - offset else { return nil }
            if size > 0 { letters.append((name, offset..<(offset + size))) }
            offset += size
        }
        return offset == total ? letters : nil
    }

    /// Letters in order of first appearance, "#" first; items keep their order within a letter.
    static func groups(_ items: [PlexMetadata]) -> [(letter: String, items: [PlexMetadata])] {
        var order: [String] = []
        var byLetter: [String: [PlexMetadata]] = [:]
        for item in items {
            let l = letter(for: item)
            if byLetter[l] == nil { order.append(l) }
            byLetter[l, default: []].append(item)
        }
        order.sort { a, b in a == "#" ? b != "#" : (b == "#" ? false : a < b) }
        return order.map { ($0, byLetter[$0] ?? []) }
    }
}

/// Shuffle and repeat for Now Playing, made once and handed back on every re-draw: new
/// instances each time made CarPlay flash the shuffle state while seeking.
@MainActor
final class CarPlayModeButtons {
    let shuffle = CPNowPlayingShuffleButton { _ in AudioPlayer.shared.toggleShuffle() }
    let repeatButton = CPNowPlayingRepeatButton { _ in
        let player = AudioPlayer.shared
        let all = RepeatMode.allCases
        player.repeatMode = all[(all.firstIndex(of: player.repeatMode)! + 1) % all.count]
    }
    var all: [CPNowPlayingButton] { [shuffle, repeatButton] }
}

@MainActor
final class CarPlayController: NSObject, CPNowPlayingTemplateObserver {
    private let interface: CPInterfaceController
    private let homeTemplate = CPListTemplate(title: "Home", sections: [])
    private let libraryTemplate = CPListTemplate(title: "Library", sections: [])
    private let playlistsTemplate = CPListTemplate(title: "Playlists", sections: [])
    private let downloadsTemplate = CPListTemplate(title: "Downloads", sections: [])
    private var tabs: CPTabBarTemplate?
    private var playlists: [PlexMetadata] = []
    private var recent: [PlexMetadata] = []
    private var recentlyAdded: [PlexMetadata] = []
    private struct SongContinuation {
        let api: PlexServerAPI
        let path: String
        let query: [URLQueryItem]
        let anchor: UUID
        var offset: Int
        let end: Int
    }

    private var libraryPlaybackChoice = UUID()
    private var songContinuation: SongContinuation?
    private var offlineCheck: Task<Void, Never>?
    private var nextSongsTask: Task<Void, Never>?
    private var online = false
    private var stopped = false
    private var reloadTask: Task<Void, Never>?
    /// Song rows on screen, by rating key, so the playing one shows CarPlay's playing indicator.
    private var songRows: [String: NSHashTable<CPListItem>] = [:]
    private let modeButtons = CarPlayModeButtons()

    init(interface: CPInterfaceController) { self.interface = interface }

    private var api: PlexServerAPI? { StandaloneServer.api }
    private var serverID: String? { StandaloneServer.serverID }
    private var maxItems: Int { CPListTemplate.maximumItemCount }
    private var player: AudioPlayer { .shared }

    func start() {
        homeTemplate.tabImage = UIImage(systemName: "house")
        libraryTemplate.tabImage = UIImage(systemName: "music.note.house")
        playlistsTemplate.tabImage = UIImage(systemName: "music.note.list")
        downloadsTemplate.tabImage = UIImage(systemName: "arrow.down.circle")
        let tabs = CPTabBarTemplate(templates: [homeTemplate, libraryTemplate, playlistsTemplate, downloadsTemplate])
        self.tabs = tabs
        interface.setRootTemplate(tabs, animated: false, completion: nil)
        setUpNowPlaying()
        loadDownloads()
        observeDownloads()
        observeNetwork()
        refreshConnection()
    }

    func stop() {
        offlineCheck?.cancel()
        stopped = true
        nextSongsTask?.cancel()
        songContinuation = nil
        reloadTask?.cancel()
        reloadTask = nil
        CPNowPlayingTemplate.shared.remove(self)
    }

    private func observeNetwork() {
        withObservationTracking {
            _ = NetworkMonitor.shared.pathGeneration
        } onChange: { [weak self] in
            Task { @MainActor in
                guard let self, !self.stopped else { return }
                self.observeNetwork()
                self.refreshConnection()
            }
        }
    }

    private func refreshConnection() {
        reloadTask?.cancel()
        reloadTask = Task { await reload() }
    }

    private func reload() async {
        for t in [libraryTemplate, playlistsTemplate] where t.sections.isEmpty { showMessage("Connecting…", in: t) }
        if let api {
            async let libraries = api.cachedContainer("/library/sections")
            async let playlists = api.cachedContainer("/playlists")
            if let saved = await libraries, !stopped, !Task.isCancelled, ServerDirectory.shared.authorizes(api) { showLibrary(saved.directories) }
            if let saved = await playlists, !stopped, !Task.isCancelled, ServerDirectory.shared.authorizes(api) { showPlaylists(saved.metadata) }
        }
        guard !stopped, !Task.isCancelled else { return }
        loadHome()
        let connection = await StandaloneServer.connect(force: true)
        guard !stopped, !Task.isCancelled else { return }
        online = connection != nil
        async let lists: Void = loadPlaylists()
        if let api {
            let sections = await loadLibrary(api: api)
            let music = sections.filter { $0.type == "artist" }
            async let played = loadRecentlyPlayed(api: api, sections: music)
            async let added = loadRecentlyAdded(api: api, sections: music)
            let (tracks, albums) = await (played, added)
            guard !stopped, !Task.isCancelled, ServerDirectory.shared.authorizes(api) else { return }
            recent = tracks
            recentlyAdded = albums
        } else {
            showMessage("Sign in to LotsOfMedia on your iPhone first.", in: libraryTemplate)
        }
        await lists
        guard !stopped, !Task.isCancelled else { return }
        loadHome()
        // Nothing reachable and nothing cached: start where there's music.
        if !online, playlists.isEmpty, !downloadedTracks.isEmpty {
            tabs?.select(downloadsTemplate)
        }
    }

    // MARK: Home

    /// Now Playing, artwork rows (playlists, recently added and recently played albums, mixes),
    /// then recently played songs. Rebuilt when the song changes.
    private func loadHome() {
        var sections: [CPListSection] = []
        if let current = player.current {
            let track = current.track
            let li = CPListItem(text: player.isPlaying ? "Now Playing" : "Resume",
                                detailText: [track.title, track.grandparentTitle].compactMap { $0 }.joined(separator: " · "),
                                image: UIImage(systemName: player.isPlaying ? "waveform" : "play.circle.fill"))
            li.accessoryType = .disclosureIndicator
            li.handler = { [weak self] _, done in
                guard let self else { return done() }
                if !self.player.isPlaying { self.player.resume() }
                self.showNowPlaying()
                done()
            }
            Task { if let img = await self.artwork(track.parentThumb ?? track.thumb, serverID: current.serverID) { li.setImage(img) } }
            sections.append(CPListSection(items: [li]))
        }
        var tiles: [CPListTemplateItem] = []
        if !playlists.isEmpty { tiles.append(playlistTiles()) }
        if !recentlyAdded.isEmpty { tiles.append(albumTiles("Recently Added", albums: recentlyAdded)) }
        let playedAlbums = Self.recentlyPlayedAlbums(picked: ManualPlays.recent(serverID: serverID ?? ""), recentTracks: recent)
        if !playedAlbums.isEmpty { tiles.append(albumTiles("Recently Played", albums: playedAlbums)) }
        tiles.append(mixTiles(online: online))
        sections.append(CPListSection(items: tiles))
        if !recent.isEmpty {
            let list = recent
            let items = list.prefix(8).enumerated().map { i, t in
                trackItem(t) { [weak self] in self?.play(list, startAt: i, shuffle: false) }
            }
            sections.append(CPListSection(items: Array(items), header: "Recently Played", sectionIndexTitle: nil))
        }
        homeTemplate.updateSections(sections)
    }

    /// Recently Played albums, matching the phone: the albums picked to play (here or on the
    /// phone), and only before any were picked, the albums of recently played songs.
    static func recentlyPlayedAlbums(picked: [ManualPlays.Play], recentTracks: [PlexMetadata]) -> [PlexMetadata] {
        guard !picked.isEmpty else { return albums(of: recentTracks) }
        return picked.compactMap { play in
            var json: [String: Any] = ["ratingKey": play.albumKey, "type": "album", "title": play.title]
            if let art = play.art { json["thumb"] = art }
            guard let data = try? JSONSerialization.data(withJSONObject: ["MediaContainer": ["Metadata": [json]]]) else { return nil }
            return try? PlexServerAPI.decodeContainer(data).metadata.first
        }
    }

    /// The albums of some songs, once each, in order (for Recently Played tiles).
    static func albums(of tracks: [PlexMetadata]) -> [PlexMetadata] {
        var seen = Set<String>()
        return tracks.compactMap { t -> PlexMetadata? in
            guard let key = t.parentRatingKey, seen.insert(key).inserted else { return nil }
            var album = t
            album.ratingKey = key
            album.type = "album"
            album.title = t.parentTitle ?? t.title
            album.parentTitle = t.grandparentTitle
            album.thumb = t.parentThumb ?? t.thumb
            return album
        }
    }

    /// Albums as artwork tiles: tap one to open it, or the row for the full list.
    private func albumTiles(_ title: String, albums: [PlexMetadata]) -> CPListImageRowItem {
        let shown = Array(albums.prefix(CPMaximumNumberOfGridImages))
        let placeholder = Self.symbolTile("square.stack")
        let row = Self.tileRow(title, tiles: shown.map { (placeholder, $0.title, $0.parentTitle) })
        row.handler = { [weak self] _, done in
            self?.pushAlbumList(title: title, albums: albums)
            done()
        }
        row.listImageRowHandler = { [weak self] _, index, done in
            guard let self, shown.indices.contains(index) else { return done() }
            Task { await self.openAlbum(shown[index]); done() }
        }
        Task {
            var images = shown.map { _ in placeholder }
            for (i, a) in shown.enumerated() {
                if let img = await artwork(a.thumb) { images[i] = img; Self.setTileImages(images, in: row) }
            }
        }
        return row
    }

    private func openAlbum(_ album: PlexMetadata) async {
        guard let api else { return }
        let tracks = (try? await api.children(album.ratingKey, cachedFirst: true)) ?? []
        guard !stopped, ServerDirectory.shared.authorizes(api) else { return }
        guard !tracks.isEmpty else { return showAlert("This album is empty.") }
        pushTracks(title: album.title, tracks: tracks, serverID: api.serverID, numbered: true, album: album)
    }

    private func loadRecentlyAdded(api: PlexServerAPI, sections: [PlexDirectory]) async -> [PlexMetadata] {
        var albums: [PlexMetadata] = []
        for section in sections {
            albums += (try? await api.page("/library/sections/\(section.key)/all", start: 0, size: 12, query: [
                URLQueryItem(name: "type", value: "9"), URLQueryItem(name: "sort", value: "addedAt:desc"),
            ]).metadata) ?? []
        }
        return Array(albums.sorted { ($0.addedAt ?? 0) > ($1.addedAt ?? 0) }.prefix(12))
    }

    /// Most recently played playlists as artwork tiles.
    private func playlistTiles() -> CPListImageRowItem {
        let shown = Array(playlists.prefix(CPMaximumNumberOfGridImages))
        let placeholder = Self.symbolTile("music.note.list")
        let row = Self.tileRow("Playlists", tiles: shown.map { (placeholder, $0.title, $0.leafCount.map { "\($0) songs" }) })
        row.handler = { [weak self] _, done in
            if let self { self.tabs?.select(self.playlistsTemplate) }
            done()
        }
        row.listImageRowHandler = { [weak self] _, index, done in
            guard let self, shown.indices.contains(index) else { return done() }
            Task { await self.openPlaylist(shown[index]); done() }
        }
        Task {
            var images = shown.map { _ in placeholder }
            for (i, p) in shown.enumerated() {
                if let img = await artwork(p.thumb ?? p.composite) { images[i] = img; Self.setTileImages(images, in: row) }
            }
        }
        return row
    }

    /// Mixes as tiles; without a connection only Downloaded Songs works.
    private func mixTiles(online: Bool) -> CPListImageRowItem {
        let mixes = MusicMix.allCases.filter { online || $0.isOffline }
        let row = Self.tileRow("Mixes", tiles: mixes.map { (Self.symbolTile($0.icon), $0.title, nil) })
        row.handler = { [weak self] _, done in
            guard let self else { return done() }
            let items = mixes.map { mix in
                self.row(mix.title, detail: mix.subtitle, icon: mix.icon) { [weak self] in await self?.openMix(mix) }
            }
            self.push(CPListTemplate(title: "Mixes", sections: [CPListSection(items: items)]))
            done()
        }
        row.listImageRowHandler = { [weak self] _, index, done in
            guard let self, mixes.indices.contains(index) else { return done() }
            Task { await self.openMix(mixes[index]); done() }
        }
        return row
    }

    private func openMix(_ mix: MusicMix) async {
        let tracks = (try? await MusicMixLoader.load(mix, api: api, serverID: serverID ?? "", scope: StandaloneServer.scope)) ?? []
        guard !tracks.isEmpty else { return showAlert(mix.isOffline ? "No downloaded songs yet." : "This mix is empty right now.") }
        pushTracks(title: mix.title, tracks: tracks)
    }

    private func loadRecentlyPlayed(api: PlexServerAPI, sections: [PlexDirectory]) async -> [PlexMetadata] {
        var played: [PlexMetadata] = []
        for section in sections {
            played += ((try? await api.page("/library/sections/\(section.key)/all", start: 0, size: 16, query: [
                URLQueryItem(name: "type", value: "10"), URLQueryItem(name: "sort", value: "lastViewedAt:desc"),
            ]).metadata) ?? []).filter { $0.kind == .track && ($0.lastViewedAt ?? 0) > 0 }
        }
        return Array(played.sorted { ($0.lastViewedAt ?? 0) > ($1.lastViewedAt ?? 0) }.prefix(12))
    }

    // MARK: Library

    private func loadLibrary(api: PlexServerAPI) async -> [PlexDirectory] {
        let all = try? await api.sections()
        guard !stopped, !Task.isCancelled, ServerDirectory.shared.authorizes(api) else { return [] }
        guard let all else {
            showUnavailable("your libraries", in: libraryTemplate)
            return []
        }
        showLibrary(all)
        return all
    }

    private func showLibrary(_ all: [PlexDirectory]) {
        let sections = all.filter { $0.type == "artist" }
        guard !sections.isEmpty else { return showMessage("No music libraries found.", in: libraryTemplate) }
        let listSections = sections.map { section in
            CPListSection(items: [
                row("Recently Added", icon: "sparkles") { [weak self] in
                    await self?.pushAlbums(title: "Recently Added", path: "/library/sections/\(section.key)/all",
                                           query: [URLQueryItem(name: "type", value: "9"), URLQueryItem(name: "sort", value: "addedAt:desc")])
                },
                row("Artists", icon: "music.mic") { [weak self] in await self?.pushAlphabetical(section: section, type: 8, title: "Artists") },
                row("Albums", icon: "square.stack") { [weak self] in await self?.pushAlphabetical(section: section, type: 9, title: "Albums") },
                row("Songs", icon: "music.note") { [weak self] in await self?.pushAlphabetical(section: section, type: 10, title: "Songs") },
                row("Shuffle Library", icon: "shuffle") { [weak self] in
                    guard let self, let api = self.api else { return }
                    let tracks = (try? await api.page("/library/sections/\(section.key)/all", start: 0, size: 200, query: [
                        URLQueryItem(name: "type", value: "10"), URLQueryItem(name: "sort", value: "random"),
                    ]).metadata) ?? []
                    self.play(tracks, startAt: nil, shuffle: true)
                },
            ], header: sections.count > 1 ? section.title : nil, sectionIndexTitle: nil)
        }
        libraryTemplate.updateSections(listSections)
    }

    /// Use the server's letter offsets when available. A server without an index still offers
    /// every title through sorted pages; neither path downloads the entire library just to browse.
    private func pushAlphabetical(section: PlexDirectory, type: Int, title: String) async {
        guard let api else { return }
        let path = "/library/sections/\(section.key)/all"
        let query = [URLQueryItem(name: "type", value: String(type)), URLQueryItem(name: "sort", value: "titleSort")]
        let capacity = max(1, min(48, maxItems - 2))
        guard let first = try? await api.page(path, start: 0, size: capacity + 1, query: query, cachedFirst: true) else {
            return showAlert("Couldn't load this library. Try again when the server is available.")
        }
        guard !stopped, ServerDirectory.shared.authorizes(api) else { return }
        guard !first.metadata.isEmpty else { return showAlert("Nothing here yet.") }
        let hasMore = (first.totalSize ?? first.metadata.count) > min(first.metadata.count, capacity)
        if hasMore, !api.isJellyfin,
           let (data, _) = try? await api.data("/library/sections/\(section.key)/firstCharacter", query: query),
           let letters = CarPlayAlphabet.ranges(data, total: first.totalSize) {
            guard !stopped, ServerDirectory.shared.authorizes(api) else { return }
            let index = CPListTemplate(title: title, sections: [])
            showLocalPage(in: index, count: letters.count) { [weak self] i in
                let entry = letters[i]
                return self?.row(entry.letter, detail: String(entry.range.count), icon: nil) { [weak self] in
                    guard let self, !self.stopped, ServerDirectory.shared.authorizes(api) else { return }
                    let list = CPListTemplate(title: "\(title) · \(entry.letter)", sections: [])
                    if await self.showLibraryPage(in: list, api: api, path: path, query: query, type: type,
                                                  start: entry.range.lowerBound, bounds: entry.range, capacity: capacity) {
                        self.push(list)
                    }
                }
            }
            push(index)
        } else {
            guard !stopped, ServerDirectory.shared.authorizes(api) else { return }
            let list = CPListTemplate(title: title, sections: [])
            if await showLibraryPage(in: list, api: api, path: path, query: query, type: type, start: 0,
                                     bounds: 0..<(first.totalSize ?? Int.max), capacity: capacity, loaded: first) {
                push(list)
            }
        }
    }

    @discardableResult
    private func showLibraryPage(in template: CPListTemplate, api: PlexServerAPI, path: String, query: [URLQueryItem],
                                 type: Int, start: Int, bounds: Range<Int>, capacity: Int, loaded: PlexContainer? = nil, history: [Int] = []) async -> Bool {
        guard !stopped, ServerDirectory.shared.authorizes(api), bounds.contains(start) else { return false }
        let count = min(capacity, bounds.upperBound - start)
        let page: PlexContainer
        if let loaded { page = loaded }
        else {
            do { page = try await api.page(path, start: start, size: min(count + 1, bounds.upperBound - start), query: query, cachedFirst: true) }
            catch { showAlert("Couldn't load this page. Try again when the server is available."); return false }
        }
        guard !stopped, ServerDirectory.shared.authorizes(api) else { return false }
        let items = Array(page.metadata.prefix(count))
        let end = start + items.count
        let hasMore = await CarPlayAlphabet.hasMore(start: start, displayed: items.count, received: page.metadata.count,
                                                     total: page.totalSize, upperBound: bounds.upperBound) {
            // Some servers cap their response even below our requested size, and omit totalSize.
            let next = try? await api.page(path, start: end, size: 1, query: query, cachedFirst: true)
            return next?.metadata.isEmpty != true
        }
        guard !stopped, ServerDirectory.shared.authorizes(api) else { return false }
        guard !items.isEmpty else { showAlert("This page is empty. Reopen the library to refresh it."); return false }
        let pageBounds = bounds.lowerBound..<max(end, min(bounds.upperBound, page.totalSize ?? bounds.upperBound))
        if type == 10 {
            let playSongs: (Int, Bool) -> Void = { [weak self] index, shuffled in
                guard let self else { return }
                self.playLibrarySongs(items, from: index, shuffled: shuffled, range: pageBounds, start: start,
                                      hasMore: hasMore, api: api, path: path, query: query)
            }
            var rows: [CPListItem] = []
            if items.count > 1 || hasMore {
                rows.append(row("Play", icon: "play.fill") { playSongs(0, false) })
                rows.append(row("Shuffle", icon: "shuffle") { playSongs(0, true) })
            }
            rows += items.enumerated().map { index, item in trackItem(item) { playSongs(index, false) } }
            template.updateSections([CPListSection(items: rows)])
        } else {
            let sections = CarPlayAlphabet.groups(items).map { CPListSection(items: $0.items.map { browseItem($0) }, header: $0.letter, sectionIndexTitle: $0.letter) }
            template.updateSections(sections.count <= CPListTemplate.maximumSectionCount ? sections : [CPListSection(items: items.map { browseItem($0) })])
        }
        setPageButtons(on: template, previous: history.last, next: hasMore ? end : nil) { [weak self] template, offset in
            await self?.showLibraryPage(in: template, api: api, path: path, query: query, type: type, start: offset,
                                        bounds: bounds, capacity: capacity,
                                        history: offset < start ? Array(history.dropLast()) : history + [start])
        }
        return true
    }

    private func playLibrarySongs(_ items: [PlexMetadata], from index: Int, shuffled: Bool, range: Range<Int>,
                                  start: Int, hasMore: Bool, api: PlexServerAPI, path: String, query: [URLQueryItem]) {
        let choice = UUID()
        libraryPlaybackChoice = choice
        let end = start + items.count
        if shuffled && (start > range.lowerBound || hasMore) {
            Task { [weak self] in
                guard let self else { return }
                do {
                    let all = try await self.librarySongs(api: api, path: path, query: query, range: range, choice: choice)
                    if self.libraryPlaybackChoice == choice, !self.stopped, ServerDirectory.shared.authorizes(api) {
                        self.play(all, startAt: nil, shuffle: true, serverID: api.serverID)
                    }
                } catch {
                    if self.libraryPlaybackChoice == choice, !self.stopped { self.showAlert("Couldn't load this shuffle.") }
                }
            }
        } else {
            play(items, startAt: shuffled ? nil : index, shuffle: shuffled, serverID: api.serverID)
            if hasMore, let anchor = player.current?.id {
                songContinuation = SongContinuation(api: api, path: path, query: query, anchor: anchor, offset: end, end: range.upperBound)
                extendSongQueueIfNeeded()
            }
        }
    }

    /// Keep only one page ahead. Tapping a song in a library with thousands of titles
    /// should start it immediately without downloading metadata for every later title.
    private func extendSongQueueIfNeeded() {
        guard !stopped, let cursor = songContinuation, nextSongsTask == nil,
              player.queue.count - player.index <= 4 else { return }
        guard player.queue.contains(where: { $0.id == cursor.anchor }), ServerDirectory.shared.authorizes(cursor.api) else {
            songContinuation = nil
            return
        }
        nextSongsTask = Task { [weak self] in
            let limit = min(48, cursor.end - cursor.offset)
            let page = try? await cursor.api.page(cursor.path, start: cursor.offset, size: limit, query: cursor.query, cachedFirst: true)
            guard let self, !Task.isCancelled, self.songContinuation?.anchor == cursor.anchor else { return }
            self.nextSongsTask = nil
            guard let page, !self.stopped, ServerDirectory.shared.authorizes(cursor.api),
                  self.player.queue.contains(where: { $0.id == cursor.anchor }) else { return }
            let songs = Array(page.metadata.prefix(limit))
            let offset = cursor.offset + songs.count
            if songs.isEmpty || offset >= min(cursor.end, page.totalSize ?? cursor.end) { self.songContinuation = nil }
            else { self.songContinuation?.offset = offset }
            if !songs.isEmpty { self.player.enqueue(songs, serverID: cursor.api.serverID) }
        }
    }

    private func librarySongs(api: PlexServerAPI, path: String, query: [URLQueryItem], range: Range<Int>, choice: UUID) async throws -> [PlexMetadata] {
        var songs: [PlexMetadata] = []
        var offset = range.lowerBound
        while offset < range.upperBound {
            guard !stopped, libraryPlaybackChoice == choice, ServerDirectory.shared.authorizes(api) else { throw CancellationError() }
            let limit = min(200, range.upperBound - offset)
            let page = try await api.page(path, start: offset, size: limit, query: query, cachedFirst: true)
            if page.metadata.isEmpty { break }
            guard page.offset == nil || page.offset == offset else { throw PlexError.invalidResponse }
            let batch = page.metadata.prefix(limit)
            songs.append(contentsOf: batch)
            offset += batch.count
            if let total = page.totalSize, offset >= total { break }
        }
        return songs
    }

    /// Update the same screen to keep paging independent of CarPlay's navigation-stack depth.
    private func setPageButtons(on template: CPListTemplate, previous: Int?, next: Int?,
                                load: @escaping @MainActor (CPListTemplate, Int) async -> Void) {
        template.trailingNavigationBarButtons = [(previous, "Previous"), (next, "Next")].compactMap { offset, title in
            guard let offset else { return nil }
            return CPBarButton(title: title) { [weak template] _ in
                guard let template else { return }
                let buttons = template.trailingNavigationBarButtons
                buttons.forEach { $0.isEnabled = false }
                Task { @MainActor in
                    await load(template, offset)
                    buttons.forEach { $0.isEnabled = true }
                }
            }
        }
    }

    private func showLocalPage(in template: CPListTemplate, count: Int, start: Int = 0, actions: [CPListItem] = [],
                               itemAt: @escaping @MainActor (Int) -> CPListItem?) {
        let size = max(1, min(maxItems - actions.count, 100))
        let end = min(start + size, count)
        template.updateSections([CPListSection(items: actions + (start..<end).compactMap(itemAt))])
        setPageButtons(on: template, previous: start > 0 ? max(0, start - size) : nil, next: end < count ? end : nil) { [weak self] list, offset in
            self?.showLocalPage(in: list, count: count, start: offset, actions: actions, itemAt: itemAt)
        }
    }

    /// An artist or album row that opens its contents.
    private func browseItem(_ m: PlexMetadata, source: PlexServerAPI? = nil) -> CPListItem {
        item(m, detail: m.kind == .album ? [m.parentTitle, m.year.map(String.init)].compactMap { $0 }.joined(separator: " · ") : nil) { [weak self] in
            guard let self, let api = source ?? self.api, ServerDirectory.shared.authorizes(api) else { return }
            if m.kind == .artist {
                let albums = (try? await api.children(m.ratingKey, cachedFirst: true)) ?? []
                guard !self.stopped, ServerDirectory.shared.authorizes(api) else { return }
                self.pushAlbumList(title: m.title, albums: albums, artistKey: m.ratingKey, source: api)
            } else {
                let tracks = (try? await api.children(m.ratingKey, cachedFirst: true)) ?? []
                guard !self.stopped, ServerDirectory.shared.authorizes(api) else { return }
                self.pushTracks(title: m.title, tracks: tracks, serverID: api.serverID, numbered: true, album: m)
            }
        }
    }

    // MARK: Playlists & Downloads

    private func loadPlaylists() async {
        guard let api else { return showMessage("Sign in to LotsOfMedia on your iPhone first.", in: playlistsTemplate) }
        let all = try? await api.playlists()
        guard !stopped, !Task.isCancelled, ServerDirectory.shared.authorizes(api) else { return }
        guard let all else { return showUnavailable("playlists", in: playlistsTemplate) }
        showPlaylists(all)
    }

    private func showPlaylists(_ all: [PlexMetadata]) {
        playlists = MusicPlaylists.recentlyPlayedFirst(PlaylistPlays.applying(to: all, serverID: serverID ?? ""))
        SiriMedia.updateVocabulary(playlists: playlists)
        guard !playlists.isEmpty else { return showMessage("No music playlists.", in: playlistsTemplate) }
        let shown = playlists
        showLocalPage(in: playlistsTemplate, count: shown.count) { [weak self] index in
            let p = shown[index]
            return self?.item(p, detail: Self.playlistDetail(p)) { [weak self] in await self?.openPlaylist(p) }
        }
    }

    /// "24 songs · 1 hr 32 min"
    static func playlistDetail(_ p: PlexMetadata) -> String? {
        let count = p.leafCount.map { "\($0) song\($0 == 1 ? "" : "s")" }
        let length = p.duration.flatMap { ms -> String? in
            let minutes = ms / 60_000
            guard minutes > 0 else { return nil }
            return minutes >= 60 ? "\(minutes / 60) hr \(minutes % 60) min" : "\(minutes) min"
        }
        let parts = [count, length].compactMap { $0 }
        return parts.isEmpty ? nil : parts.joined(separator: " · ")
    }

    private func openPlaylist(_ p: PlexMetadata) async {
        guard let api else { return }
        let tracks = (try? await api.playlistItems(p.ratingKey)) ?? []
        guard !stopped, ServerDirectory.shared.authorizes(api) else { return }
        pushTracks(title: p.title, tracks: tracks, serverID: api.serverID, playlistKey: p.ratingKey)
    }

    private var downloadedTracks: [DownloadRecord] {
        DownloadManager.shared.records.filter { $0.state == .completed && $0.isAudio }
    }

    /// Downloads refresh as songs finish downloading or are removed.
    private func observeDownloads() {
        guard !stopped else { return }
        withObservationTracking {
            _ = DownloadManager.shared.states
        } onChange: { [weak self] in
            Task { @MainActor in
                guard let self, !self.stopped else { return }
                self.loadDownloads()
                self.observeDownloads()
            }
        }
    }

    private func loadDownloads() {
        offlineCheck?.cancel()
        let manager = DownloadManager.shared
        let records = manager.records.filter(\.isAudio)
        let pending = records.filter { $0.progress(for: manager.activeUserID)?.pending == true }.count
        offlineCheck = Task { [weak self] in
            let check = Task.detached(priority: .utility) {
                records.filter { record in
                    !Task.isCancelled && DownloadStore.fileIsComplete(record)
                }
            }
            let tracks = await withTaskCancellationHandler { await check.value } onCancel: { check.cancel() }
            guard let self, !self.stopped, !Task.isCancelled else { return }
            self.showDownloads(tracks, unavailable: records.count - tracks.count, pending: pending)
        }
    }

    private func showDownloads(_ tracks: [DownloadRecord], unavailable: Int, pending: Int) {
        downloadsTemplate.trailingNavigationBarButtons = []
        let summary = "\(tracks.count) ready · \(unavailable) unavailable · \(pending) pending sync"
        guard !tracks.isEmpty else { return showMessage(unavailable == 0 ? "No downloaded music." : summary, in: downloadsTemplate) }
        let byArtist = Dictionary(grouping: tracks, by: \.offlineGroupID).values.sorted {
            ($0.first?.offlineGroupTitle ?? "").localizedCaseInsensitiveCompare($1.first?.offlineGroupTitle ?? "") == .orderedAscending
        }
        let play = row("Shuffle Offline", detail: summary, icon: "shuffle") { [weak self] in
            self?.playDownloads(tracks, shuffle: true)
        }
        showLocalPage(in: downloadsTemplate, count: byArtist.count, actions: [play]) { [weak self] index in
            let recs = byArtist[index]
            let artist = recs.first?.offlineGroupTitle ?? "Unknown Artist"
            let li = CPListItem(text: artist, detailText: "\(recs.count) song\(recs.count == 1 ? "" : "s")")
            li.accessoryType = .disclosureIndicator
            li.handler = { [weak self] _, done in
                let sorted = recs.sorted { ($0.metadata.parentTitle ?? "", $0.metadata.index ?? 0) < ($1.metadata.parentTitle ?? "", $1.metadata.index ?? 0) }
                self?.pushDownloadedTracks(title: artist, records: sorted)
                done()
            }
            // Decoded off the main thread; the row shows as soon as the list does.
            let poster = DownloadStore.posterURL(id: recs[0].id)
            Task.detached(priority: .utility) {
                guard let img = UIImage(contentsOfFile: poster.path)?.preparingForDisplay() else { return }
                await MainActor.run { li.setImage(img) }
            }
            return li
        }
    }

    // MARK: Drill-down

    private func pushAlbums(title: String, path: String, query: [URLQueryItem]) async {
        guard let api, let albums = try? await api.page(path, start: 0, size: maxItems, query: query).metadata else { return }
        pushAlbumList(title: title, albums: albums)
    }

    private func pushAlbumList(title: String, albums: [PlexMetadata], artistKey: String? = nil, source: PlexServerAPI? = nil) {
        var items: [CPListItem] = []
        if let artistKey {
            items.append(row("Shuffle \(title)", icon: "shuffle") { [weak self] in
                guard let self, let api = source ?? self.api, ServerDirectory.shared.authorizes(api) else { return }
                let tracks = (try? await api.allLeaves(artistKey)) ?? []
                guard !self.stopped, ServerDirectory.shared.authorizes(api) else { return }
                self.play(tracks, startAt: nil, shuffle: true, serverID: api.serverID)
            })
        }
        let list = CPListTemplate(title: title, sections: [])
        showLocalPage(in: list, count: albums.count, actions: items) { [weak self] i in self?.browseItem(albums[i], source: source) }
        push(list)
    }

    /// `playlistKey`: playing from this list counts as playing that playlist.
    /// `album`: playing from this list counts as picking that album (Recently Played).
    private func pushTracks(title: String, tracks: [PlexMetadata], serverID: String? = nil, playlistKey: String? = nil,
                            numbered: Bool = false, album: PlexMetadata? = nil) {
        guard let selectedID = serverID ?? self.serverID else { return }
        let owner = AudioPlayer.Entry.owner(for: selectedID)
        let playable = tracks.filter { $0.kind == .track }
        let play: (Int?, Bool) -> Void = { [weak self] index, shuffle in
            guard let self, !self.stopped, owner == AudioPlayer.Entry.owner(for: selectedID) else { return }
            if let album {
                ManualPlays.record(albumKey: album.ratingKey, title: album.title, art: album.thumb, serverID: selectedID)
            }
            if let playlistKey { PlaylistPlays.record(playlistKey, serverID: selectedID) }
            self.play(playable, startAt: index, shuffle: shuffle, serverID: selectedID)
        }
        var items: [CPListItem] = []
        if playable.count > 1 {
            // In order, even with shuffle on (a song picked below keeps shuffle on).
            items.append(row("Play", icon: "play.fill") { play(nil, false) })
            items.append(row("Shuffle", icon: "shuffle") { play(nil, true) })
        }
        let list = CPListTemplate(title: title, sections: [])
        showLocalPage(in: list, count: playable.count, actions: items) { [weak self] i in
            let track = playable[i]
            return self?.trackItem(track, number: numbered ? (track.index ?? i + 1) : nil) { play(i, false) }
        }
        push(list)
    }

    private func pushDownloadedTracks(title: String, records: [DownloadRecord]) {
        let shuffle = row("Shuffle Offline", icon: "shuffle") { [weak self] in self?.playDownloads(records, shuffle: true) }
        let list = CPListTemplate(title: title, sections: [])
        showLocalPage(in: list, count: records.count, actions: [shuffle]) { [weak self] index in
            let rec = records[index]
            return self?.trackItem(rec.metadata, localArt: DownloadStore.posterURL(id: rec.id)) { [weak self] in
                self?.playDownloads(records, startAt: index)
            }
        }
        push(list)
    }

    // MARK: Now Playing

    private func setUpNowPlaying() {
        let np = CPNowPlayingTemplate.shared
        np.add(self)
        np.isUpNextButtonEnabled = true
        np.upNextTitle = "Up Next"
        np.isAlbumArtistButtonEnabled = true
        updateNowPlayingButtons()
        observePlayer()
        observePlayState()
    }

    /// Shuffle, repeat, favorite and Start Radio. The heart follows the current song.
    private func updateNowPlayingButtons() {
        var buttons: [CPNowPlayingButton] = modeButtons.all
        if let entry = player.current, entry.isCurrentOwner {
            let fav = MediaPreferences.shared.isFavorite(entry.track, scope: entry.scope)
            if let image = UIImage(systemName: fav ? "heart.fill" : "heart") {
                buttons.append(CPNowPlayingImageButton(image: image) { [weak self] _ in
                    guard self?.player.current == entry, entry.isCurrentOwner else { return }
                    MediaPreferences.shared.toggle(entry.track, scope: entry.scope)
                    self?.updateNowPlayingButtons()
                })
            }
            if NetworkMonitor.shared.isConnected, entry.authorizedAPI != nil, let image = UIImage(systemName: "dot.radiowaves.left.and.right") {
                buttons.append(CPNowPlayingImageButton(image: image) { [weak self] _ in
                    Task { await self?.startRadio(from: entry) }
                })
            }
        }
        CPNowPlayingTemplate.shared.updateNowPlayingButtons(buttons)
    }

    /// What re-draws the Now Playing buttons: only the song. Seeking and play/pause leave it
    /// alone, since every re-draw made CarPlay flash the shuffle button.
    static func buttonsKey(_ player: AudioPlayer) -> UUID? { player.current?.id }

    /// Re-draws the buttons when the song changes.
    private func observePlayer() {
        guard !stopped else { return }
        withObservationTracking {
            _ = Self.buttonsKey(player)
        } onChange: { [weak self] in
            Task { @MainActor in
                guard let self, !self.stopped else { return }
                self.updateNowPlayingButtons()
                self.updatePlayingIndicators()
                self.extendSongQueueIfNeeded()
                self.loadHome()
                self.observePlayer()
            }
        }
    }

    private func observePlayState() {
        guard !stopped else { return }
        withObservationTracking {
            _ = player.isPlaying
        } onChange: { [weak self] in
            Task { @MainActor in
                guard let self, !self.stopped else { return }
                self.updatePlayingIndicators()
                self.extendSongQueueIfNeeded()
                self.loadHome()
                self.observePlayState()
            }
        }
    }

    private func startRadio(from entry: AudioPlayer.Entry) async {
        guard player.current == entry, let api = entry.authorizedAPI else { return }
        let songs = try? await MusicRadio.tracks(seed: entry.track, api: api)
        guard !stopped, player.current == entry, ServerDirectory.shared.authorizes(api) else { return }
        guard let tracks = songs, tracks.count > 1 else {
            return showAlert("Couldn't start radio for this song.")
        }
        play(tracks, startAt: 0, shuffle: false, serverID: api.serverID)
    }

    nonisolated func nowPlayingTemplateUpNextButtonTapped(_ nowPlayingTemplate: CPNowPlayingTemplate) {
        MainActor.assumeIsolated {
            let upcoming = player.upcoming
            guard !upcoming.isEmpty else { return showAlert("Nothing else in the queue.") }
            let items = upcoming.prefix(maxItems).map { entry in
                trackItem(entry.track) { [weak self] in
                    guard let self, let index = self.player.queue.firstIndex(where: { $0.id == entry.id }) else { return }
                    self.player.skip(to: index)
                }
            }
            push(CPListTemplate(title: "Up Next", sections: [CPListSection(items: Array(items))]))
        }
    }

    nonisolated func nowPlayingTemplateAlbumArtistButtonTapped(_ nowPlayingTemplate: CPNowPlayingTemplate) {
        MainActor.assumeIsolated {
            guard let entry = player.current, let artistKey = entry.track.grandparentRatingKey, let api = entry.authorizedAPI else { return }
            Task {
                let albums = (try? await api.children(artistKey)) ?? []
                guard !self.stopped, self.player.current == entry, !albums.isEmpty, ServerDirectory.shared.authorizes(api) else { return }
                self.pushAlbumList(title: entry.track.grandparentTitle ?? "Artist", albums: albums, artistKey: artistKey, source: api)
            }
        }
    }

    // MARK: Helpers

    private func play(_ tracks: [PlexMetadata], startAt: Int?, shuffle: Bool, serverID: String? = nil) {
        guard !tracks.isEmpty, let sid = serverID ?? self.serverID else { return }
        libraryPlaybackChoice = UUID()
        songContinuation = nil
        nextSongsTask?.cancel()
        nextSongsTask = nil
        player.play(tracks, serverID: sid, startAt: startAt, shuffle: shuffle)
        showNowPlaying()
    }

    private func playDownloads(_ records: [DownloadRecord], startAt: Int? = nil, shuffle: Bool = false) {
        libraryPlaybackChoice = UUID()
        songContinuation = nil
        nextSongsTask?.cancel()
        nextSongsTask = nil
        player.play(downloads: records, startAt: startAt, shuffle: shuffle, localFilesOnly: true)
        showNowPlaying()
    }

    private func showNowPlaying() {
        if !(interface.topTemplate is CPNowPlayingTemplate) {
            interface.pushTemplate(CPNowPlayingTemplate.shared, animated: true, completion: nil)
        }
    }

    private func push(_ template: CPTemplate) {
        interface.pushTemplate(template, animated: true, completion: nil)
    }

    private func showAlert(_ text: String) {
        let alert = CPAlertTemplate(titleVariants: [text], actions: [
            CPAlertAction(title: "OK", style: .cancel) { [weak self] _ in self?.interface.dismissTemplate(animated: true, completion: nil) },
        ])
        interface.presentTemplate(alert, animated: true, completion: nil)
    }

    /// Why server content isn't showing, with a way to try again.
    private func showUnavailable(_ what: String, in template: CPListTemplate) {
        let text: String
        if !NetworkMonitor.shared.isConnected {
            text = "No connection – your downloads are under Downloads."
        } else if StandaloneServer.liveAPI == nil {
            text = "Couldn't reach \(StandaloneServer.server?.name ?? "your server")."
        } else {
            text = "Couldn't load \(what)."
        }
        template.updateSections([CPListSection(items: [
            CPListItem(text: text, detailText: nil),
            row("Try Again", icon: "arrow.clockwise") { [weak self] in await self?.reload() },
        ])])
    }

    private func row(_ title: String, detail: String? = nil, icon: String?, action: @escaping @MainActor () async -> Void) -> CPListItem {
        let li = CPListItem(text: title, detailText: detail, image: icon.flatMap { UIImage(systemName: $0) })
        li.accessoryType = .disclosureIndicator
        li.handler = { _, done in
            Task { @MainActor in
                await action()
                done()
            }
        }
        return li
    }

    /// A song row: album art, "3. Title" when numbered, artist and length, and the playing
    /// indicator while it's the song playing.
    private func trackItem(_ t: PlexMetadata, number: Int? = nil, localArt: URL? = nil, action: @escaping @MainActor () -> Void) -> CPListItem {
        let li = CPListItem(text: number.map { "\($0). \(t.title)" } ?? t.title,
                            detailText: [t.grandparentTitle ?? t.originalTitle, Fmt.clock(seconds: Double(t.duration ?? 0) / 1000)]
                                .compactMap { $0 }.joined(separator: " · "))
        li.handler = { _, done in
            action()
            done()
        }
        li.playingIndicatorLocation = .trailing
        li.isPlaying = player.current?.track.ratingKey == t.ratingKey
        songRows[t.ratingKey, default: .weakObjects()].add(li)
        if let localArt, let img = UIImage(contentsOfFile: localArt.path) {
            li.setImage(img)
        } else {
            Task { if let img = await artwork(t.parentThumb ?? t.thumb) { li.setImage(img) } }
        }
        return li
    }

    /// Moves the playing indicator to the song now playing.
    private func updatePlayingIndicators() {
        let playing = player.current?.track.ratingKey
        for (key, rows) in songRows {
            for li in rows.allObjects { li.isPlaying = key == playing }
            if rows.allObjects.isEmpty { songRows[key] = nil }
        }
    }

    private func item(_ m: PlexMetadata, detail: String?, action: @escaping @MainActor () async -> Void) -> CPListItem {
        let li = CPListItem(text: m.title, detailText: detail)
        li.accessoryType = .disclosureIndicator
        li.handler = { _, done in
            Task { @MainActor in
                await action()
                done()
            }
        }
        Task { if let img = await artwork(m.thumb ?? m.composite) { li.setImage(img) } }
        return li
    }

    private func artwork(_ path: String?, serverID: String? = nil) async -> UIImage? {
        let source = serverID.flatMap { ServerDirectory.shared.api(for: $0) } ?? api
        guard let url = source?.imageURL(path, width: 160, height: 160) else { return nil }
        return await ImageLoader.shared.image(for: url)
    }

    /// A row of artwork tiles with a name under each (and a subtitle on iOS 26: artist or song
    /// count). iOS 17.4–25 shows names under the images; older versions show images only.
    static func tileRow(_ text: String, tiles: [(image: UIImage, title: String, subtitle: String?)]) -> CPListImageRowItem {
        if #available(iOS 26.0, *) {
            let elements = tiles.map { CPListImageRowItemRowElement(image: $0.image, title: $0.title, subtitle: $0.subtitle) }
            return CPListImageRowItem(text: text, elements: elements, allowsMultipleLines: false)
        } else if #available(iOS 17.4, *) {
            return CPListImageRowItem(text: text, images: tiles.map(\.image), imageTitles: tiles.map(\.title))
        } else {
            return CPListImageRowItem(text: text, images: tiles.map(\.image))
        }
    }

    /// Swaps in loaded artwork, keeping each tile's name.
    static func setTileImages(_ images: [UIImage], in row: CPListImageRowItem) {
        if #available(iOS 26.0, *) {
            for (element, image) in zip(row.elements, images) { element.image = image }
            row.elements = row.elements
        } else {
            row.update(images)
        }
    }

    /// A white symbol on a slate tile, for mixes and placeholders.
    static func symbolTile(_ name: String) -> UIImage {
        let size = CGSize(width: 120, height: 120)
        return UIGraphicsImageRenderer(size: size).image { ctx in
            UIColor(AppTheme.surface).setFill()
            UIBezierPath(roundedRect: CGRect(origin: .zero, size: size), cornerRadius: 16).fill()
            let config = UIImage.SymbolConfiguration(pointSize: 46, weight: .semibold)
            if let symbol = UIImage(systemName: name, withConfiguration: config)?.withTintColor(UIColor(AppTheme.accent), renderingMode: .alwaysOriginal) {
                symbol.draw(at: CGPoint(x: (size.width - symbol.size.width) / 2, y: (size.height - symbol.size.height) / 2))
            }
        }
    }

    private func showMessage(_ text: String, in template: CPListTemplate) {
        template.updateSections([CPListSection(items: [CPListItem(text: text, detailText: nil)])])
    }
}
