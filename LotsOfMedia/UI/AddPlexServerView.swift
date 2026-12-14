import SwiftUI

/// Adds a Plex server by address, or picks one of the account's servers found over Tailscale
/// (the iPhone and iPad counterpart of `TVAddPlexServerView`).
struct AddPlexServerView: View {
    @Environment(AppState.self) private var app
    @Environment(\.dismiss) private var dismiss
    @State private var address = ""
    @State private var serverToken = ""
    @State private var message: String?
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
        ProcessInfo.processInfo.arguments.contains("-serverPickerSample")
        #else
        false
        #endif
    }

    var body: some View {
        NavigationStack {
            Form {
                if let message {
                    Section { Text(message).accessibilityIdentifier("server-message") }
                }
                Section {
                    TextField("Server address or name", text: $address)
                        .keyboardType(.URL)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    SecureField("X-Plex-Token (optional if signed in)", text: $serverToken)
                    Button { connect(address, token: serverToken) } label: {
                        HStack {
                            Text(loading == nil ? "Connect" : "Checking Plex…")
                            if loading != nil { Spacer(); ProgressView() }
                        }
                    }
                    .disabled(address.isEmpty)
                } header: {
                    Text("Add by address")
                } footer: {
                    Text("Enter an IP address, a web address or a Tailscale MagicDNS name. Plex uses port 32400 by default.")
                }
                tailnet
                if !otherDevices.isEmpty {
                    Section {
                        ForEach(otherDevices) { device in
                            Button { connect(device.address) } label: {
                                row(icon: "network", title: device.name, subtitle: device.address, active: false)
                            }
                        }
                    } header: {
                        Text("Other Devices")
                    } footer: {
                        Text("Choose a device to check it for Plex.")
                    }
                }
                directory
            }
            .disabled(loading != nil)
            .pageTitle("Add Plex Server")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
            }
            .task(id: scanID) { await scan(scanID) }
            .task(id: scanID) { await loadSavedDevices(scanID) }
            // A different account must not see the previous one's servers or devices.
            .onChange(of: app.accountToken) { _, _ in dismiss() }
        }
        // On the stack, not the form: opening the device list must not cancel anything.
        .onDisappear { loading?.cancel(); loading = nil; serverToken = "" }
    }

    private var otherDevices: [TailscaleDirectory.Device] {
        let matchedHosts = Set(matches.compactMap { $0.url.host })
        return (devices ?? []).filter { !matchedHosts.contains($0.address) }
    }

    private var tailnet: some View {
        Section {
            ForEach(matches) { match in
                Button { connect(match.url.absoluteString, expectedID: match.serverID) } label: {
                    row(icon: "server.rack", title: match.name,
                        subtitle: "Plex · \(match.url.host ?? ""):\(String(match.url.port ?? 32400))",
                        active: app.isOnline && app.api?.baseURL == match.url)
                }
                .accessibilityIdentifier("tailscale-server-\(match.serverID)")
            }
            if matches.isEmpty {
                HStack(spacing: 12) {
                    if scanning { ProgressView() }
                    Text(scanning ? "Looking for Plex servers…" : "No matching servers found").foregroundStyle(.secondary)
                }
            }
            Button { scanID += 1 } label: { Label("Refresh Server List", systemImage: "arrow.clockwise") }
                .disabled(scanning)
                .accessibilityIdentifier("plex-refresh")
        } header: {
            Text("Plex Servers on Tailscale")
        } footer: {
            Text("Connect Tailscale on this device, then choose a server to use its Tailscale address. If yours isn’t listed, enter the name shown in Tailscale above.")
        }
    }

    private var directory: some View {
        Section {
            if loadingDevices {
                HStack(spacing: 12) {
                    ProgressView()
                    Text("Loading Tailscale devices…").foregroundStyle(.secondary)
                }
            } else if devices == nil {
                if let directoryError { Text(directoryError).foregroundStyle(.red) }
                NavigationLink {
                    TailscaleDeviceListView { devices = $0; deviceTicket = scanID; directoryError = nil }
                } label: {
                    Label("Load Tailscale Device List", systemImage: "list.bullet")
                }
                .accessibilityIdentifier("tailscale-list")
            }
            if hasSavedClient {
                Button("Forget Tailscale Credentials", role: .destructive) { forgetClient() }
                    .accessibilityIdentifier("tailscale-forget")
            }
        } footer: {
            Text("Optional. Requires read-only access to your Tailscale device list. LotsOfMedia has no affiliation with or endorsement from Tailscale Inc.")
        }
    }

    private func row(icon: String, title: String, subtitle: String, active: Bool) -> some View {
        HStack {
            Image(systemName: icon)
            VStack(alignment: .leading) {
                Text(title).foregroundStyle(.primary)
                Text(subtitle).font(.caption).foregroundStyle(.secondary)
            }
            Spacer()
            if active { Image(systemName: "checkmark").foregroundStyle(Cinema.accent).accessibilityLabel("Connected") }
        }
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
            matches = [.init(name: "Living Room NAS", url: URL(string: "http://100.80.0.2:32400")!, serverID: "sample")]
            devices = [.init(name: "office-mac", address: "100.80.0.9")]
            hasSavedClient = true
            return
        }
        #endif
        if ticket != 0 {
            message = nil
            if app.isSignedIn {
                let before = Set(app.servers.map(\.id))
                let refreshed = await app.refreshServers()
                guard !Task.isCancelled, ticket == scanID else { return }
                let added = app.servers.filter { !before.contains($0.id) }.count
                if !refreshed { message = "Couldn’t refresh Plex. Checking saved servers." }
                else if added > 0 { message = "Added \(added) Plex server\(added == 1 ? "" : "s") to your list." }
            }
        }
        matches = []
        await PlexDiscovery.scan(servers: app.servers) { match in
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
                try await app.addPlexServer(address: value, token: token, expectedID: expectedID)
                dismiss()
            } catch {
                guard !Task.isCancelled else { return }
                // Leave a chosen device's address in the field, so a token or port can be added.
                if token == nil { address = value; serverToken = "" }
                if let issue = error as? PlexError {
                    message = issue.localizedDescription
                } else if PlexRoute.isTailscaleEntry(value) {
                    message = "Plex didn’t answer. Check Tailscale and the server port."
                } else {
                    message = error.localizedDescription
                }
            }
        }
    }
}

/// Enter an OAuth client for a read-only look at the tailnet's devices. It is saved once it works.
private struct TailscaleDeviceListView: View {
    @Environment(\.dismiss) private var dismiss
    let didLoad: ([TailscaleDirectory.Device]) -> Void
    @State private var clientID = ""
    @State private var secret = ""
    @State private var request: Task<Void, Never>?
    @State private var message: String?

    var body: some View {
        Form {
            Section {
                TextField("OAuth client ID", text: $clientID)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                SecureField("OAuth client secret", text: $secret)
            } header: {
                Text("Tailscale OAuth client")
            } footer: {
                Text("Create a Tailscale OAuth client with only the Devices Core read permission (devices:core:read).")
            }
            if let message {
                Section { Text(message).foregroundStyle(.red) }
            }
            Section {
                Button { load() } label: {
                    HStack {
                        Text(request == nil ? "Load Devices" : "Loading…")
                        if request != nil { Spacer(); ProgressView() }
                    }
                }
                .disabled(clientID.isEmpty || secret.isEmpty || request != nil)
                Link("Setup instructions on tailscale.com", destination: URL(string: "https://tailscale.com/docs/features/oauth-clients")!)
            } footer: {
                Text("Only Tailscale receives these credentials. LotsOfMedia saves them in this device’s Keychain so you don’t need to enter them again. You can remove them at any time in Add Plex Server.")
            }
        }
        .pageTitle("Tailscale Device List")
        .navigationBarTitleDisplayMode(.inline)
        .onDisappear { request?.cancel(); secret = ""; clientID = "" }
    }

    private func load() {
        message = nil
        request = Task { @MainActor in
            defer { request = nil; secret = "" }
            do {
                let devices = try await TailscaleDirectory.devices(clientID: clientID, secret: secret)
                try Task.checkCancellation()
                TailscaleDirectory.saved = .init(clientID: clientID, secret: secret)
                if devices.isEmpty { message = "No authorized devices with Tailscale IPv4 addresses were found." }
                else { didLoad(devices); dismiss() }
            } catch {
                if !Task.isCancelled { message = error.localizedDescription }
            }
        }
    }
}
