import XCTest
@testable import LotsOfMedia

/// Adding a Plex server by address on iPhone and iPad. Discovery itself is covered in SharedTests.
final class AddPlexServerTests: XCTestCase {
    private final class Stub: URLProtocol, @unchecked Sendable {
        override class func canInit(with request: URLRequest) -> Bool { true }
        override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
        override func stopLoading() {}
        override func startLoading() {
            let url = request.url!, token = request.value(forHTTPHeaderField: "X-Plex-Token")
            var status = 200
            var body = #"{"MediaContainer":{"machineIdentifier":"NAS","friendlyName":"Home"}}"#
            if url.path == "/identity" {
                XCTAssertNil(token, "A Tailscale address must identify itself before it gets a token")
            } else {
                XCTAssertNotEqual(token, "account", "The account token must never go to a shared-range address")
                if token == "scope" { body = #"{"MediaContainer":{"Directory":[{"key":"1","title":"Films","type":"movie"}]}}"# }
                else { status = 401 }
            }
            let response = HTTPURLResponse(url: url, statusCode: status, httpVersion: "HTTP/1.1", headerFields: nil)!
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            client?.urlProtocol(self, didLoad: Data(body.utf8))
            client?.urlProtocolDidFinishLoading(self)
        }
    }

    private func stubSession() -> URLSession {
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [Stub.self]
        return URLSession(configuration: config)
    }

    func testTailscaleRangeIsAnHTTPException() throws {
        let ats = try XCTUnwrap(Bundle.main.object(forInfoDictionaryKey: "NSAppTransportSecurity") as? [String: Any])
        let exceptions = try XCTUnwrap(ats["NSExceptionDomains"] as? [String: [String: Any]])
        XCTAssertEqual(Set(exceptions.keys), ["100.64.0.0/10"])
        XCTAssertEqual(exceptions["100.64.0.0/10"]?["NSExceptionAllowsInsecureHTTPLoads"] as? Bool, true)
    }

    func testKnownServerKeepsItsOwnTokenAndRemembersTheTailscaleAddress() async throws {
        let session = stubSession()
        defer { session.invalidateAndCancel() }
        let lan = PlexConnection(uri: "https://nas.local:32400", local: true, relay: false)
        let known = PlexServer(name: "Home", clientIdentifier: "NAS", accessToken: "scope", owned: true,
                               connections: [lan], isManual: false)
        let route = try await PlexRoute.verify(address: "100.80.0.2", explicitToken: "", accountToken: "account",
                                               servers: [known], expectedID: "NAS", session: session)
        XCTAssertEqual(route.api.token, "scope")
        XCTAssertEqual(route.server.connections.map(\.uri), ["http://100.80.0.2:32400", lan.uri])
        XCTAssertEqual(route.server.connections.first?.addedByUser, true)
    }

    func testUnknownTailscaleServerNeverGetsTheAccountToken() async {
        let session = stubSession()
        defer { session.invalidateAndCancel() }
        do {
            _ = try await PlexRoute.verify(address: "100.80.0.2", explicitToken: nil, accountToken: "account",
                                           servers: [], session: session)
            XCTFail("An unknown server should ask for a sign-in")
        } catch PlexError.unsupported {} catch { XCTFail("Unexpected \(error)") }
    }

    func testWebAddressesKeepTheWebPort() throws {
        func url(_ entry: String) throws -> String { try PlexRoute.baseURL(PlexRoute.keepingWebPort(entry)).absoluteString }
        XCTAssertEqual(try url("https://plex.example.com"), "https://plex.example.com:443")
        XCTAssertEqual(try url("https://nas.example.ts.net/plex"), "https://nas.example.ts.net:443/plex")
        XCTAssertEqual(try url("http://plex.example.com"), "http://plex.example.com:80")
        XCTAssertEqual(try url("https://plex.example.com:8443"), "https://plex.example.com:8443")
        XCTAssertEqual(try url("http://192.168.1.10"), "http://192.168.1.10:32400")
        XCTAssertEqual(try url("http://100.80.0.2"), "http://100.80.0.2:32400")
        XCTAssertEqual(try url("http://nas"), "http://nas:32400")
        XCTAssertEqual(try url("http://nas.example.ts.net"), "http://nas.example.ts.net:32400")
        XCTAssertEqual(try url("nas"), "http://nas:32400")
        XCTAssertEqual(try url("192.168.1.10"), "http://192.168.1.10:32400")
    }

    func testTailscaleEntriesAreRecognized() {
        for entry in ["100.80.0.2", "http://100.80.0.2:32400", "nas.example.ts.net"] { XCTAssertTrue(PlexRoute.isTailscaleEntry(entry), entry) }
        for entry in ["192.168.1.10", "plex.example.com", "100.128.0.1", ""] { XCTAssertFalse(PlexRoute.isTailscaleEntry(entry), entry) }
    }
}
