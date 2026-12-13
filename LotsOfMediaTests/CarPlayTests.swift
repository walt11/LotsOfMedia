import AVFoundation
import CarPlay
import XCTest
import Intents
import MediaPlayer
@testable import LotsOfMedia

/// CarPlay and Siri run without the phone UI, so they find the server on their own.
final class CarPlayTests: XCTestCase {
    private func server(_ id: String, owned: Bool) -> PlexServer {
        PlexServer(name: id, clientIdentifier: id, accessToken: "t", owned: owned, connections: [], isManual: false)
    }

    private func item(_ json: String) throws -> PlexMetadata {
        try JSONDecoder().decode(PlexMetadata.self, from: Data(json.utf8))
    }
    private func track(_ key: String, _ title: String = "Song", artist: String? = nil) throws -> PlexMetadata {
        try item(#"{"ratingKey":"\#(key)","type":"track","title":"\#(title)"\#(artist.map { #","grandparentTitle":"\#($0)""# } ?? "")}"#)
    }

    @MainActor func testRapidNextKeepsThePreparedItemAndLoadsTheFinalSelection() async throws {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: folder) }
        let format = try XCTUnwrap(AVAudioFormat(standardFormatWithSampleRate: 8_000, channels: 1))
        let buffer = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 64_000))
        buffer.frameLength = buffer.frameCapacity
        let samples = try XCTUnwrap(buffer.floatChannelData?[0])
        for sample in 0..<Int(buffer.frameLength) { samples[sample] = 0 }
        do {
            let out = try AVAudioFile(forWriting: folder.appendingPathComponent("fixture.wav"), settings: format.settings)
            try out.write(from: buffer)
        }
        let serverID = UUID().uuidString
        ServerDirectory.shared.upsert(PlexServer(name: "Music Test", clientIdentifier: serverID,
                                               accessToken: nil, owned: false,
                                               connections: [.init(uri: folder.absoluteString, local: true, relay: false)],
                                               isManual: true))
        let prefs = MediaPreferences.shared
        let previous = (prefs.musicBitrate, prefs.musicFadeSeconds, prefs.musicCrossfadeSeconds)
        prefs.musicBitrate = 0
        prefs.musicFadeSeconds = 0
        prefs.musicCrossfadeSeconds = 0
        let audio = AudioPlayer.shared
        let player = try XCTUnwrap(audio.playbackPlayer as? AVQueuePlayer)
        defer {
            audio.stop()
            ServerDirectory.shared.remove(id: serverID)
            (prefs.musicBitrate, prefs.musicFadeSeconds, prefs.musicCrossfadeSeconds) = previous
        }
        let tracks = try (0..<4).map { number in
            try item(#"""
            {"ratingKey":"\#(number)","type":"track","title":"Track \#(number)","duration":8000,
             "Media":[{"id":1,"container":"wav","audioCodec":"pcm","Part":[{"id":1,"key":"/fixture.wav",
             "Stream":[{"id":1,"streamType":2,"gain":0}]}]}]}
            """#)
        }
        audio.play(tracks, serverID: serverID)
        for _ in 0..<60 where player.items().count < 2 { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertEqual(player.items().count, 2)
        let prepared = try XCTUnwrap(player.items().last)
        audio.next()
        XCTAssertTrue(player.currentItem === prepared, "Next should reuse the existing player item")
        audio.next()
        audio.next()
        XCTAssertEqual(audio.current?.track.ratingKey, "3")
        for _ in 0..<60 where player.timeControlStatus != .playing { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertEqual(player.timeControlStatus, .playing)
        XCTAssertEqual(audio.current?.track.ratingKey, "3")

        audio.skip(to: 0, startAt: 3.5)
        for _ in 0..<60 where player.timeControlStatus != .playing { try await Task.sleep(for: .milliseconds(50)) }
        XCTAssertEqual(player.timeControlStatus, .playing)
        XCTAssertGreaterThanOrEqual(player.currentTime().seconds, 3.4, "A resumed stream should start at the saved position")
        audio.playNext(tracks[3], serverID: serverID, localFilesOnly: true)
        XCTAssertEqual(audio.upcoming.first?.track.ratingKey, "3")
        XCTAssertEqual(audio.upcoming.first?.localFilesOnly, true)
        XCTAssertEqual(audio.current?.localFilesOnly, false)
    }

    func testUsesSavedServerOrTheSameDefaultAsThePhone() {
        let servers = [server("shared", owned: false), server("mine", owned: true)]
        XCTAssertEqual(StandaloneServer.serverID(selected: "shared", servers: servers), "shared")
        // Never chosen by hand: the owned server, as the phone picks on launch.
        XCTAssertEqual(StandaloneServer.serverID(selected: nil, servers: servers), "mine")
        // A saved server that's gone falls back too.
        XCTAssertEqual(StandaloneServer.serverID(selected: "removed", servers: servers), "mine")
        XCTAssertNil(StandaloneServer.serverID(selected: nil, servers: []))
    }

    @MainActor func testServerChoiceIsSavedForCarPlay() {
        let key = "selectedServerID"
        let saved = UserDefaults.standard.string(forKey: key)
        defer { UserDefaults.standard.set(saved, forKey: key) }
        let app = AppState()
        app.select(serverID: "abc")
        XCTAssertEqual(UserDefaults.standard.string(forKey: key), "abc")
    }

    // MARK: A–Z

    func testLettersUseTheSortTitle() throws {
        let items = try [
            item(#"{"ratingKey":"1","type":"track","title":"2 Step"}"#),
            item(#"{"ratingKey":"2","type":"track","title":"(Amazing Love) You Are My King","titleSort":"Amazing Love You Are My King"}"#),
            item(#"{"ratingKey":"3","type":"track","title":"Alive Again"}"#),
            item(#"{"ratingKey":"4","type":"track","title":"The Climb","titleSort":"Climb"}"#),
            item(#"{"ratingKey":"5","type":"track","title":"Éternal"}"#),
        ]
        let groups = CarPlayAlphabet.groups(items)
        XCTAssertEqual(groups.map(\.letter), ["#", "A", "C", "E"])
        XCTAssertEqual(groups[1].items.map(\.ratingKey), ["2", "3"])
        XCTAssertEqual(groups[2].items.map(\.ratingKey), ["4"])
    }

    func testLetterIndexIncludesEveryItemBeyondTheOld5000Limit() throws {
        let data = Data(#"{"MediaContainer":{"Directory":[{"title":"A","size":7000},{"title":"B","size":"12"}]}}"#.utf8)
        let groups = try XCTUnwrap(CarPlayAlphabet.ranges(data, total: 7012))
        XCTAssertEqual(groups.map(\.range), [0..<7000, 7000..<7012])
        XCTAssertNil(CarPlayAlphabet.ranges(data, total: 7112), "A stale letter index falls back to complete sorted pages")
    }

    func testCappedPageWithoutTotalProbesForTheFollowingSong() async {
        let more = await CarPlayAlphabet.hasMore(start: 5_000, displayed: 12, received: 12, total: nil, upperBound: .max) { true }
        XCTAssertTrue(more)
        let done = await CarPlayAlphabet.hasMore(start: 5_000, displayed: 12, received: 12, total: nil, upperBound: .max) { false }
        XCTAssertFalse(done)
        let atLetterBoundary = await CarPlayAlphabet.hasMore(start: 5_000, displayed: 12, received: 12, total: 7_000, upperBound: 5_012) {
            XCTFail("The next letter must remain a separate list")
            return true
        }
        XCTAssertFalse(atLetterBoundary)
    }

    // MARK: Radio

    func testRadioStartsWithTheSeedAndNeverRepeats() throws {
        let seed = try track("1")
        let similar = [try track("2"), try track("1"), try track("2"), try track("3"), try item(#"{"ratingKey":"9","type":"album","title":"A"}"#)]
        XCTAssertEqual(MusicRadio.assemble(seed: seed, similar: similar).map(\.ratingKey), ["1", "2", "3"])
        let many = try (2...200).map { try track("\($0)") }
        XCTAssertEqual(MusicRadio.assemble(seed: seed, similar: many).count, MusicRadio.length)
    }

    func testRadioMixesInTheArtistEveryThirdSong() throws {
        let artist = try (1...3).map { try track("a\($0)") }
        let others = try (1...6).map { try track("o\($0)") }
        XCTAssertEqual(MusicRadio.interleave(artist, others).map(\.ratingKey),
                       ["o1", "o2", "a1", "o3", "o4", "a2", "o5", "o6", "a3"])
    }

    func testGenreFilterDecodes() throws {
        let album = try item(#"{"ratingKey":"5","type":"album","title":"A","Genre":[{"tag":"Rock","filter":"genre=27"}]}"#)
        XCTAssertEqual(album.genres.first?.filter, "genre=27")
    }

    // MARK: Siri

    func testSiriPicksTheBestMatch() throws {
        let playlist = try item(#"{"ratingKey":"p","type":"playlist","title":"Road Trip","playlistType":"audio"}"#)
        let album = try item(#"{"ratingKey":"al","type":"album","title":"Road Trip Songs","parentTitle":"Band"}"#)
        let song = try track("s", "Road Trip", artist: "Someone")
        let other = try track("o", "Holiday Road", artist: "Lindsey")
        let all = [album, song, playlist, other]

        // Exact titles beat partial ones; with no kind given, a playlist wins the tie.
        XCTAssertEqual(SiriMedia.best(for: "road trip", artist: nil, wanted: nil, in: all)?.ratingKey, "p")
        // "Play the song Road Trip"
        XCTAssertEqual(SiriMedia.best(for: "Road Trip", artist: nil, wanted: .track, in: all)?.ratingKey, "s")
        // Ignores case, accents and punctuation.
        XCTAssertEqual(SiriMedia.best(for: "ROAD-TRÍP!", artist: nil, wanted: .playlist, in: all)?.ratingKey, "p")
        XCTAssertNil(SiriMedia.best(for: "Jazz Classics", artist: nil, wanted: nil, in: all))
    }

    func testSiriArtistNarrowsSongs() throws {
        let a = try track("a", "Home", artist: "Phillip Phillips")
        let b = try track("b", "Home", artist: "Michael Bublé")
        XCTAssertEqual(SiriMedia.best(for: "Home", artist: "Michael Buble", wanted: .track, in: [a, b])?.ratingKey, "b")
    }

    func testSiriKindFromTheRequest() {
        XCTAssertEqual(SiriMedia.kind(for: .playlist, search: nil), .playlist)
        XCTAssertEqual(SiriMedia.kind(for: .song, search: nil), .track)
        // "Play Holly Starr" arrives as an artist name only.
        let artistOnly = INMediaSearch(mediaType: .unknown, sortOrder: .unknown, mediaName: nil, artistName: "Holly Starr",
                                       albumName: nil, genreNames: nil, moodNames: nil, releaseDate: nil, reference: .unknown, mediaIdentifier: nil)
        XCTAssertEqual(SiriMedia.kind(for: .unknown, search: artistOnly), .artist)
        XCTAssertNil(SiriMedia.kind(for: .unknown, search: nil))
    }
}

/// CarPlay Home's album tiles and playlist details.
final class CarPlayHomeTests: XCTestCase {
    private func meta(_ j: [String: Any]) throws -> PlexMetadata {
        let data = try JSONSerialization.data(withJSONObject: ["MediaContainer": ["Metadata": [j]]])
        return try XCTUnwrap(PlexServerAPI.decodeContainer(data).metadata.first)
    }

    @MainActor func testRecentlyPlayedAlbumsAreUniqueAndInOrder() throws {
        let songs = try [
            meta(["ratingKey": "1", "type": "track", "title": "A", "parentRatingKey": "10", "parentTitle": "First Album", "grandparentTitle": "Band", "parentThumb": "/a.jpg"]),
            meta(["ratingKey": "2", "type": "track", "title": "B", "parentRatingKey": "20", "parentTitle": "Second Album"]),
            meta(["ratingKey": "3", "type": "track", "title": "C", "parentRatingKey": "10", "parentTitle": "First Album"]),
        ]
        let albums = CarPlayController.albums(of: songs)
        XCTAssertEqual(albums.map(\.ratingKey), ["10", "20"])
        XCTAssertEqual(albums.first?.title, "First Album")
        XCTAssertEqual(albums.first?.parentTitle, "Band")
        XCTAssertEqual(albums.first?.thumb, "/a.jpg")
        XCTAssertEqual(albums.first?.kind, .album)
    }

    @MainActor func testPlaylistDetailShowsCountAndLength() throws {
        XCTAssertEqual(CarPlayController.playlistDetail(try meta(["ratingKey": "p", "type": "playlist", "title": "Road Trip", "leafCount": 24, "duration": 5_520_000])),
                       "24 songs · 1 hr 32 min")
        XCTAssertEqual(CarPlayController.playlistDetail(try meta(["ratingKey": "p", "type": "playlist", "title": "One", "leafCount": 1, "duration": 200_000])),
                       "1 song · 3 min")
        XCTAssertNil(CarPlayController.playlistDetail(try meta(["ratingKey": "p", "type": "playlist", "title": "Empty"])))
    }
}

/// "Play HR2 in LotsOfMedia": however Siri spells what it heard.
final class SiriSpokenNameTests: XCTestCase {
    private func playlist(_ key: String, _ title: String) throws -> PlexMetadata {
        let data = try JSONSerialization.data(withJSONObject: ["MediaContainer": ["Metadata": [["ratingKey": key, "type": "playlist", "title": title, "playlistType": "audio"]]]])
        return try XCTUnwrap(PlexServerAPI.decodeContainer(data).metadata.first)
    }

    @MainActor func testHR2MatchesHoweverItIsHeard() throws {
        let all = try [playlist("hr2", "HR2"), playlist("hr", "HR Mix"), playlist("other", "Road Trip 2")]
        for heard in ["HR2", "hr2", "HR 2", "H R 2", "H.R. 2", "HR two", "h r two"] {
            XCTAssertEqual(SiriMedia.best(for: heard, artist: nil, wanted: .playlist, in: all)?.ratingKey, "hr2", "Heard as “\(heard)”")
        }
    }

    func testCompactForm() {
        XCTAssertEqual(SiriMedia.compact("H.R. Two"), "hr2")
        XCTAssertEqual(SiriMedia.compact("Road Trip 2"), "roadtrip2")
    }
}

/// CarPlay Home tiles carry a name (and on iOS 26 a subtitle) under each picture.
final class CarPlayTileTests: XCTestCase {
    @MainActor func testTilesHaveTitles() {
        let image = CarPlayController.symbolTile("music.note")
        let row = CarPlayController.tileRow("Recently Added", tiles: [(image, "Album One", "Artist A"), (image, "Album Two", nil)])
        if #available(iOS 26.0, *) {
            let elements = row.elements.compactMap { $0 as? CPListImageRowItemRowElement }
            XCTAssertEqual(elements.map(\.title), ["Album One", "Album Two"])
            XCTAssertEqual(elements.first?.subtitle, "Artist A")
            CarPlayController.setTileImages([image, image], in: row)
            XCTAssertEqual((row.elements.first as? CPListImageRowItemRowElement)?.title, "Album One", "Loading artwork keeps the names")
        } else if #available(iOS 17.4, *) {
            XCTAssertEqual(row.imageTitles, ["Album One", "Album Two"])
        }
    }
}

/// Seeking from CarPlay's Now Playing: the shuffle button doesn't flash, and the song being
/// scrubbed keeps playing instead of the next one starting on top of it.
final class CarPlaySeekTests: XCTestCase {
    private final class Flag: @unchecked Sendable { var raised = false }

    private func songs(_ n: Int) throws -> [PlexMetadata] {
        let items = (1...n).map { ["ratingKey": "\($0)", "type": "track", "title": "Song \($0)", "duration": 240_000] as [String: Any] }
        let data = try JSONSerialization.data(withJSONObject: ["MediaContainer": ["Metadata": items]])
        return try PlexServerAPI.decodeContainer(data).metadata
    }

    // MARK: Shuffle

    @MainActor func testShuffleAndRepeatButtonsAreReusedOnEveryRedraw() {
        let buttons = CarPlayModeButtons()
        let first = buttons.all, again = buttons.all
        XCTAssertEqual(first.count, 2)
        XCTAssertTrue(first[0] is CPNowPlayingShuffleButton)
        XCTAssertTrue(first[1] is CPNowPlayingRepeatButton)
        // CarPlay re-draws a button it's handed anew, which is what made shuffle flash.
        XCTAssertTrue(first[0] === again[0], "Same shuffle button")
        XCTAssertTrue(first[1] === again[1], "Same repeat button")
    }

    @MainActor func testSeekingKeepsShuffleAndDoesNotRedrawTheButtons() throws {
        let player = AudioPlayer.shared
        defer { player.stop(); if player.shuffled { player.toggleShuffle() } }
        if player.shuffled { player.toggleShuffle() }
        player.play(try songs(6), serverID: "carplay-seek-no-network", shuffle: true)
        XCTAssertTrue(player.shuffled)
        let order = player.queue.map(\.id), song = player.current?.id

        let redrawn = Flag()
        withObservationTracking { _ = CarPlayController.buttonsKey(player) } onChange: { redrawn.raised = true }
        player.seek(to: 30)
        player.seek(to: 200)
        player.seek(to: 5)

        XCTAssertFalse(redrawn.raised, "Seeking doesn't re-draw the Now Playing buttons")
        XCTAssertTrue(player.shuffled)
        XCTAssertEqual(player.queue.map(\.id), order, "The shuffled order is untouched")
        XCTAssertEqual(player.current?.id, song)
        XCTAssertEqual(MPRemoteCommandCenter.shared().changeShuffleModeCommand.currentShuffleType, .items,
                       "CarPlay's shuffle button reads on throughout")
    }

    @MainActor func testPausingAndSeekingDoNotRedrawTheButtonsButASongChangeDoes() throws {
        let player = AudioPlayer.shared
        defer { player.stop() }
        if player.shuffled { player.toggleShuffle() }
        player.play(try songs(3), serverID: "carplay-seek-no-network")

        let redrawn = Flag()
        withObservationTracking { _ = CarPlayController.buttonsKey(player) } onChange: { redrawn.raised = true }
        player.pause()
        player.seek(to: 60)
        XCTAssertFalse(redrawn.raised, "Play state and position have their own observation")
        player.next()
        XCTAssertTrue(redrawn.raised, "A new song re-draws (the heart follows the song)")
    }

    // MARK: Playing after a seek

    @MainActor func testSeekBeforeTheSongLoadsStartsThereOnPlay() throws {
        let player = AudioPlayer.shared
        defer { player.stop() }
        if player.shuffled { player.toggleShuffle() }
        player.play(try songs(3), serverID: "carplay-seek-no-network", startAt: 1)
        player.seek(to: 42)
        XCTAssertEqual(player.currentTime, 42)
        player.resume()
        XCTAssertEqual(player.current?.track.ratingKey, "2", "Still the song that was scrubbed")
        XCTAssertEqual(player.currentTime, 42, "Playing starts from the seek, not the top")
    }

    func testCrossfadeIsSkippedWhenSeekingPastItsStart() {
        // A 4-minute song with a 6-second crossfade: the overlap starts at 3:54.
        XCTAssertEqual(AudioPlayer.crossfadeStart(length: 240, fadeSeconds: 6, playhead: 30), 234)
        XCTAssertEqual(AudioPlayer.crossfadeStart(length: 240, fadeSeconds: 6, playhead: 233.9), 234)
        // Scrubbed into the fade or beyond: no boundary, so the next song can't start early on
        // top of this one; the usual gapless change happens at the end instead.
        XCTAssertNil(AudioPlayer.crossfadeStart(length: 240, fadeSeconds: 6, playhead: 234))
        XCTAssertNil(AudioPlayer.crossfadeStart(length: 240, fadeSeconds: 6, playhead: 238))
        // The playhead isn't known yet (still seeking).
        XCTAssertNil(AudioPlayer.crossfadeStart(length: 240, fadeSeconds: 6, playhead: .nan))
    }

    func testCrossfadeNeedsItTurnedOnAndALongEnoughSong() {
        XCTAssertNil(AudioPlayer.crossfadeStart(length: 240, fadeSeconds: 0, playhead: 0))
        XCTAssertNil(AudioPlayer.crossfadeStart(length: 18, fadeSeconds: 6, playhead: 0), "Too short to overlap")
        XCTAssertNil(AudioPlayer.crossfadeStart(length: .nan, fadeSeconds: 6, playhead: 0), "Length not loaded yet")
        XCTAssertEqual(AudioPlayer.crossfadeStart(length: 19, fadeSeconds: 6, playhead: 0), 13)
    }

    func testBufferingAfterASeekStaysPlayingButHoldsTheScrubber() {
        XCTAssertTrue(AudioPlayer.countsAsPlaying(.waitingToPlayAtSpecifiedRate), "Play/pause doesn't flicker while buffering")
        XCTAssertEqual(AudioPlayer.nowPlayingRate(.waitingToPlayAtSpecifiedRate), 0, "The scrubber waits for sound")
        XCTAssertTrue(AudioPlayer.countsAsPlaying(.playing))
        XCTAssertEqual(AudioPlayer.nowPlayingRate(.playing), 1)
        XCTAssertFalse(AudioPlayer.countsAsPlaying(.paused))
        XCTAssertEqual(AudioPlayer.nowPlayingRate(.paused), 0)
    }
}


extension CarPlayTests {
    @MainActor func testQueuedSongCannotFollowAReplacedJellyfinAccount() throws {
        let id = JellyfinBridge.idPrefix + UUID().uuidString
        var server = PlexServer(name: "Fixture", clientIdentifier: id, accessToken: nil, owned: true,
                                connections: [.init(uri: "http://127.0.0.1:1", local: true, relay: false)], isManual: true)
        server.jellyfinUserID = "first"
        ServerDirectory.shared.upsert(server)
        defer { ServerDirectory.shared.remove(id: id) }
        let song = try track("1")
        let entry = AudioPlayer.Entry(track: song, serverID: id)
        XCTAssertTrue(entry.isCurrentOwner)
        XCTAssertNotNil(entry.authorizedAPI)

        server.jellyfinUserID = "second"
        ServerDirectory.shared.upsert(server)
        let current = AudioPlayer.Entry(track: song, serverID: id)
        XCTAssertTrue(current.isCurrentOwner)
        XCTAssertFalse(entry.isCurrentOwner)
        XCTAssertNil(entry.authorizedAPI)
        XCTAssertNotEqual(entry.scope, current.scope)
    }

    func testLongAudioStartsAtTheCheckpointUnlessFinishedOrExplicitlyResumed() throws {
        let midway = try item(#"{"ratingKey":"1","type":"track","title":"Chapter","duration":3600000,"viewOffset":300000}"#)
        let finished = try item(#"{"ratingKey":"1","type":"track","title":"Chapter","duration":3600000,"viewOffset":3598000}"#)
        XCTAssertEqual(AudioPlayer.resumeStart(midway), 300)
        XCTAssertEqual(AudioPlayer.resumeStart(midway, explicit: 125), 125)
        XCTAssertEqual(AudioPlayer.resumeStart(finished), 0)
    }

    @MainActor func testQueueEditingAndSleepSurviveAVideoEngineChange() throws {
        let requests = try (1...4).map { n in
            VideoPlayRequest(item: try item(#"{"ratingKey":"\#(n)","type":"movie","title":"Film"}"#),
                             serverID: "fixture", startMs: 0, localURL: nil, downloadID: nil)
        }
        let apple = VideoPlaybackController(request: requests[0], upNext: Array(requests.dropFirst()))
        let builtin = BuiltInPlaybackController(request: requests[0], upNext: Array(requests.dropFirst()))
        let players: [any VideoQueueing] = [apple, builtin]
        for video in players {
            video.moveUpcoming(from: IndexSet(integer: 0), to: 3)
            video.removeUpcoming(at: IndexSet(integer: 1))
            video.removeUpcoming(at: IndexSet(integer: 2)) // A stale UI selection.
            XCTAssertEqual(video.upNext.map(\.item.ratingKey), ["3", "2"])
        }
        let timer = PlaybackSleepTimer()
        defer { timer.cancel() }
        timer.set(minutes: 10, player: apple.sleepTarget)
        let original = try XCTUnwrap(timer.deadline)
        timer.restoreDeadline(timer.detachDeadline(from: apple.sleepTarget), to: builtin.sleepTarget)
        XCTAssertEqual(timer.deadline, original)
        XCTAssertFalse(timer.isSet(for: apple.sleepTarget))
        XCTAssertTrue(timer.isSet(for: builtin.sleepTarget))
        timer.finishItem(player: builtin.sleepTarget)
        XCTAssertFalse(timer.consumeEnd(for: apple.sleepTarget))
        XCTAssertTrue(timer.consumeEnd(for: builtin.sleepTarget))
        XCTAssertFalse(timer.isSet(for: builtin.sleepTarget))
    }
}
