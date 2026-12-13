import AVKit
import SwiftUI

/// Something to play: one item, or a queue (a season's episodes, an album's songs).
struct TVPlayRequest: Identifiable {
    let id = UUID()
    let queue: [PlexMetadata]
    let start: Int
    let resume: Bool

    init(item: PlexMetadata, resume: Bool) { queue = [item.forPlayback(serverID: MediaVersionChoice.serverID)]; start = 0; self.resume = resume }
    init(queue: [PlexMetadata], start: Int, resume: Bool = false) { self.queue = queue.map { $0.forPlayback(serverID: MediaVersionChoice.serverID) }; self.start = start; self.resume = resume }
}

/// Full-screen playback. Apple's player (Siri Remote scrubbing, chapters, audio and subtitle
/// menus) for what tvOS plays; the built-in VLC player for the rest.
struct TVPlayerView: View {
    @Environment(TVSession.self) private var session
    @Environment(\.dismiss) private var dismiss
    @State private var request: TVPlayRequest

    init(request: TVPlayRequest) { _request = State(initialValue: request) }

    var body: some View {
        let id = request.id
        Group {
            if request.queue.indices.contains(request.start),
               Self.useVLC(request.queue[request.start], relay: session.isRelayConnection) {
                TVVLCPlayerView(request: request, session: session, handoff: { next in
                    if request.id == id { request = next }
                })
            } else {
                TVPlayerRepresentable(request: request, session: session, handoff: { next in
                    if request.id == id { request = next }
                }) { if request.id == id { dismiss() } }
                    .ignoresSafeArea()
            }
        }
        .id(id)
    }

    static func useVLC(_ item: PlexMetadata, relay: Bool) -> Bool {
        BuiltInPlayer.handles(item) && TVVideoQuality.current(isRelay: relay) == .original
    }
}

/// Progress reports shared by both players.
enum TVPlaybackReporting {
    /// Reports against a given connection (the one playback started on, even if the session has moved on).
    static func report(_ item: PlexMetadata?, state: String, timeMs: Int, sessionID: String, api: PlexServerAPI?, isTranscoding: Bool = false) async {
        guard let item, let api, timeMs > 0 else { return }
        try? await api.timeline(ratingKey: item.ratingKey, key: item.key, state: state, timeMs: timeMs,
                                durationMs: item.duration, sessionID: sessionID, isTranscoding: isTranscoding)
        if state == "stopped", let d = item.duration, d > 0, Double(timeMs) / Double(d) > 0.9 {
            try? await api.scrobble(item.ratingKey)
        }
    }

    /// The item played to its end: stopped at its end and marked watched, once. (The report itself
    /// marks it watched when the duration is known; without one, `fallbackMs` is the last position.)
    static func reportFinished(_ item: PlexMetadata?, sessionID: String, api: PlexServerAPI?, fallbackMs: Int = 0) async {
        guard let item, let api else { return }
        let duration = item.duration ?? 0
        await report(item, state: "stopped", timeMs: duration > 0 ? duration : fallbackMs, sessionID: sessionID, api: api)
        if duration <= 0 { try? await api.scrobble(item.ratingKey) }
    }

    /// With conversion the original file’s embedded tracks are no longer available.
    static func burnSubtitleID(for item: PlexMetadata, converting: Bool = false) -> Int? {
        guard let sub = item.primaryPart?.selectedSubtitle else { return nil }
        if !converting, !sub.isSidecarText,
           PlaybackDecider.nativeTextSubtitleCodecs.contains((sub.codec ?? "").lowercased()) { return nil }
        return sub.id
    }
}

private struct TVPlayerRepresentable: UIViewControllerRepresentable {
    let request: TVPlayRequest
    let session: TVSession
    let handoff: (TVPlayRequest) -> Void
    let onFinish: () -> Void

    func makeCoordinator() -> TVPlaybackController {
        TVPlaybackController(request: request, session: session, handoff: handoff, onFinish: onFinish)
    }

    func makeUIViewController(context: Context) -> AVPlayerViewController {
        let vc = TVFocusedPlayerViewController()
        // Leaving the player stops playback, so a Picture in Picture window would just freeze.
        vc.allowsPictureInPicturePlayback = false
        vc.player = context.coordinator.player
        let startOver = UIAction(title: "Start Over", image: UIImage(systemName: "backward.end.fill")) { [weak coordinator = context.coordinator] _ in
            coordinator?.startOver()
        }
        let jumpToEnd = UIAction(title: "Jump to End", image: UIImage(systemName: "forward.end.fill")) { [weak coordinator = context.coordinator] _ in
            coordinator?.jumpToEnd()
        }
        var controls: [UIMenuElement] = [startOver, jumpToEnd]
        if request.queue.indices.contains(request.start), request.queue[request.start].isPlayableVideo {
            controls.append(TVPictureSize.menu(for: vc) { [weak coordinator = context.coordinator] size in
                coordinator?.rememberPictureSize(size)
            })
            controls.append(UIAction(title: "Playback Info", image: UIImage(systemName: "info.circle")) { [weak coordinator = context.coordinator] _ in
                coordinator?.showPlaybackInfo()
            })
        }
        controls.append(TVSleepTimer.shared.menu())
        vc.transportBarCustomMenuItems = controls
        vc.speeds = PlaybackSpeeds.video.map { AVPlaybackSpeed(rate: $0, localizedName: TVSpeedLabel.text($0)) }
        context.coordinator.viewController = vc
        context.coordinator.start()
        return vc
    }

    func updateUIViewController(_ vc: AVPlayerViewController, context: Context) {}

    static func dismantleUIViewController(_ vc: AVPlayerViewController, coordinator: TVPlaybackController) {
        coordinator.stop()
    }
}

/// A watchdog retry can become unnecessary while the replacement server route is being resolved.
enum TVPlaybackRecoveryCause {
    case itemFailed, stalled, userRetry

    func keepCurrentStream(opening: Bool, status: AVPlayer.TimeControlStatus, progressMs: Int) -> Bool {
        guard self == .stalled, !opening else { return false }
        return status == .paused || (status == .playing && abs(progressMs) > 500)
    }
}

/// Loads each item (direct play when tvOS can, otherwise the server converts it), resumes,
/// reports progress to Plex, and moves on to the next item in the queue.
@MainActor
final class TVPlaybackController: NSObject {
    let player = AVPlayer()
    weak var viewController: AVPlayerViewController?
    private let pictureScope: String?
    private var pictureKey: String?
    private var actionsShown: String?

    func rememberPictureSize(_ size: TVPictureSize) { size.save(for: pictureKey) }

    func showPlaybackInfo() {
        guard let viewController, viewController.presentedViewController == nil else { return }
        let panel = TVPlaybackInfoPanel(snapshot: { [weak self] in await self?.playbackInfo() },
                                        close: { [weak viewController] in viewController?.dismiss(animated: true) })
        let host = UIHostingController(rootView: panel)
        host.modalPresentationStyle = .overFullScreen
        host.modalTransitionStyle = .crossDissolve
        host.view.backgroundColor = .clear
        viewController.present(host, animated: true)
    }

    private func playbackInfo() async -> TVPlaybackInfo? {
        guard let current, let avItem = player.currentItem else { return nil }
        let audio = await TVPlaybackInfo.nativeAudio(avItem)
        guard player.currentItem === avItem else { return nil }
        return TVPlaybackInfo(item: current, player: "Apple TV player", converting: transcoding,
                              size: avItem.presentationSize, bitrateBps: avItem.accessLog()?.events.last?.indicatedBitrate, audio: audio,
                              serverSession: playbackAPI.map { .init(api: $0, id: sessionID, itemID: current.ratingKey) })
    }

    private var queue: [PlexMetadata]
    /// The episode after this one, offered at the credits with a countdown.
    private var upNext: PlexMetadata?
    private var upNextHidden = false
    private var upNextCountdown = TVUpNextCountdown()
    private let session: TVSession
    private var playbackAPI: PlexServerAPI?
    private let stallWatch = PlaybackStallWatch()
    private var recoveryTask: Task<Void, Never>?
    private var recoveryQuality: StreamingQuality?
    private var recoveryAttempts = 0
    private var opening = false
    private let onFinish: () -> Void
    private let handoff: (TVPlayRequest) -> Void
    private let autoplay: TVAutoplay
    private var chapterTask: Task<Void, Never>?
    private var index: Int
    private let resumeFirst: Bool
    private var current: PlexMetadata?
    private var sessionID = UUID().uuidString
    private var transcoding = false
    private var timeObserver: Any?
    private var endObserver: NSObjectProtocol?
    private var lastReport = Date.distantPast
    private var stopped = false
    private var sleepObserver: NSObjectProtocol?
    private var backgroundObserver: NSObjectProtocol?
    /// The newest load; an older one finishing late is ignored.
    private var loadID = UUID()
    private var statusObservation: NSKeyValueObservation?
    /// Compatible playback (a server conversion) was already tried for this item.
    /// A conversion that stopped (the server ends one left paused or while the app was away)
    /// was already restarted once for this item.
    /// The current stream opened at least once; a conversion that fails before then is retried as H.264.
    private var streamOpened = false
    private var avoidHEVC = false
    /// Profile and server the language choices are remembered for.
    private var languageScope = ""
    /// The player's audio/subtitle choice once it settled; a later change is the viewer's, and is remembered.
    private var languageBaseline: (audio: String?, subtitle: String?)?
    /// Where the current stream was asked to start: a stream that fails before opening retries from here.
    private var requestedStartMs: Int?
    private var selectionObserver: NSObjectProtocol?
    private var awakeObservation: NSKeyValueObservation?

    init(request: TVPlayRequest, session: TVSession, handoff: @escaping (TVPlayRequest) -> Void, onFinish: @escaping () -> Void) {
        self.handoff = handoff
        autoplay = TVAutoplay.mode(scope: session.profileScope)
        queue = request.queue
        index = request.start
        resumeFirst = request.resume
        self.session = session
        playbackAPI = session.api
        pictureScope = TVPictureSize.scope(session: session, api: session.api)
        self.onFinish = onFinish
        super.init()
        player.audiovisualBackgroundPlaybackPolicy = .pauses
        try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .moviePlayback)
        TVAudioOutput.applyChannelLimit()
    }

    func start() {
        TVMusicPlayer.shared.yieldToVideo()
        TVLiveNow.shared.stop()
        awakeObservation = TVKeepAwake.follow(player, owner: self)
        timeObserver = player.addPeriodicTimeObserver(forInterval: CMTime(seconds: 1, preferredTimescale: 1), queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.tick() }
        }
        sleepObserver = NotificationCenter.default.addObserver(forName: .tvSleepTimerFired, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.player.pause() }
        }
        // Save the video's paused position when the app goes to the background.
        backgroundObserver = NotificationCenter.default.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.pauseForBackground() }
        }
        Task { await load(index, resume: resumeFirst) }
    }

    func stop() {
        guard !stopped else { return }
        stallWatch.cancel()
        chapterTask?.cancel()
        recoveryTask?.cancel()
        stopped = true
        player.pause()
        awakeObservation = nil
        TVKeepAwake.hold(false, by: self)
        if let sleepObserver { NotificationCenter.default.removeObserver(sleepObserver) }
        if let backgroundObserver { NotificationCenter.default.removeObserver(backgroundObserver) }
        if let timeObserver { player.removeTimeObserver(timeObserver) }
        if let endObserver { NotificationCenter.default.removeObserver(endObserver) }
        if let selectionObserver { NotificationCenter.default.removeObserver(selectionObserver) }
        let finishedItem = current, time = currentMs, id = sessionID, wasTranscoding = transcoding, api = playbackAPI
        Task { [session] in
            await TVPlaybackReporting.report(finishedItem, state: "stopped", timeMs: time, sessionID: id, api: api, isTranscoding: wasTranscoding)
            if wasTranscoding, let api { await api.stopTranscode(sessionID: id) }
            session.contentVersion += 1
        }
    }

    private func pauseForBackground() {
        guard !stopped, player.rate != 0 else { return }
        player.pause()
        let item = current, time = currentMs, id = sessionID, api = playbackAPI
        Task { [transcoding] in await TVPlaybackReporting.report(item, state: "paused", timeMs: time, sessionID: id, api: api, isTranscoding: transcoding) }
    }

    private var currentMs: Int {
        let s = player.currentTime().seconds
        return s.isFinite ? Int(s * 1000) : 0
    }

    /// `startAtMs` restarts at a given point (after a failure); `compatible` asks the server to convert.
    private func load(_ i: Int, resume: Bool, startAtMs: Int? = nil, compatible: Bool = false, previousAPI: PlexServerAPI? = nil) async {
        guard !stopped, let api = playbackAPI, queue.indices.contains(i) else { return onFinish() }
        stallWatch.cancel()
        chapterTask?.cancel()
        recoveryTask?.cancel()
        recoveryTask = nil
        let id = UUID()
        loadID = id
        let newItem = i != index || current == nil
        if newItem { recoveryAttempts = 0; recoveryQuality = nil; avoidHEVC = false }
        var loaded = newItem ? queue[i] : (current ?? queue[i])
        index = i
        if loaded.primaryPart?.key == nil, let fresh = try? await api.metadata(loaded.ratingKey, cachedFirst: true) {
            loaded = fresh.usingPlaybackVersion(of: loaded)
        }
        guard !stopped, id == loadID else { return }
        languageScope = TVLanguagePreference.scope(session: session)
        if loaded.isPlayableVideo {
            loaded = await session.applyingPreferredStreams(to: loaded, api: api)
            guard !stopped, id == loadID else { return }
        }
        if newItem, !compatible, TVPlayerView.useVLC(loaded, relay: session.isRelayConnection) {
            queue[i] = loaded
            handoff(TVPlayRequest(queue: queue, start: i, resume: resume))
            return
        }
        let item = loaded
        current = item
        pictureKey = TVPictureSize.preferenceKey(for: item, scope: pictureScope)
        viewController?.videoGravity = TVPictureSize.saved(for: pictureKey).nativeGravity
        requestedStartMs = startAtMs ?? (resume ? item.viewOffset : nil)
        let previousSession = sessionID, wasTranscoding = transcoding
        sessionID = UUID().uuidString
        // A conversion being replaced (a retry) is ended on the server.
        if wasTranscoding, startAtMs != nil { Task { await (previousAPI ?? api).stopTranscode(sessionID: previousSession) } }
        upNext = nil; upNextHidden = false; upNextCountdown.reset(); actionsShown = nil
        viewController?.contextualActions = []
        Task { [queue, index] in
            let next = await TVUpNext.next(after: item, queue: queue, index: index, api: api)
            if !stopped, loadID == id { upNext = next }
        }
        // A subtitle Apple's player can't draw (an external file, PGS…) is burned in by the server.
        let quality: StreamingQuality = item.kind == .track ? .original : (recoveryQuality ?? TVVideoQuality.current(isRelay: session.isRelayConnection))
        let isLocal = ServerDirectory.shared.server(id: api.serverID)?.connections
            .first { $0.uri == api.baseURL.absoluteString }?.local ?? session.isLocalConnection
        let direct = !compatible && PlaybackDecider.shouldDirectPlay(item, quality: quality)
            && TVPlaybackReporting.burnSubtitleID(for: item) == nil
        let burn = TVPlaybackReporting.burnSubtitleID(for: item, converting: !direct)
        let url = direct ? PlaybackDecider.directURL(api: api, item: item)
            : PlaybackDecider.transcodeURL(api: api, item: item, quality: quality, sessionID: sessionID,
                                           isLocal: isLocal, music: item.kind == .track, burnSubtitleID: burn,
                                           allowHEVC: !avoidHEVC)
        guard let url else { return onFinish() }
        transcoding = !direct

        let avItem = AVPlayerItem(url: url)
        opening = true
        avItem.externalMetadata = metadata(for: item, artwork: nil)
        player.replaceCurrentItem(with: avItem)
        if let endObserver { NotificationCenter.default.removeObserver(endObserver) }
        endObserver = NotificationCenter.default.addObserver(forName: .AVPlayerItemDidPlayToEndTime, object: avItem, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.itemEnded() }
        }
        watch(avItem)
        // A failed stream recovers instead of leaving a stuck player.
        streamOpened = false
        statusObservation = avItem.observe(\.status) { [weak self] item, _ in
            let status = item.status
            DispatchQueue.main.async { [weak self] in
                guard let self, !self.stopped, self.loadID == id, self.player.currentItem === item else { return }
                switch status {
                case .readyToPlay:
                    self.streamOpened = true
                    self.trackLanguages(of: item)
                case .failed:
                    self.playbackFailed(item.error, cause: .itemFailed)
                default: break
                }
            }
        }
        if let offset = startAtMs ?? (resume ? item.viewOffset : nil), offset > 0 {
            // Jump once the stream is open (as on iPhone): a seek queued before then lands on a
            // conversion that's still starting, and the sound can come in out of step.
            for _ in 0..<100 where avItem.status == .unknown {
                try? await Task.sleep(for: .milliseconds(100))
                guard !stopped, id == loadID else { return }
            }
            // Failed: the status observer recovers. Still opening after 10 s: seek anyway (it's
            // queued until the stream is ready) rather than never starting.
            guard avItem.status != .failed else { return }
            await player.seek(to: CMTime(value: CMTimeValue(offset), timescale: 1000), toleranceBefore: .zero, toleranceAfter: .zero)
        }
        // Closed (or replaced by a newer load) while seeking: don't start playing again.
        guard !stopped, id == loadID, player.currentItem === avItem else { return }
        opening = false
        player.play()
        // Finished loading after the app was left.
        if UIApplication.shared.applicationState == .background { player.pause() }
        lastReport = .distantPast

        // Load markers and chapter artwork without holding up the stream.
        if item.isPlayableVideo {
            chapterTask = Task {
                var details = item
                if details.markers.isEmpty || details.chapters.isEmpty,
                   let fresh = try? await api.metadata(item.ratingKey) {
                    guard !stopped, loadID == id, player.currentItem === avItem else { return }
                    details.markers = fresh.markers
                    details.chapters = fresh.chapters
                    current?.markers = fresh.markers
                    current?.chapters = fresh.chapters
                }
                guard !details.chapters.isEmpty else { return }
                let groups = await TVChapterMarkers.groups(for: details, api: api, session: session)
                if !Task.isCancelled, player.currentItem === avItem, !groups.isEmpty { avItem.navigationMarkerGroups = groups }
            }
        }

        // Artwork for the info panel and the Now Playing screen, once it loads.
        let artPath = item.kind == .track ? (item.parentThumb ?? item.thumb) : (item.kind == .episode ? item.grandparentThumb ?? item.thumb : item.thumb)
        if let artURL = session.imageURL(artPath, width: 600, height: 900), let image = await ImageLoader.shared.image(for: artURL),
           current?.ratingKey == item.ratingKey {
            avItem.externalMetadata = metadata(for: item, artwork: image)
        }
    }

    func startOver() {
        guard !stopped, !opening, player.currentItem?.status == .readyToPlay else { return }
        player.seek(to: .zero, toleranceBefore: .zero, toleranceAfter: .zero)
    }

    func jumpToEnd() {
        guard !stopped, !opening, let item = player.currentItem, item.status == .readyToPlay else { return }
        let duration = CMTimeConvertScale(item.duration, timescale: 1000, method: .roundTowardZero)
        let durationMs = duration.isNumeric && duration.value > 0 ? Int(clamping: duration.value) : (current?.duration ?? 0)
        guard let ms = TVPlaybackPosition.endTarget(durationMs: durationMs, after: currentMs) else { return }
        player.seek(to: CMTime(value: CMTimeValue(ms), timescale: 1000), toleranceBefore: .zero, toleranceAfter: .zero)
    }

    /// Applies the remembered languages to the file's own tracks, then remembers what the viewer
    /// picks in the player's audio and subtitle menus.
    private func trackLanguages(of avItem: AVPlayerItem) {
        guard player.currentItem === avItem, current?.isPlayableVideo == true else { return }
        if let selectionObserver { NotificationCenter.default.removeObserver(selectionObserver) }
        languageBaseline = nil
        let scope = languageScope
        Task { [weak self] in
            guard let self, !stopped, player.currentItem === avItem else { return }
            if !transcoding, let current {
                await TVLanguagePreference.apply(scope: scope, to: avItem, part: current.primaryPart,
                                                 explicit: session.streamChoice(for: current))
            }
            let baseline = await TVLanguagePreference.selection(in: avItem)
            guard !stopped, player.currentItem === avItem else { return }
            languageBaseline = baseline
            selectionObserver = NotificationCenter.default.addObserver(forName: AVPlayerItem.mediaSelectionDidChangeNotification,
                                                                       object: avItem, queue: .main) { [weak self] _ in
                MainActor.assumeIsolated { self?.selectionChanged(avItem) }
            }
        }
    }

    private func selectionChanged(_ avItem: AVPlayerItem) {
        let scope = languageScope
        Task {
            guard let now = await TVLanguagePreference.selection(in: avItem), !stopped,
                  player.currentItem === avItem, let before = languageBaseline else { return }
            if now.audio != before.audio { TVLanguagePreference.rememberAudio(now.audio, scope: scope) }
            if now.subtitle != before.subtitle { TVLanguagePreference.rememberSubtitle(now.subtitle, scope: scope) }
            languageBaseline = now
        }
    }

    /// The original file failed: try once more as a server conversion at the same point. If that
    /// fails too, say so and offer to try again.
    private func watch(_ item: AVPlayerItem) {
        stallWatch.start(position: { [weak self, weak item] in
            guard let self, let item, self.player.currentItem === item,
                  UIApplication.shared.applicationState != .background,
                  self.opening || self.player.timeControlStatus != .paused else { return nil }
            let time = item.currentTime().seconds
            return time.isFinite ? time : 0
        }, stalled: { [weak self] in self?.playbackFailed(nil, cause: .stalled) })
    }

    private func playbackFailed(_ error: Error?, cause: TVPlaybackRecoveryCause) {
        guard !stopped, current != nil, recoveryTask == nil else { return }
        stallWatch.cancel()
        let position = opening ? requestedStartMs : currentMs
        if recoveryAttempts < 4, let oldAPI = playbackAPI {
            let cap = recoveryQuality ?? TVVideoQuality.current(isRelay: session.isRelayConnection)
            let retryQuality = cause != .itemFailed || recoveryAttempts > 0 ? cap.lowerForStall : cap
            if transcoding && !streamOpened { avoidHEVC = true }
            let id = loadID
            recoveryAttempts += 1
            recoveryTask = Task { [weak self] in
                let route = (try? await ConnectionResolver.playbackRoute(replacing: oldAPI)) ?? oldAPI
                guard let self, !Task.isCancelled, !self.stopped, self.loadID == id else { return }
                self.recoveryTask = nil
                if cause.keepCurrentStream(opening: self.opening, status: self.player.timeControlStatus,
                                           progressMs: self.currentMs - (position ?? 0)), let item = self.player.currentItem {
                    self.recoveryAttempts -= 1
                    self.watch(item)
                    return
                }
                guard ServerDirectory.shared.authorizes(oldAPI) else { self.onFinish(); return }
                let relay = ServerDirectory.shared.server(id: route.serverID)?.connections
                    .first { $0.uri == route.baseURL.absoluteString }?.relay == true
                self.recoveryQuality = relay ? .limited(retryQuality, to: TVVideoQuality.relayQuality) : retryQuality
                self.playbackAPI = route
                let resumeAt = self.opening ? (position ?? 0) : self.currentMs
                await self.load(self.index, resume: false, startAtMs: resumeAt, compatible: true, previousAPI: oldAPI)
            }
            return
        }
        player.pause()
        let alert = UIAlertController(title: "Couldn't Play", message: error?.localizedDescription ?? "The connection is too slow to continue.", preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "Try Again", style: .default) { [weak self] _ in
            guard let self else { return }
            self.recoveryAttempts = 0
            self.playbackFailed(nil, cause: .userRetry)
        })
        alert.addAction(UIAlertAction(title: "Close", style: .cancel) { [weak self] _ in self?.onFinish() })
        viewController?.present(alert, animated: true)
    }

    private func tick() {
        updateContextualActions()
        guard let current, Date().timeIntervalSince(lastReport) >= 10 else { return }
        lastReport = Date()
        let state = player.timeControlStatus == .paused ? "paused" : "playing"
        let time = currentMs, id = sessionID, api = playbackAPI
        Task { [transcoding] in await TVPlaybackReporting.report(current, state: state, timeMs: time, sessionID: id, api: api, isTranscoding: transcoding) }
    }

    /// The player's own contextual buttons: Up Next (with a countdown) at the credits, otherwise
    /// Skip Intro / Skip Credits while a marker is playing.
    private func updateContextualActions() {
        let ms = currentMs
        if autoplay != .off, let current, let next = upNext, !upNextHidden, !TVSleepTimer.shared.atEndOfItem,
           let trigger = TVUpNext.trigger(for: current, durationMs: current.duration ?? 0), ms >= trigger {
            let early = autoplay.allowsEarlyAdvance(current, time: ms, duration: current.duration ?? 0)
            if !early { upNextCountdown.reset() }
            let left = early ? upNextCountdown.secondsLeft(atMs: ms) : 0
            if early && left == 0 { return playNext() }
            let key = "next-\(left)"
            guard key != actionsShown else { return }
            actionsShown = key
            // The play button comes last: tvOS focuses the rightmost action, so a click plays it.
            viewController?.contextualActions = [
                UIAction(title: "Hide", image: UIImage(systemName: "xmark")) { [weak self] _ in
                    self?.upNextHidden = true
                    self?.actionsShown = nil
                    self?.viewController?.contextualActions = []
                },
                UIAction(title: !early ? "Play Next Now" : (next.kind == .episode ? "Next Episode in \(left)" : "Up Next in \(left)"), image: UIImage(systemName: "play.fill")) { [weak self] _ in self?.playNext() },
            ]
            return
        }
        upNextCountdown.reset()
        let marker = current?.markers.first { ["intro", "credits"].contains($0.type) && ms >= $0.startTimeOffset && ms < $0.endTimeOffset - 1000 }
        let label = marker.map { $0.type == "intro" ? "Skip Intro" : "Skip Credits" }
        guard label != actionsShown else { return }
        actionsShown = label
        if let marker, let label {
            let target = CMTime(value: CMTimeValue(marker.endTimeOffset), timescale: 1000)
            viewController?.contextualActions = [UIAction(title: label, image: UIImage(systemName: "forward.end.fill")) { [weak self] _ in
                self?.player.seek(to: target, toleranceBefore: .zero, toleranceAfter: .zero)
            }]
        } else {
            viewController?.contextualActions = []
        }
    }

    /// Finishes this episode (marks it watched) and starts the next one.
    private func playNext() {
        guard let next = upNext else { return }
        upNext = nil
        actionsShown = nil
        viewController?.contextualActions = []
        detachOutgoingItem()
        finishCurrent()
        if !(queue.indices.contains(index + 1) && queue[index + 1].ratingKey == next.ratingKey) {
            queue.insert(next, at: index + 1)
        }
        Task { await load(index + 1, resume: false) }
    }

    /// The old episode stops and can no longer report its end while the next one loads
    /// (an end arriving then would advance a second time and skip an episode).
    private func detachOutgoingItem() {
        player.pause()
        if let endObserver { NotificationCenter.default.removeObserver(endObserver) }
        endObserver = nil
    }

    private func finishCurrent() {
        let finished = current, id = sessionID, wasTranscoding = transcoding, api = playbackAPI, position = currentMs
        transcoding = false
        Task {
            await TVPlaybackReporting.reportFinished(finished, sessionID: id, api: api, fallbackMs: position)
            if wasTranscoding, let api { await api.stopTranscode(sessionID: id) }
        }
        current = nil
    }

    private func itemEnded() {
        // Already moving on (Up Next was chosen as this ended): nothing more to do.
        guard current != nil else { return }
        // The sleep timer set to the end of this episode: stop here.
        if TVSleepTimer.shared.shouldStopAtItemEnd() {
            finishCurrent()
            session.contentVersion += 1
            return onFinish()
        }
        // Up Next goes on unless it was hidden.
        if autoplay != .off, upNext != nil, !upNextHidden { return playNext() }
        detachOutgoingItem()
        finishCurrent()
        if autoplay != .off, index + 1 < queue.count, !upNextHidden {
            Task { await load(index + 1, resume: false) }
        } else {
            session.contentVersion += 1
            onFinish()
        }
    }

    private func metadata(for item: PlexMetadata, artwork: UIImage?) -> [AVMetadataItem] {
        func entry(_ id: AVMetadataIdentifier, _ value: (NSCopying & NSObjectProtocol)?) -> AVMetadataItem? {
            guard let value else { return nil }
            let m = AVMutableMetadataItem()
            m.identifier = id
            m.value = value
            m.extendedLanguageTag = "und"
            return m.copy() as? AVMetadataItem
        }
        let subtitle: String? = switch item.kind {
        case .episode: [item.grandparentTitle, item.subtitleLine].compactMap { $0 }.joined(separator: " · ")
        case .track: [item.grandparentTitle, item.parentTitle].compactMap { $0 }.joined(separator: " · ")
        default: item.tvMetaLine
        }
        return [
            entry(.commonIdentifierTitle, item.title as NSString),
            entry(.iTunesMetadataTrackSubTitle, subtitle.map { $0 as NSString }),
            entry(.commonIdentifierDescription, item.summary.map { $0 as NSString }),
            entry(.commonIdentifierArtwork, artwork?.jpegData(compressionQuality: 0.85).map { $0 as NSData }),
        ].compactMap { $0 }
    }
}
