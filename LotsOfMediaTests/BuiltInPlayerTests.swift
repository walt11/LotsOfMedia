import UIKit
import XCTest
@testable import LotsOfMedia

/// Which files go to the built-in (VLC) player, and which downloads still need the server to convert them.
final class BuiltInPlayerTests: XCTestCase {
    private var saved: Any?
    override func setUp() {
        saved = UserDefaults.standard.object(forKey: BuiltInPlayer.preferenceKey)
    }
    override func tearDown() {
        if let saved { UserDefaults.standard.set(saved, forKey: BuiltInPlayer.preferenceKey) }
        else { UserDefaults.standard.removeObject(forKey: BuiltInPlayer.preferenceKey) }
    }

    private func item(container: String, video: String = "h264", audio: String = "aac", parts: Int = 1, type: String = "movie") -> PlexMetadata {
        let media: [String: Any] = ["id": 1, "container": container, "videoCodec": video, "audioCodec": audio,
                                    "Part": (1...parts).map { ["id": $0, "key": "/p\($0)"] }]
        let json: [String: Any] = ["ratingKey": "1", "type": type, "title": "T", "Media": [media]]
        return try! JSONDecoder().decode(PlexMetadata.self, from: JSONSerialization.data(withJSONObject: json))
    }
    private func record(_ item: PlexMetadata) -> DownloadRecord { DownloadRecord(serverID: "s", metadata: item, quality: .original) }

    func testOnByDefault() {
        UserDefaults.standard.removeObject(forKey: BuiltInPlayer.preferenceKey)
        XCTAssertTrue(BuiltInPlayer.isEnabled)
    }

    func testOriginalsTheBuiltInPlayerHandlesAreNotConverted() {
        BuiltInPlayer.isEnabled = true
        let mkv = item(container: "mkv", video: "mpeg2video", audio: "dca")
        let media = mkv.primaryMedia!
        XCTAssertFalse(PlaybackDecider.canPlayNatively(media: media, kind: .movie))
        XCTAssertTrue(PlaybackDecider.canPlayOnDevice(media: media, kind: .movie))
        XCTAssertFalse(record(mkv).requiresConversion(media: media, kind: .movie, quality: .original))
        XCTAssertNil(PlaybackDecider.conversionReason(media: media, kind: .movie, quality: .original))
        XCTAssertNotNil(PlaybackDecider.builtInPlayerNote(media: media, kind: .movie))
        // A smaller copy is still made by the server.
        XCTAssertTrue(record(mkv).requiresConversion(media: media, kind: .movie, quality: .low))
    }

    func testTurningItOffConvertsAgain() {
        BuiltInPlayer.isEnabled = false
        let mkv = item(container: "mkv")
        let media = mkv.primaryMedia!
        XCTAssertFalse(PlaybackDecider.canPlayOnDevice(media: media, kind: .movie))
        XCTAssertTrue(record(mkv).requiresConversion(media: media, kind: .movie, quality: .original))
        XCTAssertNotNil(PlaybackDecider.conversionReason(media: media, kind: .movie, quality: .original))
        XCTAssertNil(PlaybackDecider.builtInPlayerNote(media: media, kind: .movie))
    }

    func testMultiPartFilesAndMusicStillConvert() {
        BuiltInPlayer.isEnabled = true
        let split = item(container: "avi", parts: 2)
        XCTAssertFalse(PlaybackDecider.canPlayOnDevice(media: split.primaryMedia!, kind: .movie))
        let ogg = item(container: "ogg", video: "", audio: "vorbis", type: "track")
        XCTAssertFalse(PlaybackDecider.canPlayOnDevice(media: ogg.primaryMedia!, kind: .track))
    }

    func testNativeFilesStayWithApplesPlayer() {
        BuiltInPlayer.isEnabled = true
        let mp4 = item(container: "mp4")
        XCTAssertTrue(PlaybackDecider.canPlayNatively(media: mp4.primaryMedia!, kind: .movie))
        XCTAssertNil(PlaybackDecider.builtInPlayerNote(media: mp4.primaryMedia!, kind: .movie))
    }

    @MainActor func testReleasingTheVideoScreenReleasesItsPlayer() throws {
        // Exercise the real presenter wiring without starting a stream in the test host.
        final class PresentationHost: UIViewController {
            var videoScreen: UIViewController?
            override func present(_ viewControllerToPresent: UIViewController, animated flag: Bool,
                                  completion: (() -> Void)? = nil) {
                videoScreen = viewControllerToPresent
            }
        }
        let host = PresentationHost()
        let request = VideoPlayRequest(item: item(container: "mp4"), serverID: "lifecycle-test",
                                       startMs: 0, localURL: nil, downloadID: nil)
        weak var reference: VideoPlaybackController?
        try autoreleasepool {
            let player = try XCTUnwrap(VideoPresenter.present(request, app: AppState(), from: host) as? VideoPlaybackController)
            reference = player
            XCTAssertTrue((host.videoScreen as? PlexPlayerViewController)?.playback === player)
            host.videoScreen = nil
        }
        XCTAssertNil(reference, "The queue handoff should release its player with the screen")
    }

    @MainActor func testDownloadedEpisodesUseTheSourceServersSeasonWhenAnotherLibraryIsSelected() async throws {
        let app = AppState(), source = UUID().uuidString, other = UUID().uuidString
        let savedSelection = app.selectedServerID, wasOffline = LibraryCache.isOffline
        let season = UUID().uuidString
        let key = LibraryCache.key(serverID: source, token: nil, path: "/library/metadata/\(season)/children", query: [])
        let fixture = LibraryCache.directory.appendingPathComponent(key)
        let episode = try JSONDecoder().decode(PlexMetadata.self, from: Data(
            #"{"type":"episode","ratingKey":"1","title":"Pilot","index":1,"parentRatingKey":"\#(season)"}"#.utf8))
        let body = Data(#"{"MediaContainer":{"Metadata":[{"type":"episode","ratingKey":"2","title":"Source Server Episode","index":2}]}}"#.utf8)
        try body.write(to: fixture)
        ServerDirectory.shared.upsert(PlexServer(name: "Episode source", clientIdentifier: source, accessToken: nil, owned: true,
                                                connections: [.init(uri: "http://127.0.0.1:1", local: true, relay: false)], isManual: true))
        defer {
            try? FileManager.default.removeItem(at: fixture)
            ServerDirectory.shared.remove(id: source)
            app.select(serverID: savedSelection)
            LibraryCache.isOffline = wasOffline
        }
        app.select(serverID: other)
        LibraryCache.isOffline = true
        let later = await app.laterEpisodes(after: episode, serverID: source)
        XCTAssertEqual(later.map(\.title), ["Source Server Episode"])
    }

    @MainActor func testVLCQueueOffersMultipartItemAndRemainingItemsToNativePlayer() async {
        func request(_ parts: Int) -> VideoPlayRequest {
            VideoPlayRequest(item: item(container: "mkv", parts: parts), serverID: "queue-test",
                             startMs: 0, localURL: nil, downloadID: nil)
        }
        let first = request(1), next = request(2), last = request(1)
        let playback = BuiltInPlaybackController(request: first, upNext: [next, last])
        var handedOff: [UUID] = []
        playback.handOffIfNeeded = { candidate, rest in
            guard !BuiltInPlayer.handles(candidate, quality: .original) else { return false }
            handedOff = [candidate.id] + rest.map(\.id)
            return true
        }
        playback.onFinished = { XCTFail("Duplicate end events must not dismiss a second time during handoff") }
        await playback.finishItem(first.id)
        await playback.finishItem(first.id)
        XCTAssertEqual(handedOff, [next.id, last.id])
        XCTAssertEqual(playback.request.id, first.id, "VLC must not open the first part of the next title")
        XCTAssertTrue(playback.upNext.isEmpty)
    }

    @MainActor func testStreamingRouting() {
        BuiltInPlayer.isEnabled = true
        let mkv = VideoPlayRequest(item: item(container: "mkv"), serverID: "s", startMs: 0, localURL: nil, downloadID: nil)
        let mp4 = VideoPlayRequest(item: item(container: "mp4"), serverID: "s", startMs: 0, localURL: nil, downloadID: nil)
        XCTAssertTrue(BuiltInPlayer.handles(mkv, quality: .original))
        XCTAssertFalse(BuiltInPlayer.handles(mp4, quality: .original))
        // A smaller streaming quality goes through the server instead.
        XCTAssertFalse(BuiltInPlayer.handles(mkv, quality: .q4))
        // Downloaded originals: by what the file is.
        let localMKV = VideoPlayRequest(item: item(container: "mkv"), serverID: "s", startMs: 0,
                                        localURL: URL(fileURLWithPath: "/tmp/x.mkv"), downloadID: "missing")
        XCTAssertTrue(BuiltInPlayer.handles(localMKV, quality: .q4))
        BuiltInPlayer.isEnabled = false
        XCTAssertFalse(BuiltInPlayer.handles(mkv, quality: .original))
    }
}
