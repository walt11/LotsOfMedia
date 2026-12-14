import XCTest
#if os(tvOS)
@testable import LotsOfMediaTV
#else
@testable import LotsOfMedia
#endif

final class TailscaleDirectoryTests: XCTestCase {
    private final class Stub: URLProtocol, @unchecked Sendable {
        override class func canInit(with request: URLRequest) -> Bool { true }
        override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

        override func startLoading() {
            let url = request.url!
            let status: Int
            let body: String
            if url.absoluteString == "https://api.tailscale.com/api/v2/oauth/token" {
                XCTAssertEqual(request.httpMethod, "POST")
                XCTAssertNil(request.value(forHTTPHeaderField: "Authorization"))
                XCTAssertEqual(request.value(forHTTPHeaderField: "Content-Type"), "application/x-www-form-urlencoded")
                var data = request.httpBody ?? Data()
                if let stream = request.httpBodyStream {
                    stream.open()
                    defer { stream.close() }
                    var buffer = [UInt8](repeating: 0, count: 512)
                    while true {
                        let n = stream.read(&buffer, maxLength: buffer.count)
                        guard n > 0 else { break }
                        data.append(contentsOf: buffer.prefix(n))
                    }
                }
                var form = URLComponents()
                form.percentEncodedQuery = String(decoding: data, as: UTF8.self)
                func field(_ name: String) -> String? { form.queryItems?.first { $0.name == name }?.value }
                XCTAssertEqual(field("grant_type"), "client_credentials")
                XCTAssertEqual(field("scope"), "devices:core:read")
                XCTAssertEqual(field("client_secret"), "tskey-client-" + "fixture")
                let id = field("client_id") ?? ""
                let scope = id == "overbroad" ? "all" : "devices:core:read"
                status = id == "denied" ? 403 : 200
                body = #"{"token_type":"Bearer","scope":"\#(scope)","access_token":"\#(id)"}"#
            } else {
                XCTAssertEqual(url.absoluteString, "https://api.tailscale.com/api/v2/tailnet/-/devices")
                XCTAssertEqual(request.httpMethod, "GET")
                status = 200
                switch request.value(forHTTPHeaderField: "Authorization") {
                case "Bearer malformed": body = #"{"other":"private response"}"#
                case "Bearer valid":
                    body = #"""
                    {"devices":[
                      {"name":"zulu.tailnet.ts.net","addresses":["fd7a:115c:a1e0::1","100.80.0.2"]},
                      {"hostname":"My\u0000NAS","addresses":["100.80.0.1"]},
                      {"name":"repeat","addresses":["100.80.0.1"]},
                      {"name":"ignored","addresses":["127.0.0.1","100.100.100.100","192.168.1.1"]},
                      {"name":"pending","authorized":false,"addresses":["100.81.0.1"]}
                    ]}
                    """#
                default: XCTFail("Unexpected device request"); body = "{}"
                }
            }
            let response = HTTPURLResponse(url: url, statusCode: status, httpVersion: "HTTP/1.1", headerFields: nil)!
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            client?.urlProtocol(self, didLoad: Data(body.utf8))
            client?.urlProtocolDidFinishLoading(self)
        }

        override func stopLoading() {}
    }

    private static func lookup(_ id: String, key: String = "tskey-client-" + "fixture") async throws -> [TailscaleDirectory.Device] {
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [Stub.self]
        let session = URLSession(configuration: config)
        defer { session.invalidateAndCancel() }
        return try await TailscaleDirectory.devices(clientID: id, secret: key, session: session)
    }

    func testRequestsReadOnlyScopeAndListsOnlyUsableAddresses() async throws {
        let devices = try await Self.lookup(" valid ")
        XCTAssertEqual(devices.map(\.name), ["MyNAS", "zulu"])
        XCTAssertEqual(devices.map(\.address), ["100.80.0.1", "100.80.0.2"])
        XCTAssertEqual(Set(devices.map(\.id)).count, 2)
    }

    func testRefusesOtherKeysUnexpectedScopesAndMalformedReplies() async throws {
        for key in ["tskey-api-", "tskey-auth-", "tskey-client-&scope=all"] {
            do { _ = try await Self.lookup("valid", key: key + "fixture"); XCTFail("Expected key validation") }
            catch TailscaleDirectory.Failure.credentials {}
        }
        for id in ["overbroad", "denied", "malformed"] {
            do { _ = try await Self.lookup(id); XCTFail("Unexpected success") }
            catch let failure as TailscaleDirectory.Failure {
                XCTAssertFalse(failure.localizedDescription.contains("fixture"))
                XCTAssertFalse(failure.localizedDescription.contains("private response"))
            }
        }
    }

    func testOAuthClientIsRememberedReplacedAndForgotten() {
        let before = TailscaleDirectory.saved
        defer { TailscaleDirectory.saved = before }
        let first = TailscaleDirectory.Credentials(clientID: "one", secret: "fixture-1")
        let second = TailscaleDirectory.Credentials(clientID: "two", secret: "fixture-2")
        TailscaleDirectory.saved = first
        XCTAssertEqual(TailscaleDirectory.saved, first)
        TailscaleDirectory.saved = second
        XCTAssertEqual(TailscaleDirectory.saved, second)
        TailscaleDirectory.saved = nil
        XCTAssertNil(TailscaleDirectory.saved)
    }

    func testCancellationIsNotReportedAsAnAuthenticationFailure() async throws {
        let task = Task {
            withUnsafeCurrentTask { $0?.cancel() }
            return try await Self.lookup("valid")
        }
        do { _ = try await task.value; XCTFail("Expected cancellation") }
        catch is CancellationError {}
    }
}
