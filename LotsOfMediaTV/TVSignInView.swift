import SwiftUI
import CoreImage.CIFilterBuiltins

/// Sign in with a short code: the TV shows it, the person enters it at plex.tv/link
/// on their phone or computer, and the TV picks up the account by checking the code.
struct TVSignInView: View {
    @Environment(TVSession.self) private var session
    @State private var pin: PlexAccount.Pin?
    @State private var error: String?
    @State private var signingIn = false
    @State private var showJellyfin = false

    var body: some View {
        HStack(spacing: 120) {
            VStack(alignment: .leading, spacing: 28) {
                Text("LotsOfMedia").font(TVTheme.title(64))
                Text("Your Plex movies, shows and music.").font(.title3).foregroundStyle(.secondary)
                VStack(alignment: .leading, spacing: 14) {
                    step(1, "On your phone or computer, go to **plex.tv/link**")
                    step(2, "Sign in to Plex and enter this code:")
                }
                .padding(.top, 20)
                Group {
                    if let pin {
                        Text(pin.code)
                            .font(.system(size: 110, weight: .bold, design: .monospaced))
                            .kerning(18)
                            .foregroundStyle(TVTheme.accent)
                    } else if let error {
                        VStack(alignment: .leading, spacing: 16) {
                            Text(error).foregroundStyle(.secondary)
                            Button("Get a New Code") { Task { await run() } }.buttonStyle(TVActionStyle())
                        }
                    } else {
                        ProgressView()
                    }
                }
                .frame(minHeight: 140, alignment: .leading)
                if signingIn {
                    Label("Signing in…", systemImage: "checkmark.circle").foregroundStyle(.secondary)
                } else if pin != nil {
                    Text("This screen continues on its own once you've entered the code.").font(.callout).foregroundStyle(.secondary)
                }
                Button { showJellyfin = true } label: { Label("Use a Jellyfin Server Instead", systemImage: "server.rack") }
                    .buttonStyle(TVActionStyle())
                    .padding(.top, 10)
            }
            VStack(spacing: 20) {
                if let qr = Self.qrCode("https://plex.tv/link") {
                    Image(uiImage: qr).interpolation(.none).resizable().frame(width: 360, height: 360)
                        .padding(24).background(.white, in: RoundedRectangle(cornerRadius: 24))
                }
                Text("Or scan to open plex.tv/link").font(.callout).foregroundStyle(.secondary)
            }
        }
        .padding(80)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(TVTheme.background.ignoresSafeArea())
        .task { await run() }
        .fullScreenCover(isPresented: $showJellyfin) { TVJellyfinSignInView() }
    }

    private func step(_ n: Int, _ text: LocalizedStringKey) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 18) {
            Text("\(n)").font(.headline).frame(width: 44, height: 44).background(TVTheme.surface, in: Circle())
            Text(text).font(.title3)
        }
    }

    /// Creates a code and waits for it to be claimed, getting a fresh one when it expires.
    private func run() async {
        error = nil
        while !Task.isCancelled && session.token == nil {
            do {
                let created = try await PlexAccount.createPin(strong: false)
                pin = created
                let deadline = Date().addingTimeInterval(TimeInterval(created.expiresIn ?? 900) - 5)
                codeLoop: while Date() < deadline, !Task.isCancelled {
                    try await Task.sleep(for: .seconds(2))
                    let checked: PlexAccount.Pin
                    do { checked = try await PlexAccount.checkPin(created.id) }
                    catch PlexError.http(let code, _) where code == 404 || code == 410 { break codeLoop }   // expired: get a new code
                    catch { continue }
                    if let token = checked.authToken, !token.isEmpty {
                        signingIn = true
                        do { try await session.signIn(token: token) } catch {
                            signingIn = false
                            self.error = "Couldn't finish signing in: \(error.localizedDescription)"
                            pin = nil
                        }
                        return
                    }
                }
            } catch is CancellationError {
                return
            } catch {
                pin = nil
                self.error = "Couldn't reach plex.tv. Check the Apple TV's internet connection."
                return
            }
        }
    }

    static func qrCode(_ text: String) -> UIImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(text.utf8)
        filter.correctionLevel = "M"
        guard let output = filter.outputImage?.transformed(by: CGAffineTransform(scaleX: 12, y: 12)),
              let cg = CIContext().createCGImage(output, from: output.extent) else { return nil }
        return UIImage(cgImage: cg)
    }
}

/// Signs in to a Jellyfin server: the address, then Quick Connect (a code approved on a phone
/// or computer, no typing) or a username and password.
struct TVJellyfinSignInView: View {
    @Environment(TVSession.self) private var session
    @Environment(\.dismiss) private var dismiss
    @State private var address = ""
    @State private var username = ""
    @State private var password = ""
    @State private var server: JellyfinAuth.ServerInfo?
    @State private var quickConnect: JellyfinAuth.QuickConnect?
    @State private var quickConnectAvailable = false
    @State private var working = false
    @State private var error: String?
    @State private var pollTask: Task<Void, Never>?

    var body: some View {
        VStack(alignment: .leading, spacing: 30) {
            Text("Jellyfin").font(TVTheme.title(64))
            if let server {
                Text("\(server.name) · Jellyfin \(server.version)").font(.title3).foregroundStyle(.secondary)
                HStack(alignment: .top, spacing: 80) {
                    if quickConnectAvailable {
                        VStack(alignment: .leading, spacing: 18) {
                            Text("Quick Connect").font(.title3.bold())
                            if let quickConnect {
                                Text("In the Jellyfin app or web page, open your profile → Quick Connect and enter:")
                                    .foregroundStyle(.secondary).frame(maxWidth: 700, alignment: .leading)
                                Text(quickConnect.code).font(.system(size: 100, weight: .bold, design: .monospaced)).kerning(14)
                                    .foregroundStyle(TVTheme.accent)
                            } else {
                                Button("Show a Code") { Task { await startQuickConnect() } }.buttonStyle(TVActionStyle())
                            }
                        }
                    }
                    VStack(alignment: .leading, spacing: 18) {
                        Text("Username and Password").font(.title3.bold())
                        TextField("Username", text: $username).textContentType(.username).frame(width: 640)
                        SecureField("Password", text: $password).textContentType(.password).frame(width: 640)
                        Button(working ? "Signing In…" : "Sign In") { Task { await signIn() } }
                            .buttonStyle(TVActionStyle()).disabled(username.isEmpty || working)
                    }
                }
            } else {
                Text("Enter your server's address, like 192.168.1.10:8096").font(.title3).foregroundStyle(.secondary)
                TextField("Server address", text: $address).keyboardType(.URL).frame(width: 900)
                Button(working ? "Looking…" : "Continue") { Task { await findServer() } }
                    .buttonStyle(TVActionStyle()).disabled(address.isEmpty || working)
            }
            if let error { Text(error).foregroundStyle(.red) }
            Spacer()
        }
        .padding(80)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        .background(TVTheme.background.ignoresSafeArea())
        .onDisappear { pollTask?.cancel() }
    }

    private func findServer() async {
        working = true
        error = nil
        defer { working = false }
        do {
            let found = try await JellyfinAuth.info(address: address)
            quickConnectAvailable = await JellyfinAuth.quickConnectEnabled(found)
            server = found
            if quickConnectAvailable { await startQuickConnect() }
        } catch {
            self.error = "Couldn't reach a Jellyfin server there. \(error.localizedDescription)"
        }
    }

    private func signIn() async {
        guard let server else { return }
        working = true
        error = nil
        defer { working = false }
        pollTask?.cancel()
        quickConnect = nil
        do { await finish(try await JellyfinAuth.signIn(server, username: username, password: password)) }
        catch { self.error = error.localizedDescription }
    }

    private func startQuickConnect() async {
        guard let server else { return }
        do {
            let qc = try await JellyfinAuth.startQuickConnect(server)
            quickConnect = qc
            pollTask?.cancel()
            pollTask = Task {
                let deadline = Date().addingTimeInterval(180)
                defer { if !Task.isCancelled { quickConnect = nil } }
                do {
                    while Date() < deadline {
                        try await Task.sleep(for: .seconds(3))
                        if try await JellyfinAuth.checkQuickConnect(server, qc) {
                            try Task.checkCancellation()
                            let account = try await JellyfinAuth.signIn(server, quickConnect: qc)
                            try Task.checkCancellation()
                            await finish(account)
                            return
                        }
                    }
                    error = "This code expired. Choose Show a Code to try again."
                } catch {
                    guard !Task.isCancelled else { return }
                    self.error = "Quick Connect stopped. \(error.localizedDescription) Choose Show a Code to retry."
                }
            }
        } catch {
            self.error = error.localizedDescription
        }
    }

    private func finish(_ signedIn: PlexServer) async {
        pollTask?.cancel()
        await session.addJellyfin(signedIn)
        dismiss()
    }
}

/// Discover the Plex servers available to this profile and optionally browse
/// a read-only Tailscale inventory for machines with a different name.
struct TVAddPlexServerView: View {
    @Environment(TVSession.self) private var session
    @Environment(\.dismiss) private var dismiss
    @State private var address = ""
    @State private var serverToken = ""
    @State private var message: String?
    @State private var signingIn = false
    @State private var showingDirectory = false
    @State private var devices: [TailscaleDirectory.Device]?
    @State private var hasSavedClient = false
    @State private var loadingDevices = false
    @State private var directoryError: String?
    /// The refresh the current device list came from.
    @State private var deviceTicket = 0
    @State private var matches: [PlexDiscovery.Match] = []
    @State private var scanID = 0
    @State private var scanning = false
    @State private var loading: Task<Void, Never>?

    private var sample: Bool {
        #if DEBUG
        ProcessInfo.processInfo.arguments.contains("-tvServerPickerSample")
        #else
        false
        #endif
    }

    var body: some View {
        HStack(alignment: .top, spacing: 100) {
            VStack(alignment: .leading, spacing: 26) {
                Text("Add Plex Server").font(TVTheme.title(58))
                if session.token == nil && !sample {
                    Button("Sign In to Plex") { signingIn = true }.buttonStyle(TVActionStyle())
                } else {
                    Text("Refresh your Plex servers and look for matching devices on Tailscale.")
                        .font(.callout).foregroundStyle(TVTheme.secondary).fixedSize(horizontal: false, vertical: true)
                }
                Button { scanID += 1 } label: {
                    Label(scanning ? "Scanning…" : "Refresh Server List", systemImage: "arrow.clockwise")
                }
                .buttonStyle(TVActionStyle())
                .accessibilityIdentifier("plex-refresh")
                .disabled(scanning || loading != nil)

                Divider().padding(.vertical, 6)
                Text("Add by address").font(.title3.bold())
                Text("Enter an IP address or a MagicDNS name. Plex uses port 32400 by default.")
                    .font(.caption).foregroundStyle(TVTheme.secondary).fixedSize(horizontal: false, vertical: true)
                TextField("Server address or name", text: $address).keyboardType(.URL)
                    .textInputAutocapitalization(.never).autocorrectionDisabled()
                SecureField("Plex token (optional)", text: $serverToken)
                Button("Add Server") { connect(address, token: serverToken) }
                    .buttonStyle(TVActionStyle()).disabled(address.isEmpty || loading != nil)
                if loading != nil {
                    ProgressView("Checking Plex…")
                } else if let message {
                    Text(message).font(.caption).foregroundStyle(TVTheme.secondary).lineLimit(4)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            .frame(width: 735, alignment: .leading)
            .focusSection()
            tailnet
        }
        .padding(.horizontal, 95)
        .padding(.vertical, 54)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        .background(TVTheme.background.ignoresSafeArea())
        .task(id: scanID) { await scan(scanID) }
        .task(id: scanID) { await loadSavedDevices(scanID) }
        .fullScreenCover(isPresented: $signingIn) { TVSignInView() }
        .fullScreenCover(isPresented: $showingDirectory) {
            TVTailscaleDirectoryView { list in
                devices = list
                deviceTicket = scanID
                directoryError = nil
                hasSavedClient = true
                showingDirectory = false
            }
        }
        // The credentials are also saved when they work but the network has no usable devices.
        .onChange(of: showingDirectory) { _, showing in
            if !showing && !sample { hasSavedClient = TailscaleDirectory.saved != nil }
        }
        .onChange(of: session.token) { _, _ in
            signingIn = false
            devices = nil
            matches = []
            dismiss()
        }
        .onDisappear { loading?.cancel(); loading = nil; serverToken = "" }
    }

    private var tailnet: some View {
        let matchedHosts = Set(matches.compactMap { $0.url.host })
        let others = (devices ?? []).filter { !matchedHosts.contains($0.address) }
        return VStack(alignment: .leading, spacing: 24) {
            HStack(spacing: 18) {
                Image(systemName: "network").foregroundStyle(.orange)
                Text("Tailscale Devices").font(.title2.bold())
                Spacer()
                if scanning { ProgressView() }
            }
            Text("Connect Tailscale on this Apple TV. Choose a server below to use its Tailscale address.")
                .font(.caption).foregroundStyle(TVTheme.secondary).fixedSize(horizontal: false, vertical: true)
            if matches.isEmpty && others.isEmpty {
                VStack(spacing: 16) {
                    Image(systemName: "server.rack").font(.system(size: 52)).foregroundStyle(TVTheme.secondary)
                    Text(scanning ? "Looking for Plex servers…" : "No matching servers found")
                        .font(.callout.bold())
                    if !scanning {
                        Text("Try the name shown in Tailscale, or load the device list below.")
                            .font(.caption).foregroundStyle(TVTheme.secondary).multilineTextAlignment(.center)
                    }
                }
                .padding(42).frame(maxWidth: .infinity)
                .background(TVTheme.surface, in: RoundedRectangle(cornerRadius: 22))
            } else {
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 14) {
                        ForEach(matches) { match in
                            let active = session.status == .connected && session.api?.baseURL == match.url
                            Button { connect(match.url.absoluteString, expectedID: match.serverID) } label: {
                                TVSettingsRow(icon: "server.rack", tint: .orange, title: match.name,
                                    subtitle: "Plex · \(match.url.host ?? ""):\(match.url.port ?? 32400)") {
                                    Image(systemName: active ? "checkmark" : "chevron.right")
                                }
                            }
                            .accessibilityIdentifier("tailscale-server-\(match.serverID)")
                        }
                        if !others.isEmpty {
                            Text("Choose a device to check it for Plex.").font(.caption)
                                .foregroundStyle(TVTheme.secondary).padding(.top, 12)
                        }
                        ForEach(others) { device in
                            Button { connect(device.address) } label: {
                                TVSettingsRow(icon: "network", tint: .indigo, title: device.name, subtitle: device.address) {
                                    Image(systemName: "chevron.right")
                                }
                            }
                        }
                    }
                    .padding(.horizontal, 18).padding(.vertical, 14)
                    .buttonStyle(TVSettingsRowStyle())
                    .disabled(loading != nil)
                }
                .padding(.horizontal, -18)
                .frame(maxHeight: min(475, 26 + CGFloat(matches.count + others.count) * 113 + (others.isEmpty ? 0 : 64)))
            }
            if loadingDevices {
                ProgressView("Loading Tailscale devices…")
            } else if devices == nil {
                if let directoryError {
                    Text(directoryError).font(.caption).foregroundStyle(TVTheme.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
                Button { showingDirectory = true } label: {
                    Label("Load Tailscale Device List", systemImage: "list.bullet")
                }
                .buttonStyle(TVActionStyle())
                .accessibilityIdentifier("tailscale-list")
                .disabled(loading != nil)
                Text("Optional · Requires read-only access to your Tailscale device list.")
                    .font(.caption).foregroundStyle(TVTheme.secondary)
            }
            if hasSavedClient {
                Button("Forget Tailscale Credentials") { forgetClient() }
                    .buttonStyle(TVActionStyle(compact: true))
                    .accessibilityIdentifier("tailscale-forget")
            }
        }
        .padding(.top, 8)
        .frame(maxWidth: .infinity, alignment: .leading)
        .focusSection()
    }

    /// Uses the saved OAuth client, so the list is here without typing anything.
    @MainActor private func loadSavedDevices(_ ticket: Int) async {
        guard !sample else { return }
        let saved = TailscaleDirectory.saved
        hasSavedClient = saved != nil
        // Coming back from the device list form shouldn't ask Tailscale again.
        guard let saved, devices == nil || ticket != deviceTicket else { return }
        loadingDevices = true
        defer { loadingDevices = false }
        directoryError = nil
        do {
            let list = try await TailscaleDirectory.devices(clientID: saved.clientID, secret: saved.secret)
            // Forgotten or replaced while the request was under way.
            guard !Task.isCancelled, TailscaleDirectory.saved == saved else { return }
            devices = list
            deviceTicket = ticket
        } catch {
            guard !Task.isCancelled, !(error is CancellationError), TailscaleDirectory.saved == saved else { return }
            directoryError = error.localizedDescription
        }
    }

    private func forgetClient() {
        TailscaleDirectory.saved = nil
        hasSavedClient = false
        devices = nil
        directoryError = nil
    }

    @MainActor private func scan(_ ticket: Int) async {
        scanning = true
        defer { if scanID == ticket { scanning = false } }
        #if DEBUG
        if sample {
            if ticket == 0, ProcessInfo.processInfo.arguments.contains("-tvServerPickerEmpty") { return }
            matches = [.init(name: "Living Room NAS", url: URL(string: "http://100.80.0.2:32400")!, serverID: "sample")]
            return
        }
        #endif
        message = nil
        let before = Set(session.servers.map(\.id))
        if ticket != 0, session.token != nil {
            do {
                try await session.refreshServers()
                let added = session.servers.filter { !before.contains($0.id) }.count
                if added > 0 { message = "Added \(added) Plex server\(added == 1 ? "" : "s") in Settings." }
            } catch {
                guard !Task.isCancelled, ticket == scanID else { return }
                message = "Couldn’t refresh Plex. Checking saved servers."
            }
        }
        guard !Task.isCancelled, ticket == scanID else { return }
        matches = []
        await PlexDiscovery.scan(servers: session.servers) { match in
            guard !Task.isCancelled, ticket == scanID else { return }
            matches.append(match)
        }
    }

    private func connect(_ value: String, token: String? = nil, expectedID: String? = nil) {
        guard loading == nil else { return }
        if sample { message = "Sample server selected."; return }
        message = nil
        loading = Task { @MainActor in
            defer { loading = nil }
            do {
                let route = try await PlexDiscovery.addressForEntry(value)
                try Task.checkCancellation()
                try await session.addPlexServer(address: route, serverToken: token, expectedID: expectedID)
                dismiss()
            } catch {
                guard !Task.isCancelled else { return }
                if token == nil { address = value; serverToken = "" }
                if (error as? URLError)?.code == .appTransportSecurityRequiresSecureConnection {
                    message = "Use HTTPS or enter the numeric Tailscale address while connected."
                } else if let issue = error as? PlexError {
                    message = issue.localizedDescription
                } else {
                    message = "Plex didn’t answer. Check Tailscale and the server port."
                }
            }
        }
    }
}

private struct TVTailscaleDirectoryView: View {
    let didLoad: ([TailscaleDirectory.Device]) -> Void
    @State private var clientID = ""
    @State private var secret = ""
    @State private var request: Task<Void, Never>?
    @State private var message: String?
    private static let instructions = TVSignInView.qrCode("https://tailscale.com/docs/features/oauth-clients")

    var body: some View {
        HStack(spacing: 100) {
            form
            if let instructions = Self.instructions {
                VStack(spacing: 22) {
                    Image(uiImage: instructions).interpolation(.none).resizable()
                        .frame(width: 280, height: 280).padding(24)
                        .background(.white, in: RoundedRectangle(cornerRadius: 18))
                        .accessibilityLabel("QR code for Tailscale’s OAuth client guide")
                    Text("Scan for setup instructions").font(.callout.weight(.medium))
                    Text("tailscale.com").font(.caption).foregroundStyle(TVTheme.secondary)
                }
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(TVTheme.background.ignoresSafeArea())
        .onDisappear { request?.cancel(); secret = ""; clientID = "" }
    }

    private var form: some View {
        VStack(alignment: .leading, spacing: 28) {
            Text("Tailscale Device List").font(TVTheme.title(54))
            Text("Create a Tailscale OAuth client with only the Devices Core read permission (devices:core:read).")
                .font(.callout)
            Text("Only Tailscale receives these credentials. LotsOfMedia saves them in this device’s Keychain so you don’t need to enter them again. You can remove them at any time in Add Plex Server.")
                .font(.caption).foregroundStyle(TVTheme.secondary)
            TextField("OAuth client ID", text: $clientID).textInputAutocapitalization(.never).autocorrectionDisabled()
            SecureField("OAuth client secret", text: $secret)
            Button(request == nil ? "Load Devices" : "Loading…") {
                request = Task { @MainActor in
                    defer { request = nil; secret = "" }
                    do {
                        let devices = try await TailscaleDirectory.devices(clientID: clientID, secret: secret)
                        try Task.checkCancellation()
                        TailscaleDirectory.saved = .init(clientID: clientID, secret: secret)
                        if devices.isEmpty { message = "No authorized devices with Tailscale IPv4 addresses were found." }
                        else { didLoad(devices) }
                    } catch {
                        if !Task.isCancelled { message = error.localizedDescription }
                    }
                }
            }
            .buttonStyle(TVActionStyle()).disabled(clientID.isEmpty || secret.isEmpty || request != nil)
            if let message { Text(message).font(.callout).foregroundStyle(TVTheme.secondary) }
        }
        .frame(width: 960)
    }
}
