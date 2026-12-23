#!/bin/sh
# Run from the workspace with Swift 6. Uses temporary files and an in-memory fake download manager.
set -eu
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
cat >"$tmp/probe.swift" <<'SWIFT'
import Foundation
struct PlexMetadata: Sendable {
 var ratingKey = "episode", grandparentRatingKey = "show"
 var viewCount:Int? = 1, viewOffset:Int? = 0, parentIndex:Int? = 1
}
struct Rec {
 enum State { case completed }
 let metadata = PlexMetadata(), serverID = "server", state = State.completed, hasPendingProgress = false, id = "episode"
}
@MainActor class DownloadManager {
 static let shared = DownloadManager()
 var activeUserID = "a", records = [Rec()], deleted = [String]()
 func delete(_ id:String) { deleted.append(id) }
 func syncOfflineProgress() async {}
 func enqueue(_ items:[PlexMetadata],serverID:String,batchTitle:String) {}
}
enum DownloadStore { static let root = URL(fileURLWithPath:CommandLine.arguments[1]) }
@MainActor class NetworkMonitor { static let shared = NetworkMonitor(); let isConnected = true }
@MainActor class ServerDirectory {
 static let shared = ServerDirectory()
 func api(for id:String) -> ServerDirectory? { self }
 func authorizes(_ api:ServerDirectory) -> Bool { true }
 func allLeaves(_ key:String) async throws -> [PlexMetadata] {
    SmartDownloads.shared.remove("server_show")
    return [PlexMetadata()]
 }
}
SWIFT
cat LotsOfMedia/Downloads/SmartDownloads.swift >>"$tmp/probe.swift"
cat >>"$tmp/probe.swift" <<'SWIFT'

let smart = SmartDownloads.shared
smart.set(SmartDownloadRule(serverID:"server",showRatingKey:"show",showTitle:"Show",keepCount:1,deleteWatched:true))
await smart.refresh()
print("Remaining rules", smart.rules.count, "deleted",DownloadManager.shared.deleted)
if !smart.rules.isEmpty || !DownloadManager.shared.deleted.isEmpty { exit(1) }
SWIFT
swift -swift-version 6 "$tmp/probe.swift" "$tmp"
