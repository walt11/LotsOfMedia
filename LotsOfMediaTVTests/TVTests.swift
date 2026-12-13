import XCTest
import AVFoundation
import AVKit
@testable import LotsOfMediaTV

private func meta(_ j: [String: Any]) throws -> PlexMetadata {
    let data = try JSONSerialization.data(withJSONObject: ["MediaContainer": ["Metadata": [j]]])
    return try XCTUnwrap(PlexServerAPI.decodeContainer(data).metadata.first)
}

/// Up Next: when it appears and what it says.
final class TVUpNextTests: XCTestCase {
    func testStartsAtTheEndCredits() throws {
        let ep = try meta(["ratingKey": "1", "type": "episode", "title": "Pilot", "duration": 1_800_000,
                           "Marker": [["type": "intro", "startTimeOffset": 30_000, "endTimeOffset": 90_000],
                                      ["type": "credits", "startTimeOffset": 1_700_000, "endTimeOffset": 1_800_000]]])
        XCTAssertEqual(TVUpNext.trigger(for: ep, durationMs: 1_800_000), 1_700_000)
    }

    func testThirtySecondsBeforeTheEndWithoutCredits() throws {
        let ep = try meta(["ratingKey": "1", "type": "episode", "title": "Pilot", "duration": 90_000])
        XCTAssertEqual(TVUpNext.trigger(for: ep, durationMs: 90_000), 60_000)
        XCTAssertNil(TVUpNext.trigger(for: ep, durationMs: 45_000), "Clips under a minute get no Up Next")
    }

    func testStartsAtTheFinalCreditsNotCreditsOverTheLastScene() throws {
        let ep = try meta(["ratingKey": "1", "type": "episode", "title": "Pilot", "duration": 1_800_000,
                           "Marker": [["type": "credits", "startTimeOffset": 1_620_000, "endTimeOffset": 1_680_000],
                                      ["type": "credits", "startTimeOffset": 1_740_000, "endTimeOffset": 1_800_000, "final": true]]])
        XCTAssertEqual(TVUpNext.trigger(for: ep, durationMs: 1_800_000), 1_740_000)
        let unflagged = try meta(["ratingKey": "1", "type": "episode", "title": "Pilot", "duration": 1_800_000,
                                  "Marker": [["type": "credits", "startTimeOffset": 1_620_000, "endTimeOffset": 1_680_000],
                                             ["type": "credits", "startTimeOffset": 1_740_000, "endTimeOffset": 1_800_000]]])
        XCTAssertEqual(TVUpNext.trigger(for: unflagged, durationMs: 1_800_000), 1_740_000)
    }

    func testCountdownRunsWithPlaybackFromWhereItAppeared() {
        var c = TVUpNextCountdown()
        // Resumed (or jumped) well past the start of the credits: the full countdown, not zero.
        XCTAssertEqual(c.secondsLeft(atMs: 1_760_000), 10)
        XCTAssertEqual(c.secondsLeft(atMs: 1_761_000), 9)
        XCTAssertEqual(c.secondsLeft(atMs: 1_761_000), 9, "Paused: no time passes")
        // A skip forward doesn't use up the countdown.
        XCTAssertEqual(c.secondsLeft(atMs: 1_771_000), 9)
        for s in 1...9 { _ = c.secondsLeft(atMs: 1_771_000 + s * 1000) }
        XCTAssertEqual(c.secondsLeft(atMs: 1_780_000), 0)
        c.reset()
        XCTAssertEqual(c.secondsLeft(atMs: 1_740_000), 10)
    }

    func testLabel() throws {
        let next = try meta(["ratingKey": "2", "type": "episode", "title": "Second", "index": 2, "parentIndex": 1])
        XCTAssertEqual(TVUpNext.label(next), "S1 E2 · Second")
    }
}

final class TVPlaybackRecoveryTests: XCTestCase {
    func testTryAgainReopensTheStreamPausedByTheFailureAlert() {
        XCTAssertFalse(TVPlaybackRecoveryCause.userRetry.keepCurrentStream(opening: false, status: .paused, progressMs: 0))
    }

    func testWatchdogPreservesViewerPauseAndPlaybackThatRecoveredByItself() {
        let cause = TVPlaybackRecoveryCause.stalled
        XCTAssertTrue(cause.keepCurrentStream(opening: false, status: .paused, progressMs: 0))
        XCTAssertTrue(cause.keepCurrentStream(opening: false, status: .playing, progressMs: 1_000))
        XCTAssertFalse(cause.keepCurrentStream(opening: false, status: .waitingToPlayAtSpecifiedRate, progressMs: 0))
        XCTAssertFalse(cause.keepCurrentStream(opening: true, status: .paused, progressMs: 0))
    }
}

final class TVPlaybackInfoTests: XCTestCase {
    func testOriginalVideoCanBeRepackagedOrHaveOnlyItsAudioConverted() {
        XCTAssertEqual(TVPlaybackInfo.Delivery.mode(videoConverted: false, audioConverted: false), "Direct Stream")
        XCTAssertEqual(TVPlaybackInfo.Delivery.mode(videoConverted: false, audioConverted: true), "Original video · Audio transcoding")
        XCTAssertEqual(TVPlaybackInfo.Delivery.mode(videoConverted: true, audioConverted: false), "Video transcoding")
    }

    func testConversionShowsDeliveredValuesAndKeepsUnknownsDistinct() throws {
        let film = try meta(["ratingKey": "1", "type": "movie", "title": "Film",
                             "Media": [["width": 3840, "height": 2160, "bitrate": 20000, "audioCodec": "dts", "audioChannels": 6]]])
        let stream = TVPlaybackInfo(item: film, player: "Apple TV player", converting: true,
                                    size: CGSize(width: 1280, height: 720), bitrateBps: 2_000_000, audio: "AAC · Stereo")
        XCTAssertEqual(stream.source.resolution, "3840 × 2160")
        XCTAssertEqual(stream.stream.resolution, "1280 × 720")
        XCTAssertEqual(stream.source.bitrate, "20.0 Mbps")
        XCTAssertEqual(stream.stream.bitrate, "2.0 Mbps")
        XCTAssertEqual(stream.stream.audio, "AAC · Stereo")
        let unknown = TVPlaybackInfo(item: film, player: "VLC player", converting: true, size: .zero, bitrateBps: -1, audio: nil)
        XCTAssertNil(unknown.stream.resolution)
        XCTAssertNil(unknown.stream.audio)
        XCTAssertNil(unknown.stream.bitrate)
        let direct = TVPlaybackInfo(item: film, player: "VLC player", converting: false, size: .zero, bitrateBps: nil, audio: nil)
        XCTAssertEqual(direct.stream.bitrate, direct.source.bitrate)
        XCTAssertEqual(direct.stream.audio, "DTS · 6 channels")
    }
}

final class TVPictureSizeTests: XCTestCase {
    func testRememberedPictureSizeFollowsTheSeriesAndProfile() throws {
        let suite = "tv-picture-test-" + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let first = try meta(["ratingKey": "42", "type": "episode", "grandparentRatingKey": "9"])
        let next = try meta(["ratingKey": "43", "type": "episode", "grandparentRatingKey": "9"])
        let movie = try meta(["ratingKey": "9", "type": "movie"])
        let firstKey = try XCTUnwrap(TVPictureSize.preferenceKey(for: first, scope: "server-profile"))
        let nextKey = TVPictureSize.preferenceKey(for: next, scope: "server-profile")
        XCTAssertEqual(firstKey, nextKey)
        TVPictureSize.fill.save(for: firstKey, defaults: defaults)
        XCTAssertEqual(TVPictureSize.saved(for: nextKey, defaults: defaults).nativeGravity, .resizeAspectFill)
        XCTAssertEqual(TVPictureSize.saved(for: TVPictureSize.preferenceKey(for: movie, scope: "server-profile"), defaults: defaults), .fit)
        XCTAssertEqual(TVPictureSize.saved(for: TVPictureSize.preferenceKey(for: next, scope: "other-profile"), defaults: defaults), .fit)
        TVPictureSize.manual(1.5).save(for: firstKey, defaults: defaults)
        XCTAssertEqual(TVPictureSize.saved(for: nextKey, defaults: defaults), .manual(1.5))
        TVPictureSize.fit.save(for: nextKey, defaults: defaults)
        XCTAssertEqual(TVPictureSize.saved(for: firstKey, defaults: defaults), .fit)
    }

    func testFillCropsWideAndNarrowMoviesWithoutStretching() {
        let screen = CGSize(width: 1920, height: 1080)
        XCTAssertEqual(TVPictureSize.fill.scale(video: CGSize(width: 960, height: 400), in: screen), 1.35, accuracy: 0.0001)
        XCTAssertEqual(TVPictureSize.fill.scale(video: CGSize(width: 640, height: 480), in: screen), 4.0 / 3, accuracy: 0.0001)
        XCTAssertEqual(TVPictureSize.fill.scale(video: screen, in: screen), 1)
        XCTAssertEqual(TVPictureSize.fill.scale(video: .zero, in: screen), 1)
        XCTAssertEqual(TVPictureSize.fill.scale(video: screen, in: .zero), 1)
    }

    func testFitAndManualZoomStayIndependentOfAspectRatio() {
        let screen = CGSize(width: 1920, height: 1080)
        let video = CGSize(width: 960, height: 400)
        XCTAssertEqual(TVPictureSize.fit.scale(video: video, in: screen), 1)
        XCTAssertEqual(TVPictureSize.manual(1.5).scale(video: video, in: screen), 1.5)
    }
}

/// Matching the TV's picture mode to a video.
final class TVDisplayMatchTests: XCTestCase {
    private func movie(frameRate: Double?, dovi: Bool = false, trc: String? = nil) throws -> PlexMetadata {
        var stream: [String: Any] = ["id": 1, "streamType": 1]
        if let frameRate { stream["frameRate"] = frameRate }
        if dovi { stream["DOVIPresent"] = true }
        if let trc { stream["colorTrc"] = trc }
        return try meta(["ratingKey": "m", "type": "movie", "title": "Film",
                         "Media": [["id": 1, "width": 3840, "height": 2160, "Part": [["id": 1, "Stream": [stream]]]]]])
    }

    func testNoCriteriaWithoutAFrameRate() throws {
        XCTAssertNil(TVDisplayMatch.criteria(for: try movie(frameRate: nil)))
    }

    func testCriteriaForSDRAndHDRFiles() throws {
        XCTAssertNotNil(TVDisplayMatch.criteria(for: try movie(frameRate: 23.976)))
        XCTAssertNotNil(TVDisplayMatch.criteria(for: try movie(frameRate: 23.976, dovi: true)))
        XCTAssertNotNil(TVDisplayMatch.criteria(for: try movie(frameRate: 59.94, trc: "smpte2084")))
    }
}

/// Bringing back the music queue: which position wins, and upgrading older saves.
final class TVMusicRestoreTests: XCTestCase {
    private func saved(_ id: UUID?) throws -> TVMusicPlayer.SavedQueue {
        let songs = try (1...3).map { try meta(["ratingKey": "\($0)", "type": "track", "title": "Song \($0)"]) }
        return TVMusicPlayer.SavedQueue(items: songs, index: 0, positionMs: 1_000, serverID: "s", snapshotID: id)
    }

    func testAMatchingCheckpointIsUsed() throws {
        let id = UUID()
        let plan = TVMusicPlayer.restorePlan(saved: try saved(id), checkpoint: .init(index: 2, positionMs: 42_000, snapshotID: id))
        XCTAssertEqual(plan.index, 2); XCTAssertEqual(plan.positionMs, 42_000); XCTAssertFalse(plan.rewriteQueue)
    }

    func testAnotherQueuesCheckpointIsIgnored() throws {
        let plan = TVMusicPlayer.restorePlan(saved: try saved(UUID()), checkpoint: .init(index: 2, positionMs: 42_000, snapshotID: UUID()))
        XCTAssertEqual(plan.index, 0); XCTAssertEqual(plan.positionMs, 1_000)
    }

    func testOlderSavesAreRewritten() throws {
        let plan = TVMusicPlayer.restorePlan(saved: try saved(nil), checkpoint: nil)
        XCTAssertTrue(plan.rewriteQueue, "A save without a snapshot ID is rewritten so later checkpoints match")
        XCTAssertEqual(plan.positionMs, 1_000)
    }

    func testOlderSaveFilesDecode() throws {
        let songs = [["ratingKey": "1", "type": "track", "title": "Song"]]
        let json = try JSONSerialization.data(withJSONObject: ["items": songs, "index": 0, "positionMs": 5, "serverID": "s"])
        XCTAssertNil(try JSONDecoder().decode(TVMusicPlayer.SavedQueue.self, from: json).snapshotID)
    }
}

/// Live TV's recent and last channels are kept per profile; without one they're the server's.
final class TVLiveTVProfileKeyTests: XCTestCase {
    func testRecentChannelsArePerProfile() {
        XCTAssertEqual(LiveTVStore.profileKey("live.recent.", "srv", profile: "sam"), "live.recent.srv|sam")
        XCTAssertNotEqual(LiveTVStore.profileKey("live.recent.", "srv", profile: "sam"), LiveTVStore.profileKey("live.recent.", "srv", profile: "alex"))
        XCTAssertEqual(LiveTVStore.profileKey("live.recent.", "srv", profile: nil), "live.recent.srv")
    }
}

/// Top Shelf links carry their server.
final class TVTopShelfLinkTests: XCTestCase {
    func testLinksRoundTrip() throws {
        let link = try XCTUnwrap(TopShelfSnapshot.parse(TopShelfSnapshot.link("item", "55", server: "srv")))
        XCTAssertEqual(link.action, "item"); XCTAssertEqual(link.key, "55"); XCTAssertEqual(link.server, "srv")
    }

    /// Top Shelf links name the profile whose Continue Watching they came from.
    func testTopShelfLinkCarriesProfile() throws {
        let link = try XCTUnwrap(TopShelfSnapshot.parse(TopShelfSnapshot.link("play", "7", server: "srv", user: "abc-uuid")))
        XCTAssertEqual(link.user, "abc-uuid"); XCTAssertEqual(link.server, "srv")
        XCTAssertNil(try XCTUnwrap(TopShelfSnapshot.parse(TopShelfSnapshot.link("play", "7", server: "srv"))).user)
    }

    /// The profile's name rides along for the Top Shelf heading; snapshots saved before it still load.
    func testSnapshotKeepsProfileName() throws {
        let saved = TopShelfSnapshot(items: [], serverID: "srv", userID: "abc-uuid", userName: "Sam")
        let decoded = try JSONDecoder().decode(TopShelfSnapshot.self, from: JSONEncoder().encode(saved))
        XCTAssertEqual(decoded.userName, "Sam"); XCTAssertEqual(decoded.userID, "abc-uuid")
        let old = try JSONDecoder().decode(TopShelfSnapshot.self, from: Data(#"{"items":[],"serverID":"srv","userID":"abc-uuid"}"#.utf8))
        XCTAssertNil(old.userName)
    }
}

/// Back on the Live TV page, press by press: deep in the guide → the first channel (on now) →
/// the playing corner window → the tab bar (where Down reaches the filters, then the guide).
final class TVLiveBackTests: XCTestCase {
    private let nowSlot = LiveTVStore.slot(containing: Date())

    func testScrolledGuideGoesFirstToTheFirstChannel() {
        XCTAssertTrue(TVLiveBack.awayFromNow(windowStart: nowSlot, nowSlot: nowSlot, focusedRow: 6), "scrolled down")
        XCTAssertTrue(TVLiveBack.awayFromNow(windowStart: nowSlot.addingTimeInterval(1800), nowSlot: nowSlot, focusedRow: 0), "later in time")
        XCTAssertFalse(TVLiveBack.awayFromNow(windowStart: nowSlot, nowSlot: nowSlot, focusedRow: 0))
        XCTAssertEqual(TVLiveBack.step(awayFromNow: true, windowCanTakeFocus: true), .firstChannel)
        XCTAssertEqual(TVLiveBack.step(awayFromNow: true, windowCanTakeFocus: false), .firstChannel)
    }

    func testTheWindowTakesFocusOnlyWhilePlayingInTheCorner() {
        XCTAssertTrue(TVLiveBack.windowCanTakeFocus(playing: true, fullScreen: false, windowFocused: false))
        XCTAssertFalse(TVLiveBack.windowCanTakeFocus(playing: false, fullScreen: false, windowFocused: false), "nothing playing")
        XCTAssertFalse(TVLiveBack.windowCanTakeFocus(playing: true, fullScreen: true, windowFocused: false), "full screen")
        XCTAssertFalse(TVLiveBack.windowCanTakeFocus(playing: true, fullScreen: false, windowFocused: true), "already focused")
    }

    /// The whole sequence, with each press updating the state the way the page does.
    func testSequenceWithAChannelPlaying() {
        var row = 6, windowStart = nowSlot.addingTimeInterval(3600), windowFocused = false
        var route: [TVLiveBack] = []
        for _ in 0..<3 {
            let step = TVLiveBack.step(
                awayFromNow: TVLiveBack.awayFromNow(windowStart: windowStart, nowSlot: nowSlot, focusedRow: row),
                windowCanTakeFocus: TVLiveBack.windowCanTakeFocus(playing: true, fullScreen: false, windowFocused: windowFocused))
            route.append(step)
            switch step {
            case .firstChannel: row = 0; windowStart = nowSlot
            case .window: windowFocused = true
            case .tabBar: break
            }
        }
        XCTAssertEqual(route, [.firstChannel, .window, .tabBar])
    }

    func testSequenceWithNothingPlaying() {
        XCTAssertEqual(TVLiveBack.step(awayFromNow: true, windowCanTakeFocus: false), .firstChannel)
        XCTAssertEqual(TVLiveBack.step(awayFromNow: false, windowCanTakeFocus: false), .tabBar)
    }
}

@MainActor
final class TVLiveJumpToLiveTests: XCTestCase {
    /// An open DVR window with playback paused at its beginning.
    private final class DVRItem: AVPlayerItem, @unchecked Sendable {
        override var seekableTimeRanges: [NSValue] {
            [NSValue(timeRange: CMTimeRange(start: .zero, duration: CMTime(value: 120, timescale: 1)))]
        }
    }

    func testReopeningFullScreenRestoresJumpWhileBehindLive() throws {
        let channel = try JSONDecoder().decode(LiveChannel.self, from: Data(#"{"id":"fixture","vcn":"2.1","title":"Test"}"#.utf8))
        let playback = TVLivePlaybackController(channel: channel, session: TVSession(), onClose: {})
        playback.player.replaceCurrentItem(with: DVRItem(asset: AVMutableComposition()))
        let first = AVPlayerViewController()
        first.player = playback.player
        playback.viewController = first
        playback.refreshMenu()
        XCTAssertEqual(first.contextualActions.map(\.title), ["Jump to Live"])

        first.player = nil
        playback.viewController = nil
        let reopened = AVPlayerViewController()
        reopened.player = playback.player
        playback.viewController = reopened
        playback.refreshMenu()
        XCTAssertEqual(reopened.contextualActions.map(\.title), ["Jump to Live"])

        playback.player.replaceCurrentItem(with: nil)
        playback.refreshMenu()
        XCTAssertTrue(reopened.contextualActions.isEmpty)
    }
}

/// The corner window pauses under the screen saver, and what happens when the app comes back.
@MainActor
final class TVLiveScreenSaverTests: XCTestCase {
    private var now: TVLiveNow { .shared }

    /// A channel in the corner window. With no server connection nothing is tuned, so the player
    /// just has no item; playing it still puts it into the playing state.
    private func playInCorner() throws -> AVPlayer {
        let json = try JSONSerialization.data(withJSONObject: ["id": "test-1", "vcn": "2.1", "title": "Test"])
        now.watch(try JSONDecoder().decode(LiveChannel.self, from: json), session: TVSession())
        now.isFullScreen = false
        let player = try XCTUnwrap(now.player)
        player.play()
        return player
    }

    private func post(_ name: Notification.Name) {
        NotificationCenter.default.post(name: name, object: nil)
        RunLoop.main.run(until: Date().addingTimeInterval(0.1))
    }

    override func tearDown() async throws { now.stop() }

    func testScreenSaverPausesTheCornerWindowAndAQuickReturnResumes() throws {
        let player = try playInCorner()
        XCTAssertNotEqual(player.timeControlStatus, .paused)
        post(UIApplication.willResignActiveNotification)
        XCTAssertEqual(player.timeControlStatus, .paused, "the screen saver pauses the corner window")
        post(UIApplication.didBecomeActiveNotification)
        XCTAssertNotEqual(player.timeControlStatus, .paused, "a quick look away picks up again")
        XCTAssertNotNil(now.channel)
    }

    func testControlCenterPreservesAViewerPauseInTheCornerWindow() throws {
        let player = try playInCorner()
        player.pause()
        let start = Date()
        now.appWillResignActive(at: start)
        now.appDidEnterBackground(at: start)
        now.appWillEnterForeground(at: start.addingTimeInterval(4))
        now.appDidBecomeActive(at: start.addingTimeInterval(4))
        XCTAssertEqual(player.timeControlStatus, .paused)
        XCTAssertNotNil(now.channel)
    }

    func testALongScreenSaverClosesTheChannel() throws {
        _ = try playInCorner()
        let start = Date()
        now.appWillResignActive(at: start)
        now.appDidBecomeActive(at: start.addingTimeInterval(20))
        XCTAssertNil(now.channel, "after longer the channel closes and the guide shows")
        XCTAssertNil(now.player)
    }

    func testHomeScreenPausesFullScreenAndAQuickReturnResumes() throws {
        let player = try playInCorner()
        now.isFullScreen = true
        let start = Date()
        now.appDidEnterBackground(at: start)
        XCTAssertEqual(player.timeControlStatus, .paused, "no sound at the Home Screen")
        now.appWillEnterForeground(at: start.addingTimeInterval(5))
        now.appDidBecomeActive(at: start.addingTimeInterval(5))
        XCTAssertNotEqual(player.timeControlStatus, .paused, "a quick look away picks up again")
        XCTAssertNotNil(now.channel)
    }

    func testALongTimeAtTheHomeScreenClosesTheChannel() throws {
        _ = try playInCorner()
        now.isFullScreen = true
        let start = Date()
        now.appDidEnterBackground(at: start)
        now.appWillEnterForeground(at: start.addingTimeInterval(20))
        XCTAssertNil(now.channel)
    }

    func testAChannelTheViewerPausedStaysPausedAfterAQuickReturn() throws {
        let player = try playInCorner()
        now.isFullScreen = true
        player.pause()
        let start = Date()
        now.appDidEnterBackground(at: start)
        now.appWillEnterForeground(at: start.addingTimeInterval(5))
        now.appDidBecomeActive(at: start.addingTimeInterval(5))
        XCTAssertEqual(player.timeControlStatus, .paused)
        XCTAssertNotNil(now.channel)
    }

    func testFullScreenKeepsPlaying() throws {
        let player = try playInCorner()
        now.isFullScreen = true
        post(UIApplication.willResignActiveNotification)
        XCTAssertNotEqual(player.timeControlStatus, .paused, "full screen keeps the TV awake, so it isn't paused")
        post(UIApplication.didBecomeActiveNotification)
        XCTAssertNotNil(now.channel)
    }
}

/// The screen saver stays off while any player is playing, and comes back once all have stopped.
@MainActor
final class TVKeepAwakeTests: XCTestCase {
    func testAwakeWhileAnyPlayerPlays() {
        let live = NSObject(), movie = NSObject()
        TVKeepAwake.hold(true, by: live)
        TVKeepAwake.hold(true, by: movie)
        XCTAssertTrue(UIApplication.shared.isIdleTimerDisabled)
        TVKeepAwake.hold(false, by: movie)
        XCTAssertTrue(UIApplication.shared.isIdleTimerDisabled, "the live channel still plays")
        TVKeepAwake.hold(false, by: live)
        XCTAssertFalse(UIApplication.shared.isIdleTimerDisabled)
        XCTAssertFalse(TVKeepAwake.isHeld)
    }

    func testFollowsAnAVPlayer() {
        final class Owner: Sendable {}
        let owner = Owner(), player = AVPlayer()
        let observation = TVKeepAwake.follow(player, owner: owner)
        let settled = expectation(description: "observed")
        DispatchQueue.main.async { settled.fulfill() }
        wait(for: [settled], timeout: 1)
        XCTAssertFalse(TVKeepAwake.isHeld, "a paused player doesn't keep the TV awake")
        observation.invalidate()
        TVKeepAwake.hold(false, by: owner)
    }
}


final class TVHomePinStoreTests: XCTestCase {
    @MainActor func testPinsAndTopShelfOptInStayWithTheProfileAndServer() {
        let name = "TVHomePinStoreTests.\(UUID())"
        let defaults = UserDefaults(suiteName: name)!
        defer { defaults.removePersistentDomain(forName: name) }
        let profile = TVHomePinStore.scope(server: "server-A", user: "profile-A")
        let otherUser = TVHomePinStore.scope(server: "server-A", user: "profile-B")
        let otherServer = TVHomePinStore.scope(server: "server-B", user: "profile-A")
        let store = TVHomePinStore(defaults: defaults)
        let library = TVHomePin(kind: .library, key: "1", title: "Movies")
        let playlist = TVHomePin(kind: .playlist, key: "1", title: "Weekend Mix")
        store.toggle(library, for: profile)
        store.toggle(playlist, for: profile)
        XCTAssertFalse(store.settings(for: profile).showsInTopShelf)
        store.setTopShelf(true, for: profile)

        let restored = TVHomePinStore(defaults: defaults)
        XCTAssertEqual(restored.settings(for: profile).pins, [library, playlist])
        XCTAssertTrue(restored.settings(for: profile).showsInTopShelf)
        for scope in [otherUser, otherServer] {
            XCTAssertTrue(restored.settings(for: scope).pins.isEmpty)
            XCTAssertFalse(restored.settings(for: scope).showsInTopShelf)
        }
        restored.toggle(library, for: profile)
        XCTAssertEqual(TVHomePinStore(defaults: defaults).settings(for: profile).pins, [playlist])
    }

    func testPinnedTopShelfLinksKeepTheTargetServerAndProfile() throws {
        for kind in TopShelfSnapshot.PinKind.allCases {
            let pin = TopShelfSnapshot.Pin(kind: kind, key: "key/12?value=3&name=é", title: "Pin")
            let url = TopShelfSnapshot.pinLink(pin, server: "server", user: "profile")
            let link = try XCTUnwrap(TopShelfSnapshot.tvLink(url))
            XCTAssertEqual(link.kind, kind)
            XCTAssertEqual(link.key, pin.key)
            XCTAssertEqual(link.server, "server")
            XCTAssertEqual(link.user, "profile")
            XCTAssertNil(TopShelfSnapshot.parse(url))
        }
        XCTAssertNil(TopShelfSnapshot.tvLink(URL(string: "lotsofmedia://pin?kind=channel&key=2")!))
        XCTAssertNil(TopShelfSnapshot.tvLink(URL(string: "lotsofmedia://pin?kind=unknown&key=2&server=1")!))
    }

    func testSnapshotWithoutPinsStillDecodes() throws {
        let data = Data(#"{"items":[],"serverID":"server","posterArt":true}"#.utf8)
        let snapshot = try JSONDecoder().decode(TopShelfSnapshot.self, from: data)
        XCTAssertTrue(snapshot.items.isEmpty)
        XCTAssertNil(snapshot.pins)
    }
}


final class TVWeatherTests: XCTestCase {
    func testStationObservationConvertsCelsiusAndExpires() throws {
        let data = Data(#"{"temperature":{"unitCode":"wmoUnit:degC","value":20},"textDescription":"Clear","timestamp":"2026-11-29T23:15:00+00:00"}"#.utf8)
        let decoder = JSONDecoder()
        decoder.dateDecodingStrategy = .iso8601
        let reading = try decoder.decode(NWSWeatherClient.Observation.self, from: data)
        let current = try XCTUnwrap(reading.conditions(at: reading.timestamp.addingTimeInterval(600), daylight: false))
        XCTAssertEqual(current.degrees, "68°F")
        XCTAssertFalse(current.isDaytime)
        XCTAssertFalse(current.isForecast)
        XCTAssertNil(reading.conditions(at: reading.timestamp.addingTimeInterval(7200), daylight: false))
        XCTAssertNil(reading.conditions(at: reading.timestamp.addingTimeInterval(-301), daylight: true))
    }

    func testMissingAndUnknownStationTemperaturesAreNotZero() throws {
        let decoder = JSONDecoder()
        for raw in [
            #"{"unitCode":"wmoUnit:degC","value":null}"#,
            #"{"unitCode":"wmoUnit:K","value":285}"#
        ] {
            let value = try decoder.decode(NWSWeatherClient.Observation.Temperature.self, from: Data(raw.utf8))
            XCTAssertNil(value.fahrenheit)
        }
    }

    @MainActor func testWeatherStartsOffAndRemovingCityClearsSavedPreference() throws {
        let name = "TVWeatherTests.\(UUID())"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: name))
        defer { defaults.removePersistentDomain(forName: name) }
        let weather = TVWeatherStore(defaults: defaults)
        XCTAssertNil(weather.place)
        let place = TVWeatherPlace(name: "Topeka, KS", latitude: 39.049, longitude: -95.679)
        XCTAssertEqual(place.latitude, 39.05, accuracy: 0.0001)
        XCTAssertEqual(place.longitude, -95.68, accuracy: 0.0001)
        weather.select(place)
        XCTAssertEqual(TVWeatherStore(defaults: defaults).place, place)
        weather.select(nil)
        XCTAssertNil(TVWeatherStore(defaults: defaults).place)
    }
}


final class TVVLCChapterAndSubtitleTests: XCTestCase {
    func testScrubSelectsTheChapterAtItsBoundaryAndUsesItsArtworkUntilTheNextChapter() throws {
        let first = PlexChapter(title: "Opening", startTimeOffset: 0, endTimeOffset: 3_000)
        let second = PlexChapter(title: "Finale", startTimeOffset: 5_000, endTimeOffset: nil)
        func target(_ ms: Int, _ indexed: Bool = true) -> TVVLCPreviewTarget? {
            TVVLCPreviewTarget(positionMs: ms, chapters: [first, second], durationMs: 25_000, hasIndex: indexed)
        }
        XCTAssertEqual(target(0)?.frameMs, 1_500)
        XCTAssertEqual(target(0), target(2_999))
        XCTAssertNil(target(3_000)?.chapter)
        XCTAssertNil(target(4_000, false))
        XCTAssertEqual(target(5_000)?.chapter, second)
        XCTAssertEqual(target(25_000)?.chapter, second)
        XCTAssertEqual(target(24_000)?.frameMs, 10_000)
    }

    func testUnchapteredMovieUsesAvailableTimelinePreviews() {
        XCTAssertEqual(TVVLCPreviewTarget(positionMs: 17_888, chapters: [], durationMs: 60_000, hasIndex: true)?.frameMs, 15_000)
        XCTAssertNil(TVVLCPreviewTarget(positionMs: 17_888, chapters: [], durationMs: 60_000, hasIndex: false))
    }

    func testOnlyTheRequestedSidecarIsEnforcedEvenWithSeveralAlternatives() throws {
        let item = try meta(["ratingKey": "m", "type": "movie", "title": "Film", "Media": [["id": 1, "Part": [["id": 1, "Stream": [
            ["id": 9, "streamType": 3, "key": "/first.srt"], ["id": 10, "streamType": 3],
            ["id": 11, "streamType": 3, "key": "/second.srt"], ["id": 12, "streamType": 3, "key": "/third.srt"],
        ]]]]]])
        let streams = try XCTUnwrap(item.primaryPart).subtitleStreams
        let selected = TVVLCSubtitlePlan(streams: streams, selectedID: 11, burnedID: nil)
        XCTAssertEqual(selected.sidecars.filter(selected.selectsSidecar).map(\.key), ["/second.srt"])
        XCTAssertEqual(selected.orderedStreams.map(\.id), [10, 9, 11, 12])
        XCTAssertNil(selected.selectedEmbeddedIndex)
        XCTAssertEqual(TVVLCSubtitlePlan(streams: streams, selectedID: 10, burnedID: nil).selectedEmbeddedIndex, 0)
        let burned = TVVLCSubtitlePlan(streams: streams, selectedID: 11, burnedID: 11)
        XCTAssertEqual(burned.sidecars.map(\.id), [9, 12])
        XCTAssertNil(burned.selectedSidecarID)
        XCTAssertNil(TVVLCSubtitlePlan(streams: streams, selectedID: nil, burnedID: nil).selectedSidecarID)
    }
}

final class TVReviewRegressionTests: XCTestCase {
    func testPreviewDoesNotCutOffAnUnmarkedEpisode() throws {
        let item = try meta(["ratingKey": "1", "type": "episode", "title": "No credits", "duration": 120_000])
        XCTAssertEqual(TVUpNext.trigger(for: item, durationMs: 120_000), 90_000)
        for mode in TVAutoplay.allCases {
            XCTAssertFalse(mode.allowsEarlyAdvance(item, time: 100_000, duration: 120_000))
            XCTAssertFalse(mode.allowsEarlyAdvance(item, time: 119_999, duration: 120_000))
        }
    }

    func testOnlyVerifiedFinalCreditsAllowAnEarlyCountdown() throws {
        let episode = try meta(["ratingKey": "2", "type": "episode", "title": "Credits", "Marker": [
            ["type": "credits", "startTimeOffset": 80_000, "endTimeOffset": 95_000, "final": false],
            ["type": "credits", "startTimeOffset": 100_000, "endTimeOffset": 120_000, "final": true]
        ]])
        XCTAssertFalse(TVAutoplay.credits.allowsEarlyAdvance(episode, time: 91_000, duration: 120_000))
        XCTAssertTrue(TVAutoplay.credits.allowsEarlyAdvance(episode, time: 102_000, duration: 120_000))
        XCTAssertFalse(TVAutoplay.end.allowsEarlyAdvance(episode, time: 102_000, duration: 120_000))
        XCTAssertFalse(TVAutoplay.off.allowsEarlyAdvance(episode, time: 102_000, duration: 120_000))
    }

    func testAutoplayIsProfileScoped() throws {
        let suite = "autoplay-test-" + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        TVAutoplay.off.save(scope: "one", defaults: defaults)
        TVAutoplay.end.save(scope: "two", defaults: defaults)
        XCTAssertEqual(TVAutoplay.mode(scope: "one", defaults: defaults), .off)
        XCTAssertEqual(TVAutoplay.mode(scope: "two", defaults: defaults), .end)
        XCTAssertEqual(TVAutoplay.mode(scope: "new", defaults: defaults), .credits)
    }

    func testConvertedMP4MustRequestEmbeddedCaptions() throws {
        for codec in ["mov_text", "tx3g"] {
            let item = try meta(["ratingKey": "m", "type": "movie", "title": "Film", "Media": [["id": 1, "Part": [["id": 1, "Stream": [
                ["id": 9, "streamType": 3, "selected": true, "codec": codec]
            ]]]]]])
            XCTAssertNil(TVPlaybackReporting.burnSubtitleID(for: item))
            XCTAssertEqual(TVPlaybackReporting.burnSubtitleID(for: item, converting: true), 9)
        }
    }

    @MainActor func testMixedQueueRechecksEveryItem() throws {
        func movie(_ count: Int) throws -> PlexMetadata {
            try meta(["ratingKey": "\(count)", "type": "movie", "title": "Movie", "Media": [
                ["id": count, "container": "mkv", "videoCodec": "h264",
                 "Part": (1...count).map { ["id": $0, "key": "/part/\($0)"] }]
            ]])
        }
        let oldChoice = BuiltInPlayer.isEnabled
        let oldQuality = TVVideoQuality.fixed
        defer { BuiltInPlayer.isEnabled = oldChoice; TVVideoQuality.fixed = oldQuality }
        TVVideoQuality.fixed = nil
        BuiltInPlayer.isEnabled = true
        let request = TVPlayRequest(queue: try [movie(1), movie(2)], start: 0)
        XCTAssertTrue(TVPlayerView.useVLC(request.queue[0], relay: false))
        XCTAssertFalse(TVPlayerView.useVLC(request.queue[1], relay: false))
        XCTAssertFalse(TVPlayerView.useVLC(request.queue[0], relay: true))
    }
}

/// Keep the transport exception scoped and simulate Plex without contacting a NAS.
final class TVPlexAddressTests: XCTestCase {
    private final class PlexStub: URLProtocol, @unchecked Sendable {
        override class func canInit(with request: URLRequest) -> Bool { true }
        override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
        override func startLoading() {
            let url = request.url!
            let token = request.value(forHTTPHeaderField: "X-Plex-Token")
            let known = url.host == "100.80.0.2"
            var status = 200
            var body = ""
            if url.path == "/identity" {
                XCTAssertNil(token)
                body = known ? #"{"MediaContainer":{"machineIdentifier":"NAS"}}"# :
                    #"{"MediaContainer":{"machineIdentifier":"other"}}"#
            } else {
                XCTAssertEqual(url.path, "/library/sections")
                if known {
                    XCTAssertEqual(token, "scope")
                    body = #"{"MediaContainer":{"Directory":[{"key":"1","title":"Films","type":"movie"}]}}"#
                } else {
                    XCTAssertNil(token)
                    status = 401
                }
            }
            let response = HTTPURLResponse(url: url, statusCode: status, httpVersion: "HTTP/1.1", headerFields: nil)!
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            client?.urlProtocol(self, didLoad: Data(body.utf8))
            client?.urlProtocolDidFinishLoading(self)
        }
        override func stopLoading() {}
    }

    private func stubSession() -> URLSession {
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [PlexStub.self]
        return URLSession(configuration: config)
    }

    func testTVHostAllowsOnlyTheSharedAddressRangeAsAnHTTPException() throws {
        let ats = try XCTUnwrap(Bundle.main.object(forInfoDictionaryKey: "NSAppTransportSecurity") as? [String: Any])
        let exceptions = try XCTUnwrap(ats["NSExceptionDomains"] as? [String: [String: Any]])
        XCTAssertEqual(Set(exceptions.keys), ["100.64.0.0/10"])
        XCTAssertEqual(exceptions["100.64.0.0/10"]?["NSExceptionAllowsInsecureHTTPLoads"] as? Bool, true)
        XCTAssertNotEqual(ats["NSAllowsArbitraryLoads"] as? Bool, true)
        XCTAssertEqual(ats["NSAllowsLocalNetworking"] as? Bool, true)
        XCTAssertEqual(ats["NSAllowsArbitraryLoadsForMedia"] as? Bool, true)
    }

    func testNumericAddressesAndExplicitHTTPS() throws {
        for host in ["100.64.0.0", "100.80.0.2", "100.127.255.255"] {
            let url = try TVPlexRoute.baseURL("  \(host)  ")
            XCTAssertEqual(url.absoluteString, "http://\(host):32400")
            XCTAssertTrue(TVPlexRoute.isTailscaleIP(url))
        }
        for host in ["100.63.255.255", "100.128.0.0", "100.80.0.2.invalid", "server.local", "192.168.1.23"] {
            XCTAssertFalse(TVPlexRoute.isTailscaleIP(try TVPlexRoute.baseURL(host)))
        }
        XCTAssertEqual(try TVPlexRoute.baseURL("https://100.80.0.2:443/").absoluteString, "https://100.80.0.2:443")
        XCTAssertEqual(try TVPlexRoute.baseURL("http://100.80.0.2:32400/web").absoluteString, "http://100.80.0.2:32400")
        XCTAssertThrowsError(try TVPlexRoute.baseURL("http://user@100.80.0.2"))
        XCTAssertThrowsError(try TVPlexRoute.baseURL("100.80.0.2:32000?token=x"))
    }

    func testManualPlexAddressSurvivesRefreshWithoutReplacingServerCredentials() async throws {
        let session = stubSession()
        defer { session.invalidateAndCancel() }
        let lan = PlexConnection(uri: "https://nas.local:32400", local: true, relay: false)
        let prior = PlexServer(name: "Home", clientIdentifier: "NAS", accessToken: "scope",
                               owned: true, connections: [lan], isManual: false)
        let route = try await TVPlexRoute.verify(address: "100.80.0.2", explicitToken: "", accountToken: "account",
                                                 servers: [prior], session: session)
        XCTAssertEqual(route.api.baseURL.absoluteString, "http://100.80.0.2:32400")
        XCTAssertEqual(route.api.token, "scope")
        XCTAssertEqual(route.sections.map(\.title), ["Films"])
        let saved = try JSONDecoder().decode(PlexServer.self, from: JSONEncoder().encode(route.server))
        let directory = ServerDirectory(inMemoryServers: [saved])
        var refresh = prior
        refresh.accessToken = "new-scope"
        directory.setDiscovered([refresh])
        directory.setDiscovered([refresh])
        let refreshed = try XCTUnwrap(directory.server(id: "NAS"))
        XCTAssertEqual(refreshed.connections.map(\.uri), [route.api.baseURL.absoluteString, lan.uri])
        XCTAssertEqual(refreshed.connections.first?.addedByUser, true)
        XCTAssertEqual(refreshed.accessToken, "new-scope")
        directory.replaceSessionServers([prior])
        XCTAssertEqual(directory.server(id: "NAS")?.connections, [lan])
    }

    func testUnknownSharedAddressNeverGetsAccountToken() async throws {
        let session = stubSession()
        defer { session.invalidateAndCancel() }
        do {
            _ = try await TVPlexRoute.verify(address: "100.80.0.3", explicitToken: nil, accountToken: "account",
                                             servers: [], session: session)
            XCTFail("Rejected Plex credentials should not create a server")
        } catch PlexError.unsupported(let help) {
            XCTAssertTrue(help.contains("refresh"))
        }
    }
}
