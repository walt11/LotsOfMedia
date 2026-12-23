import SwiftUI
import TVServices

/// Apple TV app state: the Plex account, the chosen server and its connection.
/// Built on the same Plex layer as the iPhone app (PlexAccount, ServerDirectory, ConnectionResolver).
@MainActor @Observable
final class TVSession {
    enum Status: Equatable { case idle, connecting, connected, failed(String) }

    private(set) var token: String? = Keychain.string(for: "accountToken")
    /// Starts as the profile from last time (just its ID), so nothing waits on plex.tv to know who's watching.
    private(set) var user: PlexUser? = UserDefaults.standard.string(forKey: "currentUserUUID").map { PlexUser(uuid: $0) } {
        // The profile in use, for what's kept per profile (Live TV's recent channels), as on iPhone.
        didSet { UserDefaults.standard.set(user?.uuid, forKey: "currentUserUUID") }
    }
    private(set) var servers: [PlexServer] = ServerDirectory.shared.servers
    private(set) var api: PlexServerAPI?
    private(set) var status: Status = .idle
    private(set) var sections: [PlexDirectory] = []
    private(set) var homeUsers: [PlexHomeUser] = []
    private(set) var currentHomeUser: PlexHomeUser?
    /// The Plex Home profiles have been looked up (so whether to ask "Who's Watching?" is known).
    private(set) var homeUsersLoaded = false
    private(set) var profileLoadFailed = false
    private(set) var accountGeneration = UUID()
    var needsProfileChoice: Bool {
        selectedServer?.isJellyfin != true && token != nil &&
            (homeUsers.count > 1 || homeUsers.contains(where: \.isProtected))
    }
    var profileScope: String {
        let profile = selectedServer?.isJellyfin == true ? selectedServer?.jellyfinUserID : user?.uuid
        return TVHomePinStore.scope(server: selectedServer?.id ?? "none", user: profile ?? "local")
    }
    /// Bumped after playback or watch-state changes so pages reload.
    var contentVersion = 0
    let homePins = TVHomePinStore()
    let weather = TVWeatherStore()
    var selectedServerID: String? = UserDefaults.standard.string(forKey: "selectedServerID") {
        didSet {
            UserDefaults.standard.set(selectedServerID, forKey: "selectedServerID")
            MediaVersionChoice.serverID = selectedServerID ?? ""
        }
    }

    /// Signed in to Plex, or to at least one Jellyfin server.
    var isSignedIn: Bool { token != nil || servers.contains(where: \.isJellyfin) }
    @ObservationIgnored private var lastContentRefresh = Date()

    /// Back in the app after a while: reload server-driven pages (Continue Watching, progress,
    /// watched marks) so changes made on other devices show up. At most once a minute.
    func refreshContentIfStale() {
        guard status == .connected, Date().timeIntervalSince(lastContentRefresh) > 60 else { return }
        lastContentRefresh = Date()
        contentVersion += 1
        Task { await refreshSections() }
    }

    /// Picks up libraries added since connecting, or ones that failed to load then. A failure
    /// keeps what's there.
    func refreshSections() async {
        guard status == .connected, let api else { return }
        let gen = generation
        guard let fresh = try? await api.sections(), gen == generation, fresh != sections else { return }
        sections = fresh
    }

    var selectedServer: PlexServer? {
        servers.first { $0.id == selectedServerID } ?? servers.first { $0.owned } ?? servers.first
    }
    var isLocalConnection: Bool {
        guard let api, let server = selectedServer else { return false }
        return server.connections.first { $0.uri == api.baseURL.absoluteString }?.local ?? false
    }
    /// Connected through a Plex relay (slow): Automatic quality converts instead of playing the original.
    var isRelayConnection: Bool {
        guard let api, let server = selectedServer else { return false }
        return server.connections.first { $0.uri == api.baseURL.absoluteString }?.relay ?? false
    }
    /// Changes whenever the account, profile or server does: work started before then is stale
    /// and drops its result instead of restoring an old connection.
    @ObservationIgnored private var generation = UUID()

    init() {
        #if DEBUG
        if ProcessInfo.processInfo.arguments.contains("-tvLiveSample") {
            // UI tests use their own, in-memory server.
            let sample = PlexServer(name: "Sample", clientIdentifier: "jellyfin:sample", accessToken: nil,
                                    owned: true, connections: [], isManual: true)
            servers = [sample]
            api = PlexServerAPI(baseURL: URL(string: "http://127.0.0.1:1")!, token: nil, serverID: sample.id)
            homeUsersLoaded = true
            status = .connected
            return
        }
        #endif
        // Back online after a drop (router restart, Wi-Fi blip): reconnect instead of staying failed.
        NetworkMonitor.shared.onChange { [weak self] connected in
            guard let self, connected, self.isSignedIn, case .failed = self.status else { return }
            Task { await self.connect() }
        }
    }

    /// The account that signed in (Home user switches are made with it).
    private var primaryToken: String? { Keychain.string(for: "primaryAccountToken") ?? token }

    /// Sections the TV shows: movies, shows and music.
    var browsableSections: [PlexDirectory] { sections.filter { ["movie", "show", "artist"].contains($0.type ?? "") } }
    var photoSections: [PlexDirectory] { sections.filter { $0.type == "photo" } }

    func bootstrap() async {
        #if DEBUG
        if ProcessInfo.processInfo.arguments.contains("-tvLiveSample") { return }
        #endif
        guard let token else {
            homeUsersLoaded = true
            if isSignedIn { await connect() }   // Jellyfin only
            return
        }
        // Servers known from last time connect right away; plex.tv is checked alongside.
        if user != nil, !servers.isEmpty {
            Task { await refreshAccount(token: token, reconnectIfNeeded: true) }
        } else {
            await refreshAccount(token: token, reconnectIfNeeded: false)
        }
        async let profiles: Void = loadHomeUsers()
        await connect()
        await profiles
    }

    private func refreshAccount(token: String, reconnectIfNeeded: Bool) async {
        let gen = generation
        guard let session = try? await PlexAccount.prepareSession(token: token), gen == generation else { return }
        user = session.user
        await reconcile(session.servers, reconnect: reconnectIfNeeded)
    }

    private func reconcile(_ discovered: [PlexServer], reconnect: Bool) async {
        let previous = selectedServer
        ServerDirectory.shared.setDiscovered(discovered)
        servers = ServerDirectory.shared.servers
        let next = selectedServer
        let changed = previous?.id != next?.id || previous?.accessToken != next?.accessToken ||
            previous?.connections != next?.connections || (api != nil && api?.token != next?.accessToken)
        selectedServerID = next?.id
        if changed { beginIdentityChange() }
        guard reconnect, next != nil else { return }
        if changed { await connect() }
        else if case .failed = status { await connect() }
    }

    func signIn(token newToken: String) async throws {
        let gen = generation
        let session = try await PlexAccount.prepareSession(token: newToken)
        guard gen == generation else { throw CancellationError() }
        beginIdentityChange()
        Keychain.set(newToken, for: "accountToken")
        Keychain.set(newToken, for: "primaryAccountToken")
        homeUsers = []; homeUsersLoaded = false; profileLoadFailed = false
        accountGeneration = UUID()
        token = newToken
        user = session.user
        currentHomeUser = nil
        ServerDirectory.shared.replaceSessionServers(session.servers)
        servers = ServerDirectory.shared.servers
        if selectedServer == nil || !servers.contains(where: { $0.id == selectedServerID }) {
            selectedServerID = (servers.first { $0.owned } ?? servers.first)?.id
        }
        async let profiles: Void = loadHomeUsers()
        await connect()
        await profiles
    }

    func signOut() {
        generation = UUID()
        accountGeneration = UUID()
        streamChoices.removeAll()
        // While the connection is still here: their last progress goes to the server.
        TVMusicPlayer.shared.stop()
        TVLiveNow.shared.stop()
        Keychain.set(nil as Data?, for: "accountToken")
        Keychain.set(nil as Data?, for: "primaryAccountToken")
        TailscaleDirectory.saved = nil
        ServerDirectory.shared.replaceSessionServers([])
        LibraryCache.clear()
        token = nil; user = nil; api = nil; sections = []; homeUsers = []; currentHomeUser = nil
        servers = ServerDirectory.shared.servers
        selectedServerID = selectedServer?.id
        homeUsersLoaded = true; profileLoadFailed = false
        status = .idle
        LiveTVStore.shared.clearSession()
        TopShelfSnapshot.clear()
        TVTopShelfContentProvider.topShelfContentDidChange()
        TVSpotlight.shared.reset()
        if !servers.isEmpty { Task { await connect() } }
    }

    /// A Jellyfin server just signed in to: saved, selected and connected.
    func addJellyfin(_ server: PlexServer) async {
        beginIdentityChange()
        ServerDirectory.shared.upsert(server)
        if let uri = server.connections.first?.uri { ServerDirectory.shared.setEndpoint(uri, for: server.id) }
        servers = ServerDirectory.shared.servers
        selectedServerID = server.id
        await connect()
    }

    /// Looks up the Plex account's servers again (a server added or shared since).
    func refreshServers() async throws {
        guard let token else { throw PlexError.notSignedIn }
        let gen = generation
        let discovered = try await PlexAccount.servers(token: token)
        try Task.checkCancellation()
        guard gen == generation else { throw CancellationError() }
        await reconcile(discovered, reconnect: true)
    }

    /// Verify the address the viewer entered, then use that same connection. Racing
    /// automatic addresses here could switch right back to a relay after a successful test.
    func addPlexServer(address: String, serverToken: String?, expectedID: String? = nil) async throws {
        let gen = generation
        let result = try await PlexRoute.verify(address: address, explicitToken: serverToken,
                                                  accountToken: token, servers: servers, expectedID: expectedID)
        try Task.checkCancellation()
        guard gen == generation else { throw CancellationError() }
        let server = result.server
        beginIdentityChange()
        ServerDirectory.shared.upsert(server)
        ServerDirectory.shared.setEndpoint(result.api.baseURL.absoluteString, for: server.id)
        servers = ServerDirectory.shared.servers
        selectedServerID = server.id
        api = result.api
        sections = result.sections
        status = .connected
        contentVersion += 1
    }

    /// Removes a Jellyfin server (signing out of it) or a Plex server added by address.
    func removeServer(_ server: PlexServer) async {
        let active = selectedServer?.id == server.id
        if active { beginIdentityChange() }
        ServerDirectory.shared.remove(id: server.id)
        servers = ServerDirectory.shared.servers
        if server.isJellyfin { Task { await JellyfinAuth.signOut(server) } }
        if active {
            selectedServerID = (servers.first { $0.owned } ?? servers.first)?.id
            await connect()
        }
    }

    func select(_ server: PlexServer) async {
        guard server.id != selectedServer?.id || status != .connected else { return }
        beginIdentityChange()
        selectedServerID = server.id
        await connect()
    }

    /// Before switching account, profile or server: playback from the old one stops (reporting its
    /// progress to the old connection), and in-flight connections are made stale.
    private func beginIdentityChange() {
        generation = UUID()
        streamChoices.removeAll()
        TVMusicPlayer.shared.stop()
        TVLiveNow.shared.stop()
        LiveTVStore.shared.clearSession()
        TopShelfSnapshot.clear()
        TVTopShelfContentProvider.topShelfContentDidChange()
        TVSpotlight.shared.reset()
        api = nil
        sections = []
        status = .idle
    }

    /// Tries a few times before giving up: on first launch tvOS asks for local network access
    /// while the first attempt is under way, so that attempt can fail on its own.
    func connect() async {
        guard selectedServer != nil else { return }
        let gen = generation
        for attempt in 0..<3 {
            await connectOnce(gen)
            if gen != generation || status == .connected || Task.isCancelled || attempt == 2 { return }
            try? await Task.sleep(for: .seconds(attempt == 0 ? 2 : 5))
        }
    }

    /// Every await is followed by a generation check: a sign-out or switch while resolving
    /// wins, and this attempt's result (or error) is dropped.
    private func connectOnce(_ gen: UUID) async {
        guard gen == generation, let server = selectedServer else { if gen == generation { status = .idle }; return }
        status = .connecting
        do {
            let uri = try await ConnectionResolver.resolve(server)
            guard gen == generation else { return }
            guard let url = URL(string: uri) else { throw PlexError.noReachableConnection }
            let api = PlexServerAPI(baseURL: url, token: server.accessToken, serverID: server.id)
            let loaded = try await api.sections()
            guard gen == generation else { return }
            self.api = api
            sections = loaded
            status = .connected
            contentVersion += 1
        } catch {
            guard gen == generation else { return }
            api = ServerDirectory.shared.api(for: server.id)
            status = .failed(error.localizedDescription)
        }
    }

    // MARK: Plex Home

    func loadHomeUsers() async {
        guard let primaryToken else { homeUsersLoaded = true; return }
        profileLoadFailed = false
        let token = primaryToken
        do {
            let users = try await PlexAccount.homeUsers(token: token)
            guard token == self.primaryToken else { return }
            guard !users.isEmpty else { throw PlexError.invalidResponse }
            homeUsers = users
            homeUsersLoaded = true
        } catch {
            guard token == self.primaryToken else { return }
            profileLoadFailed = true
            homeUsersLoaded = false
        }
    }

    /// Plex Home profiles belong to the Plex account: not offered while a Jellyfin server is in use.
    var canSwitchUsers: Bool { homeUsers.count > 1 && selectedServer?.isJellyfin != true }
    /// Signed in to the selected server as this Jellyfin user (nil for a Plex server).
    var jellyfinUser: String? { selectedServer?.isJellyfin == true ? selectedServer?.jellyfinUserName ?? "Jellyfin user" : nil }

    func switchUser(_ homeUser: PlexHomeUser, pin: String?) async throws {
        guard let primaryToken else { throw PlexError.notSignedIn }
        let gen = generation
        let userToken = try await PlexAccount.switchUser(homeUser, pin: pin, token: primaryToken)
        let session = try await PlexAccount.prepareSession(token: userToken)
        guard gen == generation else { throw CancellationError() }
        // The profile already in use (its PIN just checked at "Who's Watching?"): keep its
        // connection, music queue and Top Shelf instead of starting over.
        if session.user.uuid != nil, session.user.uuid == user?.uuid {
            Keychain.set(userToken, for: "accountToken")
            token = userToken
            currentHomeUser = homeUser
            return
        }
        beginIdentityChange()
        Keychain.set(userToken, for: "accountToken")
        token = userToken
        user = session.user
        currentHomeUser = homeUser
        ServerDirectory.shared.replaceSessionServers(session.servers)
        servers = ServerDirectory.shared.servers
        selectedServerID = selectedServer?.id
        await connect()
    }

    // Only explicit picks on the detail page outrank language defaults.
    private var streamChoices: [String: LanguagePreference.Change] = [:]
    func setStreamChoice(for item: PlexMetadata, part: PlexPart, audio: Int?, subtitle: Int?) {
        let key = "\(item.ratingKey)|\(part.id)"
        var choice = streamChoices[key] ?? .init()
        if let audio { choice.audioStreamID = audio }
        if let subtitle { choice.subtitleStreamID = subtitle }
        streamChoices[key] = choice
    }

    func streamChoice(for item: PlexMetadata) -> LanguagePreference.Change {
        guard let part = item.primaryPart else { return .init() }
        return streamChoices["\(item.ratingKey)|\(part.id)"] ?? .init()
    }

    func applyingPreferredStreams(to item: PlexMetadata, api: PlexServerAPI) async -> PlexMetadata {
        let scope = TVLanguagePreference.scope(session: self)
        let explicit = streamChoice(for: item)
        var change = LanguagePreference.change(for: item.primaryPart, audio: TVLanguagePreference.audio(scope: scope),
                                                subtitle: TVLanguagePreference.subtitle(scope: scope)) ?? .init()
        if let audio = explicit.audioStreamID { change.audioStreamID = audio }
        if let sub = explicit.subtitleStreamID { change.subtitleStreamID = sub }
        guard change != .init() else { return item }
        if let part = item.primaryPart,
           (change.audioStreamID == nil || change.audioStreamID == part.selectedAudio?.id),
           (change.subtitleStreamID == nil || change.subtitleStreamID == (part.selectedSubtitle?.id ?? 0)) { return item }
        return await api.playbackSelection(item, applying: change)
    }

    // MARK: Helpers

    func imageURL(_ path: String?, width: Int, height: Int) -> URL? {
        if let path, path.hasPrefix("http") { return URL(string: path) }
        // The last known address while offline, so cached artwork still shows.
        let api = self.api ?? selectedServer.flatMap { ServerDirectory.shared.api(for: $0.id) }
        return api?.imageURL(path, width: width, height: height)
    }

    /// Your 1–5 star rating (0 clears it), saved on the server.
    func rate(_ item: PlexMetadata, stars: Int) async {
        guard let api else { return }
        try? await api.rate(item.ratingKey, rating: stars == 0 ? nil : Double(stars * 2))
        contentVersion += 1
    }

    func setWatched(_ item: PlexMetadata, _ watched: Bool) async {
        guard let api else { return }
        if watched { try? await api.scrobble(item.ratingKey) } else { try? await api.unscrobble(item.ratingKey) }
        contentVersion += 1
    }
}


// MARK: Home pins and Top Shelf

extension TVSession {
    var homePinScope: String? {
        guard let api else { return nil }
        let identity = api.isJellyfin ? selectedServer?.jellyfinUserID : user?.uuid
        guard let identity, !identity.isEmpty else { return nil }
        return TVHomePinStore.scope(server: api.serverID, user: identity)
    }

    var pinnedHomeItems: [TVHomePin] { homePins.settings(for: homePinScope).pins }
    var showsPinsInTopShelf: Bool { homePins.settings(for: homePinScope).showsInTopShelf }

    func toggleHomePin(_ pin: TVHomePin) {
        guard status == .connected, let scope = homePinScope else { return }
        homePins.toggle(pin, for: scope)
        publishTopShelf()
    }

    func togglePinnedTopShelf() {
        guard status == .connected, let scope = homePinScope else { return }
        homePins.setTopShelf(!showsPinsInTopShelf, for: scope)
        publishTopShelf()
    }

    func pinnedPlaylist(_ key: String) async -> PlexMetadata? {
        guard let api, let scope = homePinScope,
              let playlist = try? await api.metadata(key), playlist.kind == .playlist,
              !Task.isCancelled, scope == homePinScope, api.token == self.api?.token else { return nil }
        return playlist
    }

    func publishTopShelf(continueWatching watching: [PlexMetadata]? = nil) {
        guard status == .connected, let api else { return }
        let scope = homePinScope
        let profile = api.isJellyfin ? nil : user?.uuid
        let previous = TopShelfSnapshot.load()
        let current = previous?.serverID == api.serverID && previous?.userID == profile && previous?.pinScope == scope
        let watchingItems = watching.map { items in
            items.prefix(10).map { item in
                TopShelfSnapshot.Item(ratingKey: item.ratingKey, title: item.tvCardTitle,
                                      subtitle: item.kind == .episode ? item.subtitleLine : Fmt.remaining(ms: item.duration, offset: item.viewOffset),
                                      imageURL: imageURL(item.posterThumb, width: 600, height: 900), progress: item.progress)
            }
        } ?? (current ? previous?.items ?? [] : [])
        let settings = homePins.settings(for: scope)
        let pins = settings.showsInTopShelf ? settings.pins.prefix(12).map { pin in
            TopShelfSnapshot.Pin(kind: pin.kind, key: pin.key, title: pin.title, subtitle: pin.subtitle,
                                 imageURL: imageURL(pin.art, width: 640, height: 360))
        } : []
        TopShelfSnapshot(pins: pins, pinScope: scope, items: watchingItems, serverID: api.serverID, userID: profile,
                         userName: canSwitchUsers ? currentHomeUser?.title ?? user?.title : nil, posterArt: true).save()
        TVTopShelfContentProvider.topShelfContentDidChange()
    }
}

struct TVHomePin: Codable, Equatable, Identifiable {
    var kind: TopShelfSnapshot.PinKind
    var key: String
    var title: String
    var subtitle: String? = nil
    var art: String? = nil
    var id: String { kind.rawValue + ":" + key }

    static func library(_ section: PlexDirectory) -> Self {
        Self(kind: .library, key: section.key, title: section.title, art: section.art ?? section.thumb)
    }

    static func playlist(_ item: PlexMetadata) -> Self {
        Self(kind: .playlist, key: item.ratingKey, title: item.title, art: item.posterThumb ?? item.thumb)
    }

    static func channel(_ channel: LiveChannel) -> Self {
        Self(kind: .channel, key: channel.id, title: channel.title, subtitle: channel.number, art: channel.thumb)
    }
}

@MainActor @Observable
final class TVHomePinStore {
    struct Settings: Codable {
        var pins: [TVHomePin] = []
        var showsInTopShelf = false
    }

    @ObservationIgnored private let defaults: UserDefaults
    private var profiles: [String: Settings]
    private static let storageKey = "tv.homePins"

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
        profiles = defaults.data(forKey: Self.storageKey)
            .flatMap { try? JSONDecoder().decode([String: Settings].self, from: $0) } ?? [:]
    }

    static func scope(server: String, user: String) -> String { "\(server.utf8.count):\(server)\(user)" }

    func settings(for scope: String?) -> Settings { scope.flatMap { profiles[$0] } ?? Settings() }

    func toggle(_ pin: TVHomePin, for scope: String) {
        guard !pin.key.isEmpty else { return }
        var updated = settings(for: scope)
        if let index = updated.pins.firstIndex(where: { $0.id == pin.id }) {
            updated.pins.remove(at: index)
        } else {
            updated.pins.append(pin)
        }
        save(updated, for: scope)
    }

    func setTopShelf(_ enabled: Bool, for scope: String) {
        var updated = settings(for: scope)
        updated.showsInTopShelf = enabled
        save(updated, for: scope)
    }

    private func save(_ settings: Settings, for scope: String) {
        profiles[scope] = settings
        if let data = try? JSONEncoder().encode(profiles) { defaults.set(data, forKey: Self.storageKey) }
    }
}
