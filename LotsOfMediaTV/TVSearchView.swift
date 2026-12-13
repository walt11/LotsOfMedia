import SwiftUI

/// Search with the on-screen keyboard or dictation; results grouped like Plex does.
struct TVSearchView: View {
    @Environment(TVSession.self) private var session
    @State private var query = ""
    @State private var playlists: [PlexMetadata]?
    @State private var response: (query: String, hubs: [PlexHub], failed: Bool)?
    private var trimmed: String { query.trimmingCharacters(in: .whitespacesAndNewlines) }
    private static let supportedKinds: Set<PlexMetadata.Kind> = [.movie, .show, .episode, .season, .album, .artist, .track, .collection, .playlist]

    var body: some View {
        let result = response.flatMap { $0.query == trimmed ? $0 : nil }
        TVPageScrollView {
            LazyVStack(alignment: .leading, spacing: 50) {
                if trimmed.count < 2 {
                    VStack(alignment: .leading, spacing: 12) {
                        Text("Find your next favorite").font(TVTheme.title(44))
                        Text("Search movies, shows, artists, albums, songs and playlists.")
                            .font(.callout).foregroundStyle(TVTheme.secondary)
                    }.padding(.horizontal, 80)
                }
                if trimmed.count >= 2 && result == nil {
                    ProgressView("Searching your library…").padding(.horizontal, 80)
                }
                ForEach(result?.hubs ?? []) { hub in
                    TVRow(title: hub.title) {
                        ForEach(hub.metadata) { item in
                            if item.kind == .track {
                                Menu {
                                    Button("Play") { TVMusicPlayer.shared.play([item], session: session) }
                                    Button("Play Next") { TVMusicPlayer.shared.queueNext([item], session: session) }
                                    Button("Add to Queue") { TVMusicPlayer.shared.append(item, session: session) }
                                    if item.parentRatingKey != nil {
                                        NavigationLink("Go to Album", value: albumStandIn(for: item))
                                    }
                                } label: { TVPosterCard(item: item) }
                                .menuStyle(.button)
                                .buttonStyle(.borderless)
                                .onPlayPauseCommand { TVMusicPlayer.shared.play([item], session: session) }
                            } else {
                                NavigationLink(value: item) { TVPosterCard(item: item) }
                                    .playsOnPlayPause(item)
                                    .buttonStyle(.borderless)
                            }
                        }
                    }
                }
                if result?.failed == true {
                    Text("Search is unavailable. Try again in a moment.").foregroundStyle(.secondary).padding(.horizontal, 80)
                } else if result?.hubs.isEmpty == true {
                    Text("No results for “\(trimmed)”").foregroundStyle(.secondary).padding(.horizontal, 80)
                }
            }
            .padding(.vertical, 30)
        }
        .searchable(text: $query, prompt: "Movies, shows, music")
        .task(id: trimmed) {
            response = nil
            let q = trimmed
            guard q.count >= 2 else { return }
            guard let api = session.api else {
                response = (q, [], true)
                return
            }
            do {
                try await Task.sleep(for: .milliseconds(350))
                let results = try await api.search(q)
                try Task.checkCancellation()
                var hubs = results.compactMap { hub -> PlexHub? in
                    var filtered = hub
                    filtered.metadata = hub.metadata.filter { Self.supportedKinds.contains($0.kind) }
                    return filtered.metadata.isEmpty ? nil : filtered
                }
                response = (q, hubs, false)
                if !api.isJellyfin && !hubs.contains(where: { $0.metadata.contains { $0.kind == .playlist } }) {
                    if playlists == nil {
                        let entries = try? await api.playlists()
                        try Task.checkCancellation()
                        playlists = entries
                    }
                    let matches = (playlists ?? []).filter { $0.playlistType != "photo" && $0.title.localizedCaseInsensitiveContains(q) }
                    if !matches.isEmpty {
                        hubs.append(PlexHub(cachedTitle: "Playlists", type: "playlist", items: matches))
                        response = (q, hubs, false)
                    }
                }
            } catch {
                guard !Task.isCancelled else { return }
                response = (q, [], true)
            }
        }
    }

    /// Open a song’s album when the server provides one.
    private func albumStandIn(for track: PlexMetadata) -> PlexMetadata {
        guard let album = track.parentRatingKey else { return track }
        var m = track
        m.ratingKey = album
        m.type = "album"
        m.title = track.parentTitle ?? track.title
        m.thumb = track.parentThumb ?? track.thumb
        m.parentTitle = track.grandparentTitle
        return m
    }
}
