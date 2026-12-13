import Foundation

/// Which audio/subtitle streams to switch to so a video matches the remembered languages.
enum LanguagePreference {
    struct Change: Equatable { var audioStreamID: Int?; var subtitleStreamID: Int? }

    /// nil when the current selection already matches (or nothing matching exists).
    /// `subtitleStreamID == 0` means turn subtitles off.
    static func change(for part: PlexPart?, audio: String?, subtitle: String?) -> Change? {
        guard let part else { return nil }
        var change = Change()
        if let audio, part.selectedAudio?.languageCode != audio,
           let match = part.audioStreams.first(where: { $0.languageCode == audio }) {
            change.audioStreamID = match.id
        }
        if subtitle == "off" {
            if part.selectedSubtitle != nil { change.subtitleStreamID = 0 }
        } else if let subtitle, part.selectedSubtitle?.languageCode != subtitle {
            let candidates = part.subtitleStreams.filter { $0.languageCode == subtitle }
            // Prefer full subtitles over forced (foreign-parts-only) tracks.
            if let match = candidates.first(where: { $0.forced != true }) ?? candidates.first { change.subtitleStreamID = match.id }
        }
        return change == Change() ? nil : change
    }

    /// Mirror the confirmed server selection on the chosen version without another request.
    static func applying(_ change: Change, to item: PlexMetadata) -> PlexMetadata {
        guard let part = item.primaryPart else { return item }
        var selected = item
        let media = item.primaryMediaIndex
        for index in part.streams.indices {
            let stream = part.streams[index]
            if let audio = change.audioStreamID, stream.streamType == 2 {
                selected.media[media].parts[0].streams[index].selected = stream.id == audio
            }
            if let subtitle = change.subtitleStreamID, stream.streamType == 3 {
                selected.media[media].parts[0].streams[index].selected = subtitle != 0 && stream.id == subtitle
            }
        }
        return selected
    }
}

extension PlexServerAPI {
    /// Apply the remembered streams before opening media without fetching the item again.
    func playbackSelection(_ item: PlexMetadata, applying change: LanguagePreference.Change) async -> PlexMetadata {
        guard let part = item.primaryPart else { return item }
        do {
            try await selectStreams(partID: part.id, audioStreamID: change.audioStreamID,
                                    subtitleStreamID: change.subtitleStreamID, timeout: 4)
        } catch {
            return item
        }
        return LanguagePreference.applying(change, to: item)
    }
}
