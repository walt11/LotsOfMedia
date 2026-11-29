import SwiftUI

/// Home: a spotlight on whatever is focused (its artwork fills the screen behind the page),
/// then Continue Watching and the server's own recommendation rows.
struct TVHomeView: View {
    @Environment(TVSession.self) private var session
    private var spotlight: TVSpotlight { .shared }
    @State private var continueWatching: [PlexMetadata] = []
    @State private var hubs: [PlexHub] = []
    /// Picks for a holiday coming up (Halloween, Christmas…), from the library.
    @State private var holiday: Holiday?
    @State private var holidayItems: [PlexMetadata] = []
    @State private var loaded = false
    @State private var loadFailed = false
    @State private var retry = 0
    @State private var playing: TVPlayRequest?
    @State private var opening: PlexMetadata?
    @State private var unavailablePin = false
    let openChannel: (String) -> Void

    var body: some View {
        Group {
            if session.status != .connected && !loaded {
                TVConnectionStatus()
            } else {
                ZStack(alignment: .topLeading) {
                TVAmbientBackdrop(item: spotlight.item)
                TVPageScrollView {
                    LazyVStack(alignment: .leading, spacing: 44) {
                        TVSpotlightHeader(item: spotlight.item)
                            .padding(.horizontal, 80)
                            .frame(height: 380, alignment: .bottomLeading)
                        if !continueWatching.isEmpty {
                            TVRow(title: "Continue Watching") {
                                ForEach(continueWatching) { item in
                                    TVWideCard(item: item) { playing = TVPlayRequest(item: item, resume: true) }
                                        .playsOnPlayPause(item)
                                        .contextMenu { continueMenu(item) }
                                }
                            }
                        }
                        pinnedRows
                        if let holiday, holidayItems.count >= 3 {
                            TVRow(title: holiday.rowTitle) {
                                ForEach(holidayItems) { item in
                                    NavigationLink(value: item) { TVPosterCard(item: item) }.playsOnPlayPause(item).buttonStyle(.borderless)
                                }
                            }
                        }
                        ForEach(hubs) { hub in
                            TVRow(title: hub.title) {
                                ForEach(hub.metadata) { item in
                                    NavigationLink(value: item) { TVPosterCard(item: item) }.playsOnPlayPause(item).buttonStyle(.borderless)
                                }
                            }
                        }
                        if continueWatching.isEmpty && hubs.isEmpty && holidayItems.count < 3 && session.pinnedHomeItems.isEmpty {
                            if !loaded {
                                ProgressView("Loading Home…").padding(.horizontal, 80)
                            } else if loadFailed {
                                VStack(alignment: .leading, spacing: 16) {
                                    Text("Couldn't load Home.").foregroundStyle(.secondary)
                                    Button("Try Again") { retry += 1 }.buttonStyle(TVActionStyle())
                                }
                                .padding(.horizontal, 80)
                            } else {
                                Text("Your library starts here. Add movies, shows or music to your server to see them here.")
                                    .foregroundStyle(.secondary).padding(.horizontal, 80)
                            }
                        }
                    }
                    .padding(.bottom, 60)
                }
                }
            }
        }
        .task(id: "\(session.status == .connected)-\(session.contentVersion)-\(retry)") { await load() }
        .fullScreenCover(item: $playing) { TVPlayerView(request: $0) }
        .navigationDestination(item: $opening) { TVDetailView(item: $0) }
        .alert("Playlist Unavailable", isPresented: $unavailablePin) {
            Button("OK", role: .cancel) {}
        } message: {
            Text("The server couldn't open this playlist. Try again or remove the pin from Home.")
        }
    }

    @ViewBuilder private var pinnedRows: some View {
        let pins = session.pinnedHomeItems
        ForEach(TopShelfSnapshot.PinKind.allCases, id: \.self) { kind in
            let row = pins.filter { $0.kind == kind }
            if !row.isEmpty {
                TVRow(title: Self.pinRowTitle(kind)) {
                    ForEach(row) { pin in
                        pinnedCard(pin)
                            .buttonStyle(.borderless)
                            .contextMenu { TVHomePinButton(pin: pin) }
                    }
                }
            }
        }
    }

    @ViewBuilder private func pinnedCard(_ pin: TVHomePin) -> some View {
        switch pin.kind {
        case .library:
            NavigationLink(value: TVLibraryShortcut(key: pin.key)) { TVHomePinCard(pin: pin) }
        case .playlist:
            Button {
                let scope = session.homePinScope
                Task {
                    let playlist = await session.pinnedPlaylist(pin.key)
                    guard scope == session.homePinScope else { return }
                    if let playlist { opening = playlist } else { unavailablePin = true }
                }
            } label: { TVHomePinCard(pin: pin) }
        case .channel:
            Button { openChannel(pin.key) } label: { TVHomePinCard(pin: pin) }
        }
    }

    private static func pinRowTitle(_ kind: TopShelfSnapshot.PinKind) -> String {
        switch kind {
        case .library: String(localized: "Pinned Libraries")
        case .playlist: String(localized: "Pinned Playlists")
        case .channel: String(localized: "Pinned Channels")
        }
    }

    /// Press and hold a Continue Watching card.
    @ViewBuilder private func continueMenu(_ item: PlexMetadata) -> some View {
        Button { playing = TVPlayRequest(item: item, resume: true) } label: { Label("Resume", systemImage: "play.fill") }
        Button { playing = TVPlayRequest(item: item, resume: false) } label: { Label("Play From Beginning", systemImage: "gobackward") }
        Button { opening = item } label: { Label(item.kind == .episode ? "Go to Episode" : "Go to Details", systemImage: "info.circle") }
        if item.kind == .episode, let show = item.grandparentRatingKey {
            Button {
                Task { if let s = try? await session.api?.metadata(show) { opening = s } }
            } label: { Label("Go to Show", systemImage: "tv") }
        }
        Button { Task { await session.setWatched(item, true) } } label: { Label("Mark Watched", systemImage: "eye") }
        Button {
            Task {
                continueWatching.removeAll { $0.id == item.id }
                try? await session.api?.removeFromContinueWatching(item.ratingKey)
                session.contentVersion += 1
            }
        } label: { Label("Remove from Continue Watching", systemImage: "minus.circle") }
    }

    private func load() async {
        guard let api = session.api, session.status == .connected else { return }
        let profile = session.user?.uuid
        let isCurrent = {
            session.user?.uuid == profile && session.api?.serverID == api.serverID && session.api?.token == api.token
        }
        async let cw = try? api.continueWatching()
        async let h = try? api.homeHubs()
        let (watching, homeHubs) = await (cw, h)
        // Never publish a response from the previous server or profile.
        guard !Task.isCancelled, isCurrent() else { return }
        if let watching { continueWatching = watching }
        session.publishTopShelf(continueWatching: watching)
        if let homeHubs {
            let shownAbove = ["continuewatching", "ondeck", "inprogress", "home.continue"]
            hubs = homeHubs.filter { hub in
                let id = (hub.hubIdentifier ?? "").lowercased()
                return !hub.metadata.isEmpty && !shownAbove.contains { id.contains($0) } && hub.title != "Continue Watching"
                    && hub.metadata.contains { [.movie, .show, .season, .episode, .album, .artist, .collection, .playlist].contains($0.kind) }
            }
        }
        loadFailed = watching == nil || homeHubs == nil
        spotlight.seed(continueWatching.first ?? hubs.first?.metadata.first)
        loaded = true
        // After the rest, so Home doesn't wait on the searches.
        let upcoming = Holiday.current()
        let picks = upcoming == nil ? [] : await api.holidayPicks(upcoming!)
        guard !Task.isCancelled, isCurrent() else { return }
        holiday = upcoming
        holidayItems = picks
    }
}

struct TVHomePinButton: View {
    @Environment(TVSession.self) private var session
    let pin: TVHomePin

    var body: some View {
        if session.status == .connected, session.homePinScope != nil {
            let pinned = session.pinnedHomeItems.contains { $0.id == pin.id }
            Button { session.toggleHomePin(pin) } label: {
                if pinned { Label("Remove from Home", systemImage: "pin.slash") }
                else { Label("Pin to Home", systemImage: "pin") }
            }
        }
    }
}

private struct TVHomePinCard: View {
    let pin: TVHomePin

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            TVImage(path: pin.art, width: 640, height: 360, placeholderIcon: pin.kind.symbol)
                .frame(width: 320, height: 180)
                .clipShape(RoundedRectangle(cornerRadius: 16))
                .hoverEffect(.highlight)
            VStack(alignment: .leading, spacing: 4) {
                Text(pin.title).font(.callout.weight(.semibold)).lineLimit(1)
                if let subtitle = pin.subtitle, !subtitle.isEmpty {
                    Text(subtitle).font(.caption).foregroundStyle(.secondary).lineLimit(1)
                }
            }
            .frame(width: 320, alignment: .leading)
        }
        .clearsSpotlight()
    }
}

// MARK: - Rows and cards

struct TVRow<Content: View>: View {
    let title: String
    @ViewBuilder let content: Content

    var body: some View {
        VStack(alignment: .leading, spacing: 18) {
            Text(title).font(.headline).foregroundStyle(.white.opacity(0.9)).padding(.horizontal, 80)
            ScrollView(.horizontal, showsIndicators: false) {
                LazyHStack(alignment: .top, spacing: 40) { content }
                    .padding(.horizontal, 80)
                    .padding(.vertical, 30)   // room for the focus lift
            }
            .scrollClipDisabled()
        }
        .focusSection()
    }
}

/// A poster with its title underneath; lifts when focused.
struct TVPosterCard: View {
    @Environment(\.isFocused) private var focused
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    let item: PlexMetadata
    var width: CGFloat = 250

    private var square: Bool { [.album, .artist, .track, .playlist].contains(item.kind) }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            TVImage(path: item.posterThumb ?? item.thumb, width: 500, height: square ? 500 : 750,
                    placeholderIcon: square ? "music.note" : "film")
                .frame(width: width, height: square ? width : width * 1.5)
                .clipShape(RoundedRectangle(cornerRadius: 16))
                .overlay(alignment: .bottom) { TVProgressBar(item: item) }
                .hoverEffect(.highlight)
            Text(item.tvCardTitle).font(.callout.weight(.semibold)).lineLimit(1)
                .foregroundStyle(focused ? .white : .white.opacity(0.92))
            Text(item.tvCardSubtitle ?? " ").font(.caption).foregroundStyle(TVTheme.secondary).lineLimit(1)
        }
        .frame(width: width)
        .offset(y: focused && !reduceMotion ? 8 : 0)   // the title follows the lifted poster
        .animation(reduceMotion ? nil : .easeOut(duration: 0.18), value: focused)
        .clearsSpotlight()
    }
}

/// Wide artwork for Continue Watching, with progress and what's left.
struct TVWideCard: View {
    let item: PlexMetadata
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            TVImage(path: item.tvWideArt, width: 960, height: 540)
                .frame(width: 480, height: 270)
                .overlay(alignment: .bottomLeading) {
                    LinearGradient(colors: [.clear, .black.opacity(0.85)], startPoint: .center, endPoint: .bottom)
                }
                .overlay(alignment: .bottomLeading) {
                    VStack(alignment: .leading, spacing: 6) {
                        Text(item.tvCardTitle).font(.headline).lineLimit(1)
                        Text([item.kind == .episode ? item.subtitleLine : nil,
                              Fmt.remaining(ms: item.duration, offset: item.viewOffset)].compactMap { $0 }.joined(separator: " · "))
                            .font(.caption).foregroundStyle(TVTheme.secondary).lineLimit(1)
                        ProgressView(value: item.progress ?? 0).tint(TVTheme.accent)
                    }
                    .padding(20)
                }
                .clipShape(RoundedRectangle(cornerRadius: 16))
                .reportsSpotlight(item)
        }
        .buttonStyle(.card)
    }
}

struct TVProgressBar: View {
    let item: PlexMetadata
    var body: some View {
        if let p = item.progress, p > 0 {
            GeometryReader { g in
                ZStack(alignment: .leading) {
                    Capsule().fill(.black.opacity(0.6))
                    Capsule().fill(TVTheme.accent).frame(width: g.size.width * p)
                }
            }
            .frame(height: 6)
            .padding(10)
        } else if item.isWatched, item.isPlayableVideo {
            HStack { Spacer(); Image(systemName: "checkmark.circle.fill").foregroundStyle(TVTheme.accent).padding(10) }
        }
    }
}

#if DEBUG
/// Synthetic media for repeatable visual review; no account, library or credentials are changed.
enum DesignReviewSamples {
    static let items: [PlexMetadata] = (0..<8).compactMap { index in
        let titles = ["Northern Light", "The Long Way Home", "After Hours", "Open Water", "A Quiet Place", "City Stories", "Coast to Coast", "The Last Journey"]
        let item: [String: Any] = ["ratingKey": "design-\(index)", "title": titles[index], "type": "movie", "year": 2024 + index % 2,
            "duration": 6_840_000, "viewOffset": index < 2 ? 1_800_000 : 0,
            "thumb": "http://127.0.0.1:18766/cover\(index).png", "art": "http://127.0.0.1:18766/wide\(index).png",
            "summary": "Extraordinary stories. Unexpected discoveries. Find something worth your evening."]
        guard let data = try? JSONSerialization.data(withJSONObject: item) else { return nil }
        return try? JSONDecoder().decode(PlexMetadata.self, from: data)
    }
    static var albums: [PlexMetadata] {
        items.enumerated().map { index, original in
            var item = original
            item.type = "album"
            item.parentTitle = ["The Midnight", "Coastal Radio", "Juniper", "Slow Motion"][index % 4]
            return item
        }
    }
}
#endif

#if DEBUG
struct TVDesignReviewView: View {
    var body: some View {
        NavigationStack {
            ZStack(alignment: .topLeading) {
                TVAmbientBackdrop(item: DesignReviewSamples.items.first)
                ScrollView {
                    VStack(alignment: .leading, spacing: 24) {
                        HStack(spacing: 30) {
                            ForEach(["Home", "Live TV", "Library", "Search", "Settings"], id: \.self) { title in
                                Button(title) {}.buttonStyle(TVActionStyle(selected: title == "Home"))
                            }
                        }.frame(maxWidth: .infinity).padding(.top, 24)
                        TVSpotlightHeader(item: DesignReviewSamples.items.first)
                            .padding(.horizontal, 80).frame(height: 280, alignment: .bottomLeading)
                        TVRow(title: "Continue Watching") {
                            ForEach(DesignReviewSamples.items.prefix(3)) { item in TVWideCard(item: item) {} }
                        }
                        TVRow(title: "Recently added") {
                            ForEach(DesignReviewSamples.items) { item in
                                Button {} label: { TVPosterCard(item: item) }.buttonStyle(.borderless)
                            }
                        }
                    }.padding(.bottom, 80)
                }
            }
        }
    }
}
#endif
