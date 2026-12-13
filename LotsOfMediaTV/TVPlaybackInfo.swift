import AVKit
import SwiftUI

/// A snapshot of the source metadata and the stream the player is actually receiving.
struct TVPlaybackInfo {
    struct Format {
        var resolution: String?
        var bitrate: String?
        var audio: String?
    }

    struct Delivery {
        let mode: String
        var format: Format

        static func mode(videoConverted: Bool, audioConverted: Bool?) -> String {
            if videoConverted { return "Video transcoding" }
            if audioConverted == true { return "Original video · Audio transcoding" }
            return audioConverted == false ? "Direct Stream" : "Original video"
        }
    }

    struct ServerSession {
        let api: PlexServerAPI
        let id: String
        let itemID: String

        func delivery() async -> Delivery? {
            if api.isJellyfin {
                let device = PlexClient.identifier
                let query = [URLQueryItem(name: "deviceId", value: device)]
                guard let sessions = try? await JellyfinBridge(api: api).call("/Sessions", query, timeout: 4) as? [[String: Any]],
                      let session = sessions.first(where: {
                          ($0["DeviceId"] as? String) == device && ($0["NowPlayingItem"] as? [String: Any])?["Id"] as? String == itemID
                      }), let info = session["TranscodingInfo"] as? [String: Any],
                      let copied = info["IsVideoDirect"] as? Bool else { return nil }
                let mode = Delivery.mode(videoConverted: !copied, audioConverted: (info["IsAudioDirect"] as? Bool).map { !$0 })
                return Delivery(mode: mode, format: Format(
                    resolution: TVPlaybackInfo.resolution(width: info["Width"] as? Double ?? 0, height: info["Height"] as? Double ?? 0),
                    bitrate: TVPlaybackInfo.bitrate(info["Bitrate"] as? Double),
                    audio: TVPlaybackInfo.audio(codec: info["AudioCodec"] as? String, channels: info["AudioChannels"] as? Int)))
            }
            guard let (data, _) = try? await api.data("/transcode/sessions", timeout: 4),
                  let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                  let sessions = (root["MediaContainer"] as? [String: Any])?["TranscodeSession"] as? [[String: Any]],
                  let info = sessions.first(where: { ($0["key"] as? String)?.split(separator: "/").last.map(String.init) == id }),
                  let video = Self.converted(info["videoDecision"]) else { return nil }
            return Delivery(mode: Delivery.mode(videoConverted: video, audioConverted: Self.converted(info["audioDecision"])),
                            format: Format(resolution: TVPlaybackInfo.resolution(width: info["width"] as? Double ?? 0,
                                                                                height: info["height"] as? Double ?? 0),
                                           audio: TVPlaybackInfo.audio(codec: info["audioCodec"] as? String, channels: info["audioChannels"] as? Int)))
        }

        private static func converted(_ decision: Any?) -> Bool? {
            switch (decision as? String)?.lowercased() {
            case "transcode": true
            case "copy", "directplay", "directstream": false
            default: nil
            }
        }
    }

    let serverSession: ServerSession?
    let title: String
    let player: String
    let converting: Bool
    let source: Format
    let stream: Format

    init(item: PlexMetadata, player: String, converting: Bool, size: CGSize,
         bitrateBps: Double?, audio: String?, serverSession: ServerSession? = nil) {
        self.serverSession = converting ? serverSession : nil
        title = item.title
        self.player = player
        self.converting = converting
        let media = item.primaryMedia
        let sourceAudio = item.primaryPart?.selectedAudio
        source = Format(resolution: Self.resolution(width: Double(media?.width ?? 0), height: Double(media?.height ?? 0))
                            ?? media?.resolutionLabel,
                        bitrate: Self.bitrate(Double(media?.bitrate ?? 0) * 1000),
                        audio: Self.audio(codec: sourceAudio?.codec ?? media?.audioCodec,
                                         channels: sourceAudio?.channels ?? media?.audioChannels))
        stream = Format(resolution: Self.resolution(width: size.width, height: size.height) ?? (converting ? nil : source.resolution),
                        bitrate: Self.bitrate(bitrateBps) ?? (converting ? nil : source.bitrate),
                        audio: audio ?? (!converting && (item.primaryPart?.audioStreams.count ?? 0) <= 1 ? source.audio : nil))
    }

    static func resolution(width: Double, height: Double) -> String? {
        guard width.isFinite, height.isFinite, width >= 1, height >= 1 else { return nil }
        return String(format: "%.0f × %.0f", width, height)
    }

    static func bitrate(_ bps: Double?) -> String? {
        guard let bps, bps.isFinite, bps > 0 else { return nil }
        if bps < 1_000_000 { return String(format: "%.0f kbps", bps / 1000) }
        return String(format: "%.1f Mbps", bps / 1_000_000)
    }

    static func audio(codec: String?, channels: Int?) -> String? {
        guard let codec, !codec.isEmpty else { return nil }
        guard let channels, channels > 0 else { return codec.uppercased() }
        let layout: String
        switch channels {
        case 1: layout = "Mono"
        case 2: layout = "Stereo"
        default: layout = "\(channels) channels"
        }
        return "\(codec.uppercased()) · \(layout)"
    }

    @MainActor static func nativeAudio(_ item: AVPlayerItem) async -> String? {
        let enabled = item.tracks.filter(\.isEnabled).compactMap(\.assetTrack)
        if let track = enabled.first(where: { $0.mediaType == .audio }),
           let format = try? await track.load(.formatDescriptions).first {
            let channels = CMAudioFormatDescriptionGetStreamBasicDescription(format)?.pointee.mChannelsPerFrame
            return audio(codec: codecName(CMFormatDescriptionGetMediaSubType(format)), channels: channels.map(Int.init))
        }
        if let group = try? await item.asset.loadMediaSelectionGroup(for: .audible),
           let code = item.currentMediaSelection.selectedMediaOption(in: group)?.mediaSubTypes.first {
            return audio(codec: codecName(code.uint32Value), channels: nil)
        }
        return nil
    }

    private static func codecName(_ code: UInt32) -> String? {
        let bytes = [24, 16, 8, 0].map { UInt8(truncatingIfNeeded: code >> $0) }
        guard bytes.allSatisfy({ (32...126).contains($0) }),
              let text = String(bytes: bytes, encoding: .ascii)?.trimmingCharacters(in: .whitespaces),
              !text.isEmpty else { return nil }
        switch text {
        case "ac-3": return "Dolby Digital"
        case "ec-3": return "Dolby Digital Plus"
        case "lpcm": return "PCM"
        case "aach", "aacp": return "HE-AAC"
        default: return text
        }
    }
}

struct TVPlaybackInfoPanel: View {
    let snapshot: @MainActor () async -> TVPlaybackInfo?
    let close: () -> Void
    @State private var info: TVPlaybackInfo?
    @State private var reported: (sessionID: String, delivery: TVPlaybackInfo.Delivery)?
    private var delivery: TVPlaybackInfo.Delivery? {
        guard let reported, reported.sessionID == info?.serverSession?.id else { return nil }
        return reported.delivery
    }

    @FocusState private var closeFocused: Bool

    var body: some View {
        ZStack {
            Color.black.opacity(0.66).ignoresSafeArea()
            VStack(alignment: .leading, spacing: 25) {
                Text("Playback Info").font(.title.bold())
                if let info {
                    Text(info.title).font(.headline).lineLimit(2)
                    Text([info.player, info.converting ? (delivery?.mode ?? "Server stream · Conversion unreported") : "Direct Play"].joined(separator: " · "))
                        .foregroundStyle(.secondary)
                    Divider()
                    Grid(alignment: .leading, horizontalSpacing: 42, verticalSpacing: 18) {
                        GridRow {
                            Color.clear.gridCellUnsizedAxes([.horizontal, .vertical])
                            Text("Source file").bold()
                            Text("Playing stream").bold()
                        }
                        row("Resolution", info.source.resolution, info.stream.resolution ?? delivery?.format.resolution)
                        row("Bitrate", info.source.bitrate, info.stream.bitrate ?? delivery?.format.bitrate)
                        row("Audio", info.source.audio, info.stream.audio ?? delivery?.format.audio)
                    }
                    .font(.callout)
                } else {
                    Text("Waiting for stream information…").foregroundStyle(.secondary)
                }
                Button("Done", action: close)
                    .focused($closeFocused)
                    .padding(.top, 10)
            }
            .padding(54)
            .frame(width: 1160, alignment: .leading)
            .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 28))
        }
        .onExitCommand(perform: close)
        .onAppear { closeFocused = true }
        .task(id: info?.serverSession?.id) {
            reported = nil
            guard let session = info?.serverSession else { return }
            // Fetch only for the open panel. A new conversion can take a few seconds to register.
            for attempt in 0..<2 {
                if attempt > 0 {
                    do { try await Task.sleep(for: .seconds(4)) } catch { return }
                }
                if let result = await session.delivery(), !Task.isCancelled {
                    reported = (session.id, result)
                    return
                }
                if Task.isCancelled { return }
            }
        }
        .task {
            while !Task.isCancelled {
                let value = await snapshot()
                guard !Task.isCancelled else { return }
                info = value
                do { try await Task.sleep(for: .seconds(3)) } catch { return }
            }
        }
    }

    private func row(_ label: String, _ source: String?, _ stream: String?) -> some View {
        GridRow {
            Text(label).foregroundStyle(.secondary)
            Text(source ?? "Not reported")
            Text(stream ?? "Not reported")
        }
        .accessibilityElement(children: .combine)
    }
}
