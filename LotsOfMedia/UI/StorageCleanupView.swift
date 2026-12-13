import SwiftUI

/// Suggestions for freeing space, grouped by reason. Pure so it can be tested.
struct CleanupSuggestions {
    enum Kind: String, CaseIterable, Identifiable {
        case watchedVideos, finishedShows, largest, rarelyPlayedMusic
        var id: String { rawValue }
        var title: String {
            switch self {
            case .watchedVideos: return "Watched Movies & Videos"
            case .finishedShows: return "Finished Shows"
            case .largest: return "Largest Downloads"
            case .rarelyPlayedMusic: return "Rarely Played Music"
            }
        }
        var detail: String {
            switch self {
            case .watchedVideos: return "Already watched to the end."
            case .finishedShows: return "Every downloaded episode has been watched."
            case .largest: return "The biggest files on this iPhone."
            case .rarelyPlayedMusic: return "Downloaded over a month ago and not played in three months."
            }
        }
    }

    struct Group: Identifiable {
        let kind: Kind
        let title: String          // group label (e.g. a show's name), or the item title
        let recordIDs: [String]
        let bytes: Int64
        var id: String { kind.rawValue + "|" + recordIDs.joined(separator: ",") }
    }

    static func watched(_ r: DownloadRecord) -> Bool {
        (r.metadata.viewCount ?? 0) > 0 && (r.metadata.viewOffset ?? 0) == 0
    }

    static func make(records: [DownloadRecord], now: Date = Date(), largestCount: Int = 10) -> [Kind: [Group]] {
        let done = records.filter { $0.state == .completed && !$0.hasPendingProgress }
        func size(_ rs: [DownloadRecord]) -> Int64 { rs.reduce(0) { $0 + ($1.totalBytes ?? 0) } }
        var out: [Kind: [Group]] = [:]

        let watchedVideos = done.filter { !$0.isAudio && $0.metadata.kind != .episode && watched($0) }
        out[.watchedVideos] = watchedVideos.map { Group(kind: .watchedVideos, title: $0.metadata.title, recordIDs: [$0.id], bytes: $0.totalBytes ?? 0) }

        let episodes = Dictionary(grouping: done.filter { $0.metadata.kind == .episode }, by: \.offlineGroupID)
        out[.finishedShows] = episodes.values.filter { $0.allSatisfy(watched) }.map {
            Group(kind: .finishedShows, title: "\($0[0].offlineGroupTitle) · \($0.count) episode\($0.count == 1 ? "" : "s")",
                  recordIDs: $0.map(\.id), bytes: size($0))
        }.sorted { $0.bytes > $1.bytes }

        out[.largest] = done.sorted { ($0.totalBytes ?? 0) > ($1.totalBytes ?? 0) }.prefix(largestCount).map {
            Group(kind: .largest, title: $0.metadata.kind == .episode ? "\($0.metadata.grandparentTitle ?? "") · \($0.metadata.subtitleLine ?? $0.metadata.title)" : $0.metadata.title,
                  recordIDs: [$0.id], bytes: $0.totalBytes ?? 0)
        }

        let monthAgo = now.addingTimeInterval(-30 * 86_400)
        let quarterAgo = now.timeIntervalSince1970 - 90 * 86_400
        let rare = done.filter { r in
            r.isAudio && (r.completedAt ?? r.createdAt) < monthAgo
                && (r.metadata.lastViewedAt.map { Double($0) < quarterAgo } ?? true)
        }
        out[.rarelyPlayedMusic] = Dictionary(grouping: rare, by: \.offlineGroupID).values.map {
            Group(kind: .rarelyPlayedMusic, title: "\($0[0].offlineGroupTitle) · \($0.count) song\($0.count == 1 ? "" : "s")",
                  recordIDs: $0.map(\.id), bytes: size($0))
        }.sorted { $0.bytes > $1.bytes }
        return out
    }

    /// Space a selection frees, counting each download once even if it appears in several groups.
    static func bytes(of ids: Set<String>, records: [DownloadRecord]) -> Int64 {
        records.filter { ids.contains($0.id) }.reduce(0) { $0 + ($1.totalBytes ?? 0) }
    }
}

struct StorageCleanupView: View {
    @Environment(DownloadManager.self) private var downloads
    @Environment(\.dismiss) private var dismiss
    @State private var selected: Set<String> = []
    @State private var confirming = false

    var body: some View {
        let groups = CleanupSuggestions.make(records: downloads.records)
        let freed = CleanupSuggestions.bytes(of: selected, records: downloads.records)
        List {
            Section {
                VStack(alignment: .leading, spacing: 4) {
                    Text(Fmt.bytes(downloads.records.filter { $0.state == .completed }.reduce(0) { $0 + ($1.totalBytes ?? 0) }))
                        .font(.title2.bold())
                    Text("used by downloads" + (DownloadStore.availableCapacity().map { " · \(Fmt.bytes($0)) free on this iPhone" } ?? ""))
                        .font(.caption).foregroundStyle(.secondary)
                }
                .padding(.vertical, 4)
            }
            ForEach(CleanupSuggestions.Kind.allCases) { kind in
                if let list = groups[kind], !list.isEmpty {
                    Section {
                        ForEach(list) { group in row(group) }
                    } header: {
                        HStack {
                            Text(kind.title)
                            Spacer()
                            let all = Set(list.flatMap(\.recordIDs))
                            Button(all.isSubset(of: selected) ? "Deselect" : "Select All") {
                                if all.isSubset(of: selected) { selected.subtract(all) } else { selected.formUnion(all) }
                            }
                            .font(.caption.weight(.semibold))
                        }
                    } footer: { Text(kind.detail) }
                }
            }
        }
        .overlay {
            if groups.values.allSatisfy(\.isEmpty) {
                ContentUnavailableView("Nothing to Clean Up", systemImage: "checkmark.circle",
                                       description: Text("Suggestions appear here once you have watched or rarely played downloads."))
            }
        }
        .safeAreaInset(edge: .bottom) {
            if !selected.isEmpty {
                Button { confirming = true } label: {
                    Text("Review \(selected.count) Download\(selected.count == 1 ? "" : "s") · Free \(Fmt.bytes(freed))")
                        .font(.subheadline.weight(.semibold))
                        .frame(maxWidth: .infinity).padding(.vertical, 6)
                }
                .prominentButton()
                .padding()
                .background(.ultraThinMaterial)
            }
        }
        .confirmationDialog("Delete \(selected.count) download\(selected.count == 1 ? "" : "s")?", isPresented: $confirming, titleVisibility: .visible) {
            Button("Delete and Free \(Fmt.bytes(freed))", role: .destructive) {
                downloads.deleteMany(Array(selected))
                selected = []
            }
        } message: {
            Text("They stay in your Plex library and can be downloaded again. Offline watch progress that hasn't synced is never removed here.")
        }
        .pageTitle("Free Up Space")
    }

    private func row(_ group: CleanupSuggestions.Group) -> some View {
        let on = Set(group.recordIDs).isSubset(of: selected)
        return Button {
            if on { selected.subtract(group.recordIDs) } else { selected.formUnion(group.recordIDs) }
        } label: {
            HStack(spacing: 12) {
                Image(systemName: on ? "checkmark.circle.fill" : "circle")
                    .font(.title3).foregroundStyle(on ? Cinema.accent : .secondary)
                Text(group.title).font(.subheadline.weight(.semibold)).lineLimit(2)
                Spacer()
                Text(Fmt.bytes(group.bytes)).font(.caption.monospacedDigit()).foregroundStyle(.secondary)
            }
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(on ? .isSelected : [])
    }
}


/// Keep the partially readable list usable until the user explicitly chooses recovery.
struct DownloadRecoveryNotice: View {
    @Environment(DownloadManager.self) private var downloads
    @State private var confirming = false
    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Label("Downloads need attention", systemImage: "exclamationmark.triangle").font(.headline)
            Text("The download list could not be fully read. Files are preserved. Unlock this device and reopen the app first.")
            Button("Rebuild Download List") { confirming = true }
        }
        .confirmationDialog("Rebuild from readable entries?", isPresented: $confirming, titleVisibility: .visible) {
            Button("Keep Files and Rebuild") { downloads.repairIndex() }
        } message: {
            Text("The damaged list will be archived. Files without a readable entry stay on disk but may need to be downloaded again to appear here.")
        }
    }
}

struct TravelReadinessView: View {
    @Environment(DownloadManager.self) private var downloads
    let music: Bool
    @State private var verified: Set<String>?
    @State private var checking = false
    @State private var message: String?
    private var records: [DownloadRecord] {
        downloads.records.filter { $0.isAudio == music && $0.replacementFor == nil }
    }
    private var playlists: [DownloadCollection] { downloads.collections.filter { $0.isAudio == music } }

    var body: some View {
        List {
            Section {
                if let verified {
                    let pending = records.filter { $0.progress(for: downloads.activeUserID)?.pending == true }.count
                    Label("\(verified.count) of \(records.count) files ready", systemImage: "externaldrive.badge.checkmark")
                    Label("\(pending) progress updates waiting to sync", systemImage: "arrow.triangle.2.circlepath")
                    if pending > 0 {
                        Button("Sync Progress") { Task { await downloads.syncOfflineProgress() } }
                            .disabled(checking)
                    }
                }
                if checking { ProgressView("Checking downloads…") }
                Button("Check Files Again") { Task { await scan() } }.disabled(checking)
                if let message { Text(message).font(.footnote).foregroundStyle(.secondary) }
            } header: { Text("On this device") } footer: {
                Text("Checks completed files and expected sizes without streaming. A server check is needed to find playlist changes.")
            }
            if !playlists.isEmpty {
                Section("Downloaded playlists") {
                    ForEach(playlists) { playlist in
                        playlistRow(playlist)
                    }
                }
            }
            if let verified {
                let problems = records.filter { !verified.contains($0.id) }
                if !problems.isEmpty {
                    Section("Still needed") {
                        ForEach(problems) { record in
                            VStack(alignment: .leading, spacing: 6) {
                                Text(record.metadata.title).font(.headline)
                                if record.state == .completed {
                                    Button("Repair Missing or Incomplete File") {
                                        downloads.repairFile(record.id)
                                    }
                                } else if record.state == .failed || record.state == .paused {
                                    if let error = record.lastError { Text(error).font(.caption) }
                                    Button("Resume Download") { downloads.resume(record.id) }
                                } else {
                                    Text("Download in progress").font(.caption)
                                }
                            }
                        }
                    }
                }
            }
        }
        .pageTitle("Offline Files")
        .task(id: downloads.states) { await scan() }
    }

    private func playlistRow(_ playlist: DownloadCollection) -> some View {
        let checked = Set(playlist.itemIDs).intersection(verified ?? []).count
        let owned = playlist.syncOwnerKey == nil || downloads.collectionOwner(playlist.serverID) == playlist.syncOwnerKey
        return VStack(alignment: .leading, spacing: 8) {
            Text(playlist.title).font(.headline)
            if verified != nil {
                Text("\(checked) of \(Set(playlist.itemIDs).count) local files ready").font(.subheadline)
            }
            if let date = playlist.lastSynced, let count = playlist.lastCompleteCount {
                Text("Last complete check \(date.formatted(date: .abbreviated, time: .shortened)) · \(count) on server").font(.caption)
            } else { Text("Full server list has not been verified yet.").font(.caption) }
            Toggle("Travel Mode", isOn: Binding(get: { playlist.localFilesOnly == true },
                set: { downloads.setTravelMode(playlist.id, enabled: $0) }))
            Text("Play this downloaded playlist using local files only.").font(.caption).foregroundStyle(.secondary)
            if owned {
                Button("Check Server and Repair") {
                    Task {
                        checking = true
                        let start = Date()
                        await downloads.syncPlaylistDownloads(only: playlist.id, repair: true)
                        let date = downloads.collections.first { $0.id == playlist.id }?.lastSynced
                        message = (date ?? .distantPast) >= start ? "Playlist checked. Missing files are queued." : "Couldn’t verify the full playlist. Check your connection and try again."
                        await scan()
                    }
                }.buttonStyle(.borderless).disabled(checking)
            } else { Text("Switch back to the original profile to repair this playlist.").font(.caption) }
        }
        .padding(.vertical, 4)
    }

    private func scan() async {
        checking = true
        defer { checking = false }
        let completed = records.filter { $0.state == .completed }
        let result = await Task.detached(priority: .utility) {
            Set(completed.filter { DownloadStore.fileIsComplete($0) }.map(\.id))
        }.value
        if !Task.isCancelled { verified = result }
    }
}
