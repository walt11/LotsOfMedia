import AVKit
import CoreMedia
import SwiftUI

// MARK: - Match the TV to the video

/// Asks tvOS to switch the TV to the video's frame rate and dynamic range (when the viewer has
/// Match Content on in Apple TV settings). Apple's player does this itself for what it plays;
/// the built-in player describes the file from Plex's details instead.
enum TVDisplayMatch {
    @MainActor static func apply(for item: PlexMetadata, in view: UIView?) {
        guard let window = view?.window ?? Self.keyWindow else { return }
        window.avDisplayManager.preferredDisplayCriteria = criteria(for: item)
    }

    @MainActor static func reset(in view: UIView?) {
        (view?.window ?? Self.keyWindow)?.avDisplayManager.preferredDisplayCriteria = nil
    }

    @MainActor private static var keyWindow: UIWindow? {
        UIApplication.shared.connectedScenes.compactMap { ($0 as? UIWindowScene)?.keyWindow }.first
    }

    static func criteria(for item: PlexMetadata) -> AVDisplayCriteria? {
        guard let media = item.primaryMedia,
              let video = media.parts.first?.streams.first(where: { $0.streamType == 1 }),
              let rate = video.frameRate, rate > 0 else { return nil }
        var extensions: [CFString: Any] = [:]
        var codec = kCMVideoCodecType_HEVC
        if video.doviPresent == true {
            codec = kCMVideoCodecType_DolbyVisionHEVC
            extensions[kCMFormatDescriptionExtension_TransferFunction] = kCMFormatDescriptionTransferFunction_SMPTE_ST_2084_PQ
            extensions[kCMFormatDescriptionExtension_ColorPrimaries] = kCMFormatDescriptionColorPrimaries_ITU_R_2020
        } else if video.colorTrc == "smpte2084" {
            extensions[kCMFormatDescriptionExtension_TransferFunction] = kCMFormatDescriptionTransferFunction_SMPTE_ST_2084_PQ
            extensions[kCMFormatDescriptionExtension_ColorPrimaries] = kCMFormatDescriptionColorPrimaries_ITU_R_2020
        } else if video.colorTrc == "arib-std-b67" {
            extensions[kCMFormatDescriptionExtension_TransferFunction] = kCMFormatDescriptionTransferFunction_ITU_R_2100_HLG
            extensions[kCMFormatDescriptionExtension_ColorPrimaries] = kCMFormatDescriptionColorPrimaries_ITU_R_2020
        } else {
            codec = kCMVideoCodecType_H264
            extensions[kCMFormatDescriptionExtension_TransferFunction] = kCMFormatDescriptionTransferFunction_ITU_R_709_2
            extensions[kCMFormatDescriptionExtension_ColorPrimaries] = kCMFormatDescriptionColorPrimaries_ITU_R_709_2
        }
        var format: CMVideoFormatDescription?
        CMVideoFormatDescriptionCreate(allocator: nil, codecType: codec,
                                       width: Int32(media.width ?? 1920), height: Int32(media.height ?? 1080),
                                       extensions: extensions as CFDictionary, formatDescriptionOut: &format)
        guard let format else { return nil }
        return AVDisplayCriteria(refreshRate: Float(rate), formatDescription: format)
    }
}

// MARK: - Transport controls

/// Picture size is remembered for each movie or series. Transport controls stay at screen size.
enum TVPictureSize: Hashable {
    case fit, fill, manual(CGFloat)

    var title: String {
        switch self {
        case .fit: "Fit to Screen"
        case .fill: "Zoom to Fill"
        case .manual(let factor): "\(Int((factor * 100).rounded()))%"
        }
    }

    func scale(video: CGSize, in screen: CGSize) -> CGFloat {
        switch self {
        case .fit: return 1
        case .manual(let factor): return factor
        case .fill:
            guard video.width > 0, video.height > 0, screen.width > 0, screen.height > 0 else { return 1 }
            let horizontal = screen.width / video.width
            let vertical = screen.height / video.height
            return max(horizontal, vertical) / min(horizontal, vertical)
        }
    }

    static let vlcChoices: [Self] = [.fit, .fill, .manual(0.5), .manual(0.75), .manual(1.25), .manual(1.5), .manual(2)]
    static let symbol = "arrow.up.left.and.arrow.down.right"

    @MainActor static func scope(session: TVSession, api: PlexServerAPI?) -> String? {
        guard let api else { return nil }
        let profile = api.isJellyfin ? ServerDirectory.shared.server(id: api.serverID)?.jellyfinUserID
                                    : (session.currentHomeUser?.uuid ?? session.user?.uuid)
        return TVHomePinStore.scope(server: api.serverID, user: profile ?? "local")
    }

    static func preferenceKey(for item: PlexMetadata, scope: String?) -> String? {
        guard item.isPlayableVideo, let scope, !item.ratingKey.isEmpty else { return nil }
        let series = item.grandparentRatingKey ?? item.grandparentKey?.split(separator: "/").last.map(String.init)
        let titleKey: String
        if item.kind == .episode, let series, !series.isEmpty {
            titleKey = "series." + series
        } else {
            titleKey = "item." + item.ratingKey
        }
        return "tv.picture." + String(scope.utf8.count) + ":" + scope + titleKey
    }

    static func saved(for key: String?, defaults: UserDefaults = .standard) -> Self {
        guard let key, let stored = defaults.object(forKey: key) as? Double else { return .fit }
        if stored == 0 { return .fill }
        let manual = Self.manual(CGFloat(stored))
        return vlcChoices.contains(manual) ? manual : .fit
    }

    func save(for key: String?, defaults: UserDefaults = .standard) {
        guard let key else { return }
        switch self {
        case .fit: defaults.removeObject(forKey: key)
        case .fill: defaults.set(0.0, forKey: key)
        case .manual(let scale): defaults.set(Double(scale), forKey: key)
        }
    }

    var nativeGravity: AVLayerVideoGravity { self == .fill ? .resizeAspectFill : .resizeAspect }

    @MainActor static func menu(for player: AVPlayerViewController, remember: @escaping (Self) -> Void) -> UIMenu {
        UIMenu(title: "Picture Size", image: UIImage(systemName: symbol), children: [
            UIDeferredMenuElement.uncached { [weak player] completion in
                guard let player else { return completion([]) }
                completion([Self.fit, .fill].map { size in
                    let gravity = size.nativeGravity
                    return UIAction(title: size.title, state: player.videoGravity == gravity ? .on : .off) { [weak player] _ in
                        player?.videoGravity = gravity
                        remember(size)
                    }
                })
            }
        ])
    }
}

enum TVPlaybackPosition {
    /// Leave a short tail so the viewer can see the ending before the player advances or closes.
    static func endTarget(durationMs: Int, after positionMs: Int) -> Int? {
        guard durationMs > 0 else { return nil }
        let target = durationMs - min(5_000, max(1, durationMs / 10))
        return target > positionMs ? target : nil
    }
}

// MARK: - Up Next

/// Each TV profile controls if and when a video may start its successor.
enum TVAutoplay: String, CaseIterable {
    case off = "Off"
    case end = "At Actual End"
    case credits = "At Final Credits"

    static func mode(scope: String, defaults: UserDefaults = .standard) -> Self {
        defaults.string(forKey: "tv.autoplay." + scope).flatMap(Self.init(rawValue:)) ?? .credits
    }
    func save(scope: String, defaults: UserDefaults = .standard) {
        defaults.set(rawValue, forKey: "tv.autoplay." + scope)
    }

    /// The preview is independent of the decision to advance. Without an explicit
    /// final-credit marker only the player’s own end event can advance the queue.
    func allowsEarlyAdvance(_ item: PlexMetadata, time: Int, duration: Int) -> Bool {
        self == .credits && item.markers.contains {
            $0.isCredits && $0.final == true && $0.startTimeOffset > duration / 2 &&
            $0.startTimeOffset <= time && $0.startTimeOffset < duration
        }
    }
}

enum TVUpNext {
    /// How long the countdown runs before the next episode starts by itself.
    static let countdown = 10

    @MainActor
    static func next(after item: PlexMetadata, queue: [PlexMetadata], index: Int, api: PlexServerAPI?) async -> PlexMetadata? {
        if queue.indices.contains(index + 1) { return queue[index + 1] }
        guard item.kind == .episode, let api else { return nil }
        return try? await api.episodes(after: item, limit: 1).first
    }

    /// Milliseconds into the episode where Up Next appears.
    static func trigger(for item: PlexMetadata, durationMs: Int) -> Int? {
        guard durationMs > 60_000 else { return nil }
        // The final credits, not the first: credits that roll over the last scene, or before a
        // scene after the credits, get their own earlier marker.
        let credits = item.markers.filter { $0.isCredits && $0.startTimeOffset > durationMs / 2 }
        if let end = credits.first(where: { $0.final == true }) ?? credits.max(by: { $0.startTimeOffset < $1.startTimeOffset }) {
            return end.startTimeOffset
        }
        return durationMs - 30_000
    }

    static func label(_ next: PlexMetadata) -> String {
        if next.kind == .episode, let e = next.index {
            return "S\(next.parentIndex ?? 1) E\(e) · \(next.title)"
        }
        return next.title
    }
}

/// Seconds left on the Up Next countdown, counted in playback from where Up Next appeared (so
/// pausing pauses it). Resuming or jumping into the credits starts the full countdown, and a
/// skip while it runs doesn't use it up.
struct TVUpNextCountdown {
    private var anchorMs: Int?
    private var lastMs = 0

    mutating func reset() { anchorMs = nil }

    mutating func secondsLeft(atMs ms: Int) -> Int {
        let jump = ms - lastMs
        lastMs = ms
        if let anchor = anchorMs {
            // Playing moves ~1 s between updates; anything else is a seek.
            if jump < 0 || jump > 2500 { anchorMs = anchor + jump }
        } else {
            anchorMs = ms
        }
        return max(0, TVUpNext.countdown - (ms - (anchorMs ?? ms)) / 1000)
    }
}

/// Up Next card for the built-in player: the next episode's picture and title, a countdown,
/// Play Now and Hide.
struct TVUpNextCard: View {
    let next: PlexMetadata
    let secondsLeft: Int
    let playNow: () -> Void
    let hide: () -> Void
    var playFocused: FocusState<Bool>.Binding

    var body: some View {
        HStack(spacing: 28) {
            TVImage(path: next.thumb ?? next.grandparentThumb, width: 480, height: 270, placeholderIcon: "play.rectangle")
                .frame(width: 320, height: 180)
                .clipShape(RoundedRectangle(cornerRadius: 14))
            VStack(alignment: .leading, spacing: 10) {
                Text(secondsLeft > 0 ? "UP NEXT IN \(secondsLeft)" : "UP NEXT").font(.caption.weight(.bold)).tracking(1.5).foregroundStyle(.secondary)
                Text(next.grandparentTitle ?? next.title).font(.headline).lineLimit(1)
                Text(TVUpNext.label(next)).font(.callout).foregroundStyle(.secondary).lineLimit(1)
                HStack(spacing: 20) {
                    Button(action: playNow) { Label("Play Now", systemImage: "play.fill") }
                        .focused(playFocused)
                    Button("Hide", action: hide)
                }
                .buttonStyle(TVActionStyle(compact: true))
            }
            .frame(width: 520, alignment: .leading)
        }
        .padding(24)
        .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 24))
        .focusSection()
    }
}

/// Apple TV sound output choices (Settings → Playback).
enum TVAudioOutput {
    /// Sends Dolby and DTS untouched to a receiver or soundbar (the built-in player; Apple's
    /// player already passes Dolby through when the TV's audio format allows it).
    static var passthrough: Bool {
        get { UserDefaults.standard.bool(forKey: "tv.audio.passthrough") }
        set { UserDefaults.standard.set(newValue, forKey: "tv.audio.passthrough") }
    }
    /// Surround soundtracks are mixed down to two channels (for TV speakers or headphones).
    static var stereoOnly: Bool {
        get { UserDefaults.standard.bool(forKey: "tv.audio.stereoOnly") }
        set { UserDefaults.standard.set(newValue, forKey: "tv.audio.stereoOnly"); applyChannelLimit() }
    }

    /// Asks tvOS for two output channels, or as many as the output supports.
    static func applyChannelLimit() {
        let session = AVAudioSession.sharedInstance()
        let channels = stereoOnly ? 2 : session.maximumOutputNumberOfChannels
        try? session.setPreferredOutputNumberOfChannels(max(1, min(channels, session.maximumOutputNumberOfChannels)))
    }
}

enum TVSpeedLabel {
    static func text(_ rate: Float) -> String { rate == 1 ? "Normal" : String(format: "%g×", rate) }
}

/// A video's chapters as the player's navigation markers, with a picture for each: the chapter
/// image the server made, else the preview thumbnail at the chapter's start.
@MainActor
enum TVChapterMarkers {
    static func groups(for item: PlexMetadata, api: PlexServerAPI, session: TVSession) async -> [AVNavigationMarkersGroup] {
        let chapters = item.chapters
        guard !chapters.isEmpty else { return [] }
        let previews = chapters.contains { $0.thumb == nil } ? await ScrubPreviews.load(api: api, item: item) : nil
        let durationMs = item.duration ?? 0
        var markers: [AVTimedMetadataGroup] = []
        for (i, chapter) in chapters.enumerated() {
            guard !Task.isCancelled else { return [] }
            let endMs = chapter.endTimeOffset ?? (i + 1 < chapters.count ? chapters[i + 1].startTimeOffset : durationMs)
            let range = CMTimeRange(start: CMTime(value: CMTimeValue(chapter.startTimeOffset), timescale: 1000),
                                    end: CMTime(value: CMTimeValue(max(endMs, chapter.startTimeOffset + 1000)), timescale: 1000))
            var metadata: [AVMetadataItem] = []
            let title = AVMutableMetadataItem()
            title.identifier = .commonIdentifierTitle
            title.value = chapter.title as NSString
            title.extendedLanguageTag = "und"
            metadata.append(title)
            var image: UIImage?
            if let thumb = chapter.thumb, let url = session.imageURL(thumb, width: 480, height: 270) {
                image = await ImageLoader.shared.image(for: url)
            }
            if image == nil { image = await previews?.image(atMs: chapter.startTimeOffset + 5000) }
            guard !Task.isCancelled else { return [] }
            if let image, let data = await Task.detached(priority: .utility, operation: {
                image.jpegData(compressionQuality: 0.8)
            }).value {
                let art = AVMutableMetadataItem()
                art.identifier = .commonIdentifierArtwork
                art.value = data as NSData
                art.dataType = kCMMetadataBaseDataType_JPEG as String
                art.extendedLanguageTag = "und"
                metadata.append(art)
            }
            markers.append(AVTimedMetadataGroup(items: metadata, timeRange: range))
        }
        return [AVNavigationMarkersGroup(title: "Chapters", timedNavigationMarkers: markers)]
    }
}
