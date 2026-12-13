import XCTest
#if os(tvOS)
@testable import LotsOfMediaTV
#else
@testable import LotsOfMedia
#endif

/// The transport accepts every request, so even an unexpected host never reaches the network.
final class PlexDiscoveryTests: XCTestCase {
    private final class IdentityStub: URLProtocol, @unchecked Sendable {
        override class func canInit(with request: URLRequest) -> Bool { true }
        override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
        override func stopLoading() {}

        override func startLoading() {
            guard let url = request.url else { return XCTFail("Expected a Plex identity URL") }
            XCTAssertEqual(request.httpMethod, "GET")
            XCTAssertEqual(url.path, "/identity", "Discovery and a mismatched selection must stop at identity")
            XCTAssertNil(request.value(forHTTPHeaderField: "X-Plex-Token"))
            XCTAssertNil(request.value(forHTTPHeaderField: "Authorization"))
            XCTAssertNil(url.user)
            XCTAssertNil(url.password)
            XCTAssertFalse((url.query ?? "").lowercased().contains("token"))

            let body: String
            switch url.host {
            case "100.80.0.2", "100.80.0.3", "100.80.0.4", "100.80.0.7",
                 "100-80-0-2.0123456789abcdef.plex.direct", "100-80-0-7.0123456789abcdef.plex.direct":
                body = #"{"MediaContainer":{"machineIdentifier":"nas"}}"#
            case "100.80.0.5":
                body = #"{"MediaContainer":{"machineIdentifier":"different"}}"#
            case "100.80.0.6":
                body = #"{"MediaContainer":{"friendlyName":"Home NAS"}}"#
            default:
                XCTFail("Unrelated discovery request to \(url.host ?? "unknown")")
                client?.urlProtocol(self, didFailWithError: URLError(.unsupportedURL))
                return
            }
            let response = HTTPURLResponse(url: url, statusCode: 200, httpVersion: "HTTP/1.1",
                                            headerFields: ["Content-Type": "application/json"])!
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            client?.urlProtocol(self, didLoad: Data(body.utf8))
            client?.urlProtocolDidFinishLoading(self)
        }
    }

    private func stubSession() -> URLSession {
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [IdentityStub.self]
        return URLSession(configuration: config)
    }

    private func server(_ connections: [PlexConnection], id: String = "nas") -> PlexServer {
        PlexServer(name: "Home NAS", clientIdentifier: id, accessToken: "scoped-\(id)", owned: true,
                   connections: connections, isManual: false)
    }

    private func connection(_ uri: String, relay: Bool = false) -> PlexConnection {
        PlexConnection(uri: uri, local: !relay, relay: relay)
    }

    @MainActor private final class Results {
        var matches: [PlexDiscovery.Match] = []
    }

    @MainActor private func scan(_ connections: [PlexConnection],
                                 lookup: @escaping @Sendable (String) async -> String? = { _ in nil }) async -> [PlexDiscovery.Match] {
        let session = stubSession()
        defer { session.invalidateAndCancel() }
        let results = Results()
        await PlexDiscovery.scan(servers: [server(connections)], session: session, lookup: lookup) {
            results.matches.append($0)
        }
        return results.matches
    }

    func testOnlyAssignableTailscaleIPv4AddressesQualify() {
        for host in ["100.64.0.1", "100.80.0.2", "100.127.255.254"] {
            XCTAssertTrue(PlexDiscovery.isDeviceIP(host), host)
        }
        for host in ["100.63.255.254", "100.128.0.1", "192.168.1.1", "100.80.0.2.invalid", "100.80.0.256",
                     "100.100.0.24", "100.100.100.100", "100.115.92.4", "100.115.93.244", "100.101.102.103"] {
            XCTAssertFalse(PlexDiscovery.isDeviceIP(host), host)
        }
    }

    @MainActor func testNumericAndPlexDirectRoutesYieldOneResultForTheSameDevice() async {
        var secure = connection("https://100-80-0-2.0123456789abcdef.plex.direct:32400")
        secure.address = "100.80.0.2"
        secure.port = 32400
        let raw = connection("http://100.80.0.2:32400")
        let matches = await scan([secure, raw, raw])
        XCTAssertEqual(matches.count, 1)
        XCTAssertEqual(matches.first?.serverID, "nas")
        XCTAssertFalse(matches.first?.name.isEmpty ?? true)
    }

    @MainActor func testPlexDirectHostnameWorksWhenAddressFieldIsAbsent() async {
        let matches = await scan([connection("https://100-80-0-7.0123456789abcdef.plex.direct:32400")])
        XCTAssertEqual(matches.map(\.serverID), ["nas"])
    }

    @MainActor func testDiscoveryPreservesTheServersCustomPort() async {
        let matches = await scan([connection("http://100.80.0.3:35432")])
        XCTAssertEqual(matches.count, 1)
        XCTAssertEqual(matches.first?.url.host, "100.80.0.3")
        XCTAssertEqual(matches.first?.url.port, 35432)
    }

    @MainActor func testOwnedServerNameCanFindItsMagicDNSAddressWithoutAnAdvertisedRoute() async {
        let matches = await scan([connection("http://192.168.1.3:32400")]) { name in
            name == "home-nas" ? "100.80.0.4" : nil
        }
        XCTAssertEqual(matches.count, 1)
        XCTAssertEqual(matches.first?.serverID, "nas")
        XCTAssertEqual(matches.first?.url.host, "100.80.0.4")
    }

    @MainActor func testOtherNetworksRelaysAndReservedAddressesAreNeverContacted() async {
        let matches = await scan([connection("http://192.168.1.3:32400"),
                                  connection("https://100.80.0.8:32400", relay: true),
                                  connection("http://100.100.100.100:32400"),
                                  connection("http://100.80.0.8.invalid:32400")]) { _ in "203.0.113.10" }
        XCTAssertTrue(matches.isEmpty)
    }

    @MainActor func testWrongAndMissingMachineIdentifiersDoNotQualify() async {
        let matches = await scan([connection("http://100.80.0.5:32400"),
                                  connection("http://100.80.0.6:32400")])
        XCTAssertTrue(matches.isEmpty)
    }

    func testManualMagicDNSNameResolvesWithoutChangingHTTPS() async throws {
        let lookup: @Sendable (String) async -> String? = { host in
            ["media", "media.example.ts.net"].contains(host) ? "100.80.0.2" : nil
        }
        let short = try await PlexDiscovery.addressForEntry("media", lookup: lookup)
        let custom = try await PlexDiscovery.addressForEntry("media.example.ts.net:32401", lookup: lookup)
        let secure = try await PlexDiscovery.addressForEntry("https://media.example.ts.net:443", lookup: lookup)
        XCTAssertEqual(short, "http://100.80.0.2:32400")
        XCTAssertEqual(custom, "http://100.80.0.2:32401")
        XCTAssertEqual(secure, "https://media.example.ts.net:443")
        do {
            _ = try await PlexDiscovery.addressForEntry("missing.example.ts.net", lookup: lookup)
            XCTFail("No Tailscale address resolved")
        } catch PlexError.unsupported {}
    }

    func testChangedIdentityOnSelectionIsRejectedBeforeSendingEitherServersCredentials() async {
        let session = stubSession()
        defer { session.invalidateAndCancel() }
        do {
            _ = try await PlexRoute.verify(address: "http://100.80.0.5:32400", explicitToken: nil,
                                             accountToken: "account", servers: [server([]), server([], id: "different")],
                                             expectedID: "nas", session: session)
            XCTFail("The address now belongs to another Plex server")
        } catch {
            XCTAssertTrue(error is PlexError, "Expected a Plex identity error, got \(error)")
        }
    }
}
