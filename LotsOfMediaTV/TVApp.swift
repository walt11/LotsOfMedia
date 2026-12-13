import SwiftUI

@main
struct LotsOfMediaTVApp: App {
    @State private var session = TVSession()

    init() {
        MainActor.assumeIsolated {
            TVTabBarFocusWatcher.start()
        }
    }

    var body: some Scene {
        WindowGroup {
            Group {
                #if DEBUG
                if ProcessInfo.processInfo.arguments.contains("-tvServerPickerSample") { TVAddPlexServerView() }
                else if ProcessInfo.processInfo.arguments.contains("-designReview") { TVDesignReviewView() }
                else { TVRootView() }
                #else
                TVRootView()
                #endif
            }
                .environment(session)
                .preferredColorScheme(.dark)
                .tint(.white)
                .task {
                    #if DEBUG
                    if ProcessInfo.processInfo.arguments.contains("-designReview") ||
                        ProcessInfo.processInfo.arguments.contains("-tvServerPickerSample") { return }
                    #endif
                    await session.bootstrap()
                }
        }
    }
}

struct TVRootView: View {
    @Environment(\.scenePhase) private var scenePhase
    @Environment(TVSession.self) private var session
    @State private var tab: Tab = .home
    @State private var homePath = NavigationPath()
    @State private var playRequest: TVPlayRequest?
    /// A Top Shelf item's page, shown over the app so Back always returns to where you were
    /// (pushed onto Home's stack before it had appeared, Back left the app instead of popping it).
    @State private var openedItem: PlexMetadata?
    @State private var openedLibrary: TVLibraryShortcut?
    @State private var unavailablePin = false
    @State private var showingWeatherForecast = false
    /// Once per launch.
    @State private var confirmedAccount: UUID?
    /// A Top Shelf link waiting on "Who's Watching?": opened once someone's picked.
    @State private var pendingLink: URL?
    private var live: LiveTVStore { .shared }
    private var music: TVMusicPlayer { .shared }

    enum Tab: Hashable { case home, library, live, nowPlaying, search, settings }

    var body: some View {
        if !session.isSignedIn {
            TVSignInView()
        } else {
            TabView(selection: $tab) {
                NavigationStack(path: $homePath) {
                    if !hidesDashboardForProfileSelection {
                        TVHomeView(openChannel: { key in Task { await openPinnedChannel(key) } }).tvDestinations()
                    } else { Color.clear }
                }
                    .tabItem { Label("Home", systemImage: "house") }.tag(Tab.home)
                if live.isAvailable {
                    NavigationStack { TVLiveTVView().tvDestinations() }
                        .tabItem { Label("Live TV", systemImage: "antenna.radiowaves.left.and.right") }.tag(Tab.live)
                }
                NavigationStack { TVLibraryView().tvDestinations() }
                    .tabItem { Label("Library", systemImage: "film.stack") }.tag(Tab.library)
                if music.isActive {
                    TVNowPlayingView()
                        .tabItem { Label("Now Playing", systemImage: "waveform") }.tag(Tab.nowPlaying)
                }
                NavigationStack { TVSearchView().tvDestinations() }
                    .tabItem { Label("Search", systemImage: "magnifyingglass") }.tag(Tab.search)
                NavigationStack { TVSettingsView() }
                    .tabItem { Label("Settings", systemImage: "gearshape") }.tag(Tab.settings)
            }
            .background {
                if !hidesDashboardForProfileSelection {
                    TimelineView(.everyMinute) { context in
                        TVStatusTabAccessory(date: context.date, place: session.weather.place,
                                             conditions: session.weather.snapshot?.conditions) {
                            showingWeatherForecast = true
                        }
                    }
                    .frame(width: 0, height: 0)
                    // The native tab bar can rebuild its accessory slots when the selected tab changes.
                    .id(tab)
                }
            }
            .id(session.profileScope)
            .opacity(hidesDashboardForProfileSelection ? 0 : 1)
            .disabled(hidesDashboardForProfileSelection)
            .accessibilityHidden(hidesDashboardForProfileSelection)
            .overlay {
                if hidesDashboardForProfileSelection {
                    if session.profileLoadFailed {
                        VStack(spacing: 30) {
                            Text("Couldn’t verify your Plex profiles").font(.title2)
                            Button("Retry") { Task { await session.loadHomeUsers() } }
                            Button("Sign Out of Plex") { pendingLink = nil; session.signOut() }
                        }
                    } else if session.homeUsersLoaded {
                        TVProfilePicker { confirmedAccount = session.accountGeneration }
                    } else {
                        ProgressView("Loading profiles…")
                            .frame(maxWidth: .infinity, maxHeight: .infinity)
                    }
                }
            }
            .background(TVTheme.background.ignoresSafeArea())
            .task(id: scenePhase == .active ? session.weather.place : nil) {
                guard scenePhase == .active, session.weather.place != nil else { return }
                while !Task.isCancelled {
                    await session.weather.refresh()
                    do { try await Task.sleep(for: .seconds(60)) } catch { return }
                }
            }
            .fullScreenCover(isPresented: $showingWeatherForecast) { TVWeatherForecastView() }
            .task(id: session.status == .connected && !hidesDashboardForProfileSelection ? session.profileScope : nil) {
                guard !hidesDashboardForProfileSelection, session.status == .connected, let api = session.api else { return }
                #if DEBUG
                // Development shortcuts first, so they don't wait on the Live TV check. The sample guide
                // loads after startup settles (connecting resets the Live TV store).
                try? await Task.sleep(for: .milliseconds(500))
                guard !Task.isCancelled else { return }
                if ProcessInfo.processInfo.arguments.contains("-tvLiveSample"), let id = session.selectedServer?.id ?? session.selectedServerID { live.loadSample(serverID: id) }
                await openFromLaunchArguments()
                #endif
                // Last session's music queue comes back paused (same server only).
                async let restore: Void = music.restore(session: session)
                await live.refresh(api: api)
                await restore
            }
            .onOpenURL { url in Task { await open(url) } }
            .onChange(of: session.token == nil) { _, signedOut in
                if signedOut { confirmedAccount = nil; pendingLink = nil }
            }
            .onChange(of: hidesDashboardForProfileSelection) { _, hidden in
                guard !hidden else { return }
                guard let url = pendingLink else { return }
                pendingLink = nil
                Task { await open(url) }
            }
            // Another profile: pages and players opened as the previous one would use its access.
            .onChange(of: session.profileScope) { _, _ in
                homePath = NavigationPath()
                playRequest = nil
                openedItem = nil
                openedLibrary = nil
            }
            .onChange(of: scenePhase) { _, phase in if phase == .active { session.refreshContentIfStale() } }
            // Live TV keeps playing in its corner window only while you're on the Live TV tab.
            .onChange(of: tab) { _, new in if new != .live { TVLiveNow.shared.stop() } }
            .fullScreenCover(item: Binding(get: { TVQuickPlay.shared.request }, set: { TVQuickPlay.shared.request = $0 })) {
                TVPlayerView(request: $0)
            }
            // The open tab went away (music stopped, the server has no DVR any more): back to Home.
            .onChange(of: music.isActive) { _, active in if !active, tab == .nowPlaying { tab = .home } }
            .onChange(of: live.isAvailable) { _, available in if !available, tab == .live { tab = .home } }
            .fullScreenCover(item: $playRequest) { TVPlayerView(request: $0) }
            .fullScreenCover(item: $openedItem) { item in
                NavigationStack { TVDetailView(item: item).tvDestinations() }
                    .background(TVTheme.background.ignoresSafeArea())
            }
            .fullScreenCover(item: $openedLibrary) { library in
                NavigationStack { TVLibraryView(initialSection: library.key).tvDestinations() }
                    .background(TVTheme.background.ignoresSafeArea())
            }
            .alert("Pin Unavailable", isPresented: $unavailablePin) {
                Button("OK", role: .cancel) {}
            } message: {
                Text("This item couldn't be opened. Try again or remove the pin from Home.")
            }
        }
    }

    /// Top Shelf links: lotsofmedia://item/<key> opens it, lotsofmedia://play/<key> plays it. A link
    /// names its server: the app switches to it if it's another of yours, and ignores the link if not.
    /// A link cannot select a different household profile in place of the viewer.
    private func open(_ url: URL) async {
        guard let link = TopShelfSnapshot.tvLink(url) else { return }
        // A Plex pin always identifies its profile. Jellyfin accounts are scoped by their server connection.
        if link.kind != nil, link.user == nil {
            guard session.servers.contains(where: { $0.id == link.server && $0.isJellyfin }) else { return }
        }
        if hidesDashboardForProfileSelection { pendingLink = url; return }
        if let wanted = link.server, wanted != session.selectedServer?.id {
            guard let server = session.servers.first(where: { $0.id == wanted }) else { return }
            await session.select(server)
        }
        for _ in 0..<20 where session.status != .connected { try? await Task.sleep(for: .milliseconds(500)) }
        guard !hidesDashboardForProfileSelection else { pendingLink = url; return }
        let otherProfile = link.user != nil && link.user != session.user?.uuid
        guard let api = session.api, link.server == nil || api.serverID == link.server else { return }
        if let kind = link.kind {
            guard !otherProfile, session.showsPinsInTopShelf,
                  session.pinnedHomeItems.contains(where: { $0.kind == kind && $0.key == link.key }) else { return }
            await openPin(kind, key: link.key)
            return
        }
        let scope = session.profileScope
        guard let item = try? await api.metadata(link.key), !hidesDashboardForProfileSelection,
              scope == session.profileScope, api.token == session.api?.token else { return }
        tab = .home
        openedItem = nil
        if link.action == "play" && !otherProfile {
            playRequest = TVPlayRequest(item: item, resume: true)
        } else {
            openedItem = item
        }
    }

    private func openPin(_ kind: TopShelfSnapshot.PinKind, key: String) async {
        switch kind {
        case .library:
            tab = .home
            openedLibrary = TVLibraryShortcut(key: key)
        case .playlist:
            let scope = session.homePinScope
            let item = await session.pinnedPlaylist(key)
            guard scope == session.homePinScope else { return }
            if let item {
                tab = .home
                openedItem = item
            } else {
                unavailablePin = true
            }
        case .channel:
            await openPinnedChannel(key)
        }
    }

    private func openPinnedChannel(_ key: String) async {
        guard let api = session.api, let scope = session.homePinScope else { return }
        if live.channels.first(where: { $0.id == key }) == nil { await live.refresh(api: api) }
        guard !Task.isCancelled, scope == session.homePinScope, api.token == session.api?.token else { return }
        guard live.isAvailable, let channel = live.channels.first(where: { $0.id == key }) else { unavailablePin = true; return }
        tab = .live
        TVLiveNow.shared.watch(channel, session: session)
    }

    /// Keep the presenting view neutral until profiles arrive and while the picker opens.
    /// The tab view stays mounted so startup tasks and Top Shelf links still run.
    private var hidesDashboardForProfileSelection: Bool {
        guard confirmedAccount != session.accountGeneration, TVProfilePicker.isEnabled,
              session.token != nil, session.selectedServer?.isJellyfin != true else { return false }
        return !session.homeUsersLoaded || session.needsProfileChoice
    }

    #if DEBUG
    /// Development and screenshots: `-tvOpen <ratingKey>` opens an item, `-tvPlay <ratingKey>` plays it,
    /// `-tvTab library|live|search|settings|nowPlaying` picks a tab, `-tvMusic <albumKey>` plays an album.
    private func openFromLaunchArguments() async {
        let args = ProcessInfo.processInfo.arguments
        func value(_ flag: String) -> String? { args.firstIndex(of: flag).flatMap { args.indices.contains($0 + 1) ? args[$0 + 1] : nil } }
        guard let api = session.api else { return }
        // Let a tab that just became available (the sample Live TV tab) appear before selecting it.
        try? await Task.sleep(for: .milliseconds(300))
        if let key = value("-tvMusic"), let tracks = try? await api.children(key) { music.play(tracks, session: session) }
        switch value("-tvTab") {
        case "library": tab = .library
        case "live": tab = .live
        case "search": tab = .search
        case "settings": tab = .settings
        case "nowPlaying": tab = .nowPlaying
        default: break
        }
        if let key = value("-tvOpen"), let item = try? await api.metadata(key) { homePath.append(item) }
        // `-tvPlayAt <seconds>` starts `-tvPlay` at that point (e.g. near the end, to see Up Next).
        if let key = value("-tvPlay"), var item = try? await api.metadata(key) {
            if let at = value("-tvPlayAt").flatMap(Int.init) { item.viewOffset = at * 1000 }
            playRequest = TVPlayRequest(item: item, resume: true)
        }
    }
    #endif
}

extension View {
    /// Every browsing tab opens items the same way.
    func tvDestinations() -> some View {
        navigationDestination(for: PlexMetadata.self) { TVDetailView(item: $0) }
            .navigationDestination(for: TVLibraryShortcut.self) { TVLibraryView(initialSection: $0.key) }
            .navigationDestination(for: TVPerson.self) { TVPersonView(person: $0) }
            .navigationDestination(for: TVPhotoAlbum.self) { TVPhotoAlbumView(album: $0) }
    }
}

/// Shown while connecting or when the server can't be reached.
struct TVConnectionStatus: View {
    @Environment(TVSession.self) private var session

    var body: some View {
        switch session.status {
        case .connecting, .idle:
            ProgressView("Connecting to \(session.selectedServer?.name ?? "your server")…")
        case .failed(let message):
            VStack(spacing: 20) {
                Image(systemName: "exclamationmark.triangle").font(.system(size: 60)).foregroundStyle(.secondary)
                Text("Can't reach \(session.selectedServer?.name ?? "your server")").font(.title2.bold())
                Text(message).foregroundStyle(.secondary).multilineTextAlignment(.center)
                Button("Try Again") { Task { await session.connect() } }.buttonStyle(TVActionStyle())
            }
            .frame(maxWidth: 900)
        case .connected:
            EmptyView()
        }
    }
}
