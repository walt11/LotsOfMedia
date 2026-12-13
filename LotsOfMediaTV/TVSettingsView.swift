import CoreImage.CIFilterBuiltins
import SwiftUI

/// Settings: who's signed in and the server on the left; grouped rows on the right.
struct TVSettingsView: View {
    @Environment(TVSession.self) private var session
    @State private var showJellyfin = false
    @State private var showAddPlex = false
    @State private var userToSwitch: PlexHomeUser?
    @State private var switchError: String?
    @State private var confirmSignOut = false
    @State private var builtInPlayer = BuiltInPlayer.isEnabled
    @State private var evenOutVolume = VolumeLeveling.isOn
    @State private var passthrough = TVAudioOutput.passthrough
    @State private var stereoOnly = TVAudioOutput.stereoOnly
    @State private var askWhoIsWatching = TVProfilePicker.isEnabled
    @State private var autoplay: TVAutoplay?
    @State private var videoQuality = TVVideoQuality.fixed
    @State private var showWeatherSettings = false
    @State private var checkingDVR = false
    @State private var dvrStatus: String?

    private var displayName: String {
        session.jellyfinUser ?? session.currentHomeUser?.title ?? session.user?.title ?? session.user?.username ?? "Plex user"
    }
    private var avatarPath: String? { session.jellyfinUser != nil ? nil : session.currentHomeUser?.thumb ?? session.user?.thumb }

    var body: some View {
        HStack(alignment: .top, spacing: 80) {
            profilePanel.frame(width: 520)
            TVPageScrollView {
                VStack(alignment: .leading, spacing: 48) {
                    if session.canSwitchUsers { profiles }
                    playback
                    home
                    servers
                    about
                    if session.token != nil {
                        TVSettingsGroup {
                            Button { confirmSignOut = true } label: {
                                TVSettingsRow(icon: "rectangle.portrait.and.arrow.right", tint: .red, title: "Sign Out of Plex",
                                              subtitle: session.user?.email ?? session.user?.username)
                            }
                        }
                    }
                }
                .padding(.vertical, 40)
                .padding(.horizontal, 30)
            }
            .scrollClipDisabled()
        }
        .padding(.horizontal, 90)
        .padding(.top, 30)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
        .fullScreenCover(item: $userToSwitch) { user in
            TVPinPad(user: user) { pin in
                try await session.switchUser(user, pin: pin)
                userToSwitch = nil
            } cancel: { userToSwitch = nil }
        }
        .fullScreenCover(isPresented: $showWeatherSettings) { TVWeatherSettingsView() }
        .alert("Sign out of Plex?", isPresented: $confirmSignOut) {
            Button("Sign Out", role: .destructive) { session.signOut() }
            Button("Cancel", role: .cancel) {}
        }
    }

    private var home: some View {
        let hasPins = session.status == .connected && session.homePinScope != nil
        return TVSettingsGroup("Home", footer: hasPins ? String(localized: "Press and hold a library or channel to pin it. Playlists have a Pin to Home button.") : nil) {
            Button { showWeatherSettings = true } label: {
                TVSettingsRow(icon: "cloud.sun", tint: .blue, title: "Menu Weather") {
                    Text(session.weather.place?.name ?? String(localized: "Off")).font(.headline)
                }
            }
            if hasPins {
                Button { session.togglePinnedTopShelf() } label: {
                    TVSettingsRow(icon: "pin", tint: .orange, title: "Show Pins in Top Shelf") {
                        Text(session.showsPinsInTopShelf ? "On" : "Off").font(.headline)
                    }
                }
            }
        }
    }

    // MARK: Left panel

    private var profilePanel: some View {
        VStack(alignment: .leading, spacing: 34) {
            VStack(alignment: .leading, spacing: 22) {
                TVAvatar(path: avatarPath, name: displayName, size: 170)
                VStack(alignment: .leading, spacing: 6) {
                    Text(displayName).font(.system(size: 52, weight: .bold)).lineLimit(2)
                    if session.jellyfinUser != nil {
                        Text("Jellyfin account").font(.callout).foregroundStyle(.secondary)
                    } else if let username = session.user?.username, username != displayName {
                        Text(username).font(.callout).foregroundStyle(.secondary)
                    }
                }
            }
            if let server = session.selectedServer {
                HStack(alignment: .top, spacing: 14) {
                    Circle().fill(statusColor).frame(width: 14, height: 14).padding(.top, 13)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(server.name).font(.headline)
                        Text(statusText).font(.caption).foregroundStyle(.secondary)
                    }
                }
            }
            Spacer(minLength: 0)
            VStack(alignment: .leading, spacing: 6) {
                Text("LotsOfMedia \(PlexClient.version)")
                Text("© 2026 John Walter. All rights reserved.")
                Text("Plex is a trademark of Plex, Inc. Tailscale is a trademark of Tailscale Inc. LotsOfMedia is independently developed and has no affiliation with or endorsement from Plex, Inc., the Jellyfin Project or Tailscale Inc.")
            }
            .font(.caption2).foregroundStyle(.tertiary)
        }
        .padding(.vertical, 40)
        .frame(maxHeight: .infinity, alignment: .top)
    }

    private var statusColor: Color {
        switch session.status {
        case .connected: .green
        case .connecting: .yellow
        case .failed: .red
        case .idle: .gray
        }
    }

    /// "Plex · Local", "Jellyfin · Remote"; the selected server's connection as it is now.
    private func serverSubtitle(_ server: PlexServer, selected: Bool) -> String {
        guard selected else { return server.kindLabel(local: server.lastConnectionIsLocal) }
        switch session.status {
        case .connected where PlexRoute.isTailscaleIP(session.api?.baseURL): return server.kindName + " · Tailscale IP"
        case .connected: return server.kindLabel(local: session.isLocalConnection)
        case .connecting: return server.kindName + " · Connecting…"
        case .failed: return server.kindName + " · Unavailable"
        case .idle: return server.kindLabel(local: server.lastConnectionIsLocal)
        }
    }

    private var statusText: String {
        switch session.status {
        case .connected where PlexRoute.isTailscaleIP(session.api?.baseURL): "Connected · Tailscale IP"
        case .connected: session.isLocalConnection ? "Connected · Local network" : "Connected · Remote"
        case .connecting: "Connecting…"
        case .failed: "Unavailable"
        case .idle: "Not connected"
        }
    }

    // MARK: Groups

    private var profiles: some View {
        TVSettingsGroup("Profiles", footer: switchError) {
            Button {
                askWhoIsWatching.toggle()
                TVProfilePicker.isEnabled = askWhoIsWatching
            } label: {
                TVSettingsRow(icon: "person.2.fill", tint: .teal, title: "Ask Who's Watching", subtitle: "When LotsOfMedia opens") {
                    TVOnOff(on: askWhoIsWatching)
                }
            }
            ForEach(session.homeUsers) { user in
                Button {
                    guard user.uuid != (session.currentHomeUser?.uuid ?? session.user?.uuid) else { return }
                    if user.isProtected { userToSwitch = user } else { Task { await switchTo(user, pin: nil) } }
                } label: {
                    TVSettingsRow(title: user.title, subtitle: user.isProtected ? "PIN protected" : nil) {
                        TVAvatar(path: user.thumb, name: user.title, size: 52)
                    } trailing: {
                        if user.uuid == (session.currentHomeUser?.uuid ?? session.user?.uuid) {
                            Image(systemName: "checkmark").font(.headline)
                        }
                    }
                }
            }
        }
    }

    private var playback: some View {
        TVSettingsGroup("Playback") {
            Button {
                // Automatic, then each quality from Original down, then back to Automatic.
                let current = autoplay ?? TVAutoplay.mode(scope: session.profileScope)
                let choices = TVAutoplay.allCases
                let next = choices[((choices.firstIndex(of: current) ?? 0) + 1) % choices.count]
                next.save(scope: session.profileScope)
                autoplay = next
            } label: {
                TVSettingsRow(icon: "forward.end.fill", tint: .indigo, title: "Autoplay",
                              subtitle: "Without final credits, wait until the video ends") {
                    Text((autoplay ?? TVAutoplay.mode(scope: session.profileScope)).rawValue).font(.headline)
                }
            }
            Button {
                let all = StreamingQuality.allCases
                if let current = videoQuality, let i = all.firstIndex(of: current) {
                    videoQuality = i + 1 < all.count ? all[i + 1] : nil
                } else {
                    videoQuality = all.first
                }
                TVVideoQuality.fixed = videoQuality
            } label: {
                TVSettingsRow(icon: "dial.medium.fill", tint: .blue, title: "Video Quality") {
                    Text(videoQuality?.label ?? "Automatic").font(.headline)
                }
            }
            Button {
                builtInPlayer.toggle()
                BuiltInPlayer.isEnabled = builtInPlayer
            } label: {
                TVSettingsRow(icon: "play.rectangle.fill", tint: .orange, title: "Built-in Player", subtitle: "For formats Apple TV can't play") {
                    TVOnOff(on: builtInPlayer)
                }
            }
            Button {
                evenOutVolume.toggle()
                VolumeLeveling.isOn = evenOutVolume
            } label: {
                TVSettingsRow(icon: "speaker.wave.2.fill", tint: .green, title: "Even Out Volume", subtitle: "Adjust volume in the built-in video player") {
                    TVOnOff(on: evenOutVolume)
                }
            }
            Button {
                stereoOnly.toggle()
                if stereoOnly { passthrough = false; TVAudioOutput.passthrough = false }
                TVAudioOutput.stereoOnly = stereoOnly
            } label: {
                TVSettingsRow(icon: "hifispeaker.2.fill", tint: .teal, title: "Stereo Only", subtitle: "Mix surround sound down to two channels") {
                    TVOnOff(on: stereoOnly)
                }
            }
            Button {
                passthrough.toggle()
                if passthrough { stereoOnly = false; TVAudioOutput.stereoOnly = false }
                TVAudioOutput.passthrough = passthrough
            } label: {
                TVSettingsRow(icon: "hifireceiver.fill", tint: .purple, title: "Audio Passthrough",
                              subtitle: "Built-in player: send Dolby and DTS untouched to your receiver") {
                    TVOnOff(on: passthrough)
                }
            }
        }
    }

    private var servers: some View {
        TVSettingsGroup("Server") {
            if let api = session.api, !api.isJellyfin {
                Button {
                    checkingDVR = true
                    Task {
                        await LiveTVStore.shared.refresh(api: api, force: true)
                        checkingDVR = false
                        let store = LiveTVStore.shared
                        dvrStatus = store.error ?? (store.isAvailable ? "Live TV is available" : "No DVR found on this server")
                    }
                } label: {
                    TVSettingsRow(icon: "antenna.radiowaves.left.and.right", tint: .blue,
                                  title: checkingDVR ? "Checking Live TV…" : "Check for Live TV", subtitle: dvrStatus)
                }
                .disabled(checkingDVR)
            }
            ForEach(session.servers) { server in
                let selected = server.id == session.selectedServer?.id
                Button { Task { await session.select(server) } } label: {
                    TVSettingsRow(icon: "server.rack", tint: server.isJellyfin ? .purple : .indigo, title: server.name,
                                  subtitle: serverSubtitle(server, selected: selected)) {
                        if selected {
                            if session.status == .connecting { ProgressView() } else { Image(systemName: "checkmark").font(.headline) }
                        }
                    }
                }
                .contextMenu {
                    if server.isJellyfin {
                        Button("Sign Out of \(server.name)", role: .destructive) { Task { await session.removeServer(server) } }
                    } else if server.isManual {
                        Button("Remove \(server.name)", role: .destructive) { Task { await session.removeServer(server) } }
                    }
                }
            }
            Button { showAddPlex = true } label: {
                TVSettingsRow(icon: "plus", tint: .orange, title: "Add Plex Server")
            }
            Button { showJellyfin = true } label: {
                TVSettingsRow(icon: "plus", tint: .purple, title: "Add Jellyfin Server")
            }
        }
        .fullScreenCover(isPresented: $showJellyfin) { TVJellyfinSignInView() }
        .fullScreenCover(isPresented: $showAddPlex) { TVAddPlexServerView() }
    }

    private var about: some View {
        TVSettingsGroup("About") {
            NavigationLink { TVWebsiteView(title: "Privacy Policy", url: AppWebsite.privacy) } label: {
                TVSettingsRow(icon: "hand.raised", tint: .gray, title: "Privacy Policy")
            }
            NavigationLink { TVWebsiteView(title: "Support", url: AppWebsite.support) } label: {
                TVSettingsRow(icon: "questionmark.circle", tint: .gray, title: "Support")
            }
            NavigationLink { TVAcknowledgementsView() } label: {
                TVSettingsRow(icon: "doc.text.fill", tint: .gray, title: "Acknowledgements", subtitle: "VLCKit license and trademarks") {
                    Image(systemName: "chevron.right").font(.callout.weight(.semibold))
                }
            }
        }
    }

    private func switchTo(_ user: PlexHomeUser, pin: String?) async {
        switchError = nil
        do { try await session.switchUser(user, pin: pin) } catch { switchError = error.localizedDescription }
    }
}

// MARK: - Building blocks

/// A titled stack of rows with an optional note underneath.
struct TVSettingsGroup<Content: View>: View {
    var title: String?
    var footer: String?
    @ViewBuilder var content: Content

    init(_ title: String? = nil, footer: String? = nil, @ViewBuilder content: () -> Content) {
        self.title = title; self.footer = footer; self.content = content()
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            if let title {
                Text(title.uppercased()).font(.caption.weight(.semibold)).tracking(1.5).foregroundStyle(.secondary)
                    .padding(.leading, 8)
            }
            VStack(spacing: 10) { content }
                .buttonStyle(TVSettingsRowStyle())
            if let footer {
                Text(footer).font(.caption).foregroundStyle(.secondary).padding(.horizontal, 8)
            }
        }
        .focusSection()
    }
}

/// Icon (or any leading view), title and subtitle, and a value on the right.
struct TVSettingsRow<Leading: View, Trailing: View>: View {
    let title: String
    let subtitle: String?
    let leading: Leading
    let trailing: Trailing

    init(title: String, subtitle: String? = nil, @ViewBuilder leading: () -> Leading, @ViewBuilder trailing: () -> Trailing) {
        self.title = title; self.subtitle = subtitle; self.leading = leading(); self.trailing = trailing()
    }

    var body: some View {
        HStack(spacing: 24) {
            leading
            VStack(alignment: .leading, spacing: 3) {
                Text(title).font(.callout.weight(.semibold)).lineLimit(1)
                if let subtitle { Text(subtitle).font(.caption).opacity(0.65).lineLimit(1) }
            }
            Spacer(minLength: 20)
            trailing
        }
    }
}

extension TVSettingsRow where Leading == TVSettingsIcon {
    init(icon: String, tint: Color, title: String, subtitle: String? = nil, @ViewBuilder trailing: () -> Trailing) {
        self.init(title: title, subtitle: subtitle, leading: { TVSettingsIcon(symbol: icon, tint: tint) }, trailing: trailing)
    }
}

extension TVSettingsRow where Leading == TVSettingsIcon, Trailing == EmptyView {
    init(icon: String, tint: Color, title: String, subtitle: String? = nil) {
        self.init(icon: icon, tint: tint, title: title, subtitle: subtitle) { EmptyView() }
    }
}

/// White symbol on a colored rounded square, like the system Settings app.
struct TVSettingsIcon: View {
    let symbol: String
    let tint: Color
    var body: some View {
        Image(systemName: symbol)
            .font(.system(size: 22, weight: .semibold))
            .foregroundStyle(.white)
            .frame(width: 46, height: 46)
            .background(tint.gradient, in: RoundedRectangle(cornerRadius: 11, style: .continuous))
    }
}

/// Rows lift and turn white under focus.
struct TVSettingsRowStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View { Row(configuration: configuration) }

    private struct Row: View {
        @Environment(\.isFocused) private var focused
        let configuration: Configuration
        var body: some View {
            configuration.label
                .padding(.horizontal, 24)
                .padding(.vertical, 14)
                .frame(maxWidth: .infinity, alignment: .leading)
                .foregroundStyle(focused ? Color.black : Color.white)
                .background(focused ? Color.white : TVTheme.surface, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
                .scaleEffect(focused ? 1.03 : (configuration.isPressed ? 0.98 : 1))
                .shadow(color: .black.opacity(focused ? 0.45 : 0), radius: 18, y: 8)
                .animation(.easeOut(duration: 0.15), value: focused)
        }
    }
}

/// A switch-like On/Off capsule (tvOS has no toggle switch).
struct TVOnOff: View {
    let on: Bool
    var body: some View {
        Text(on ? "On" : "Off")
            .font(.callout.weight(.semibold))
            .foregroundStyle(on ? Color.white : Color.primary)
            .padding(.horizontal, 20).padding(.vertical, 6)
            .background(on ? Color.green : Color.gray.opacity(0.35), in: Capsule())
    }
}

/// A profile picture, or the name's first letter when there isn't one.
struct TVAvatar: View {
    @Environment(TVSession.self) private var session
    let path: String?
    let name: String
    var size: CGFloat = 60
    @State private var image: UIImage?

    var body: some View {
        ZStack {
            Circle().fill(Color.gray.gradient)
            if let image {
                Image(uiImage: image).resizable().aspectRatio(contentMode: .fill).transition(.opacity)
            } else {
                Text(name.prefix(1).uppercased())
                    .font(.system(size: size * 0.45, weight: .bold))
                    .foregroundStyle(.white)
            }
        }
        .frame(width: size, height: size)
        .clipShape(Circle())
        .task(id: path) {
            guard let url = session.imageURL(path, width: Int(size * 2), height: Int(size * 2)) else { image = nil; return }
            let loaded = await ImageLoader.shared.image(for: url)
            withAnimation(.easeOut(duration: 0.3)) { image = loaded }
        }
    }
}

/// Apple TV provides a QR code and the URL so the page can be opened on another device.
private struct TVWebsiteView: View {
    let title: String
    let url: URL

    private var qrCode: UIImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(url.absoluteString.utf8)
        guard let output = filter.outputImage,
              let image = CIContext().createCGImage(output, from: output.extent) else { return nil }
        return UIImage(cgImage: image)
    }

    var body: some View {
        VStack(spacing: 24) {
            Text(title).font(TVTheme.title())
            if let qrCode {
                Image(uiImage: qrCode)
                    .interpolation(.none)
                    .resizable()
                    .frame(width: 240, height: 240)
                    .padding(18)
                    .background(.white, in: RoundedRectangle(cornerRadius: 12))
                    .accessibilityHidden(true)
                Text("Scan with your phone to open this page.").foregroundStyle(.secondary)
            }
            Text(url.absoluteString).font(.callout.monospaced()).multilineTextAlignment(.center)
                .accessibilityLabel(url.absoluteString)
        }
        .padding(60)
    }
}

/// VLCKit's license notice (LGPL 2.1): required with the built-in player.
struct TVAcknowledgementsView: View {
    private var paragraphs: [String] {
        let text = Bundle.main.url(forResource: "LGPL-2.1", withExtension: "txt").flatMap { try? String(contentsOf: $0, encoding: .utf8) } ?? ""
        return text.components(separatedBy: "\n\n").map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
    }

    var body: some View {
        TVPageScrollView {
            LazyVStack(alignment: .leading, spacing: 20) {
                VStack(alignment: .leading, spacing: 12) {
                    Text("VLCKit 3.7.3").font(.headline)
                    Text("The built-in video player uses VLCKit by VideoLAN and the VLC authors, licensed under the GNU Lesser General Public License, version 2.1.")
                    Text("VLCKit is included unmodified as a separate dynamic framework (TVVLCKit.framework), which can be replaced with your own build. Its complete source code is available at code.videolan.org/videolan/VLCKit")
                }
                .focusable()
                VStack(alignment: .leading, spacing: 12) {
                    Text("Tailscale").font(.headline)
                    Text("LotsOfMedia includes no Tailscale software. It can look up your devices through the system’s DNS service and Tailscale’s public API. Tailscale is a trademark of Tailscale Inc., which is not affiliated with and does not endorse LotsOfMedia.")
                }
                .padding(.top, 20)
                .focusable()
                Text("GNU Lesser General Public License 2.1").font(.headline).padding(.top, 20)
                ForEach(Array(paragraphs.enumerated()), id: \.offset) { _, p in
                    Text(p).font(.caption.monospaced()).foregroundStyle(.secondary).focusable()
                }
            }
            .frame(maxWidth: 1400, alignment: .leading)
            .padding(80)
        }
        .navigationTitle("Acknowledgements")
    }
}

// MARK: - Who's watching

/// At launch in a Plex Home: pick who's watching (with their PIN if they have one).
struct TVProfilePicker: View {
    let confirmed: () -> Void
    @Environment(TVSession.self) private var session
    @State private var userToSwitch: PlexHomeUser?
    @State private var error: String?

    static let preferenceKey = "tv.askWhoIsWatching"
    static var isEnabled: Bool {
        get { UserDefaults.standard.object(forKey: preferenceKey) as? Bool ?? true }
        set { UserDefaults.standard.set(newValue, forKey: preferenceKey) }
    }

    var body: some View {
        ZStack {
            if let user = userToSwitch {
                TVPinPad(user: user) { pin in
                    try await session.switchUser(user, pin: pin)
                    confirmed()
                } cancel: { userToSwitch = nil }
            } else {
                profiles
            }
        }
    }

    private var profiles: some View {
        VStack(spacing: 60) {
            Text("Who's Watching?").font(TVTheme.title(64))
            ScrollView(.horizontal) {
                HStack(spacing: 60) {
                    ForEach(session.homeUsers) { user in
                        Button {
                            if user.isProtected { userToSwitch = user }
                            else if user.uuid == session.user?.uuid { confirmed() }
                            else { Task { await switchTo(user, pin: nil) } }
                        } label: {
                            VStack(spacing: 18) {
                                TVProfileFace(user: user)
                                HStack(spacing: 8) {
                                    Text(user.title).font(.headline).lineLimit(1).minimumScaleFactor(0.75)
                                    if user.isProtected { Image(systemName: "lock.fill").font(.caption) }
                                }
                            }
                            .frame(width: 240)
                        }
                        .buttonStyle(TVProfileStyle())
                    }
                }
                .padding(.horizontal, 60)
                .padding(.vertical, 36)
                .frame(minWidth: 1500)
            }
            .frame(maxWidth: 1500)
            .focusSection()
            if let error { Text(error).foregroundStyle(.red) }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(TVTheme.background.ignoresSafeArea())
    }

    private func switchTo(_ user: PlexHomeUser, pin: String?) async {
        error = nil
        do {
            try await session.switchUser(user, pin: pin)
            confirmed()
        } catch {
            self.error = error.localizedDescription
        }
    }
}

/// Profile pictures that grow and gain a ring under focus.
/// A profile's picture, ringed in the app's green while it's the one chosen.
private struct TVProfileFace: View {
    @Environment(\.isFocused) private var focused
    let user: PlexHomeUser
    /// The app icon's green.
    static let green = Color(red: 94 / 255, green: 218 / 255, blue: 140 / 255)

    var body: some View {
        TVAvatar(path: user.thumb, name: user.title, size: 200)
            .overlay { Circle().strokeBorder(Self.green, lineWidth: 6).padding(-12).opacity(focused ? 1 : 0) }
            .animation(.easeOut(duration: 0.15), value: focused)
    }
}

private struct TVProfileStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View { Face(configuration: configuration) }
    private struct Face: View {
        @Environment(\.isFocused) private var focused
        let configuration: Configuration
        var body: some View {
            configuration.label
                .scaleEffect(focused ? 1.12 : (configuration.isPressed ? 0.96 : 1))
                .opacity(focused ? 1 : 0.7)
                .animation(.easeOut(duration: 0.15), value: focused)
        }
    }
}
