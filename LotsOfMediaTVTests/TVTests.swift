import XCTest
import AVFoundation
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
        let owner = NSObject(), player = AVPlayer()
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
