package net.jwalter.lotsofmedia.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Lan
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.plex.PlexDiscovery
import net.jwalter.lotsofmedia.plex.PlexError
import net.jwalter.lotsofmedia.plex.PlexRoute
import net.jwalter.lotsofmedia.plex.TailscaleDirectory
import java.net.URI

/** Add Plex Server as a page in a tab (from Settings). */
@Composable
fun AddPlexServerScreen() {
    val nav = LocalNavigator.current
    AddServerContent(onClose = { nav.pop() }, showBar = true)
}

/** Add Plex Server over the sign-in screen. */
@Composable
fun AddServerSheet(onClose: () -> Unit) {
    BackHandler { onClose() }
    CompositionLocalProviderNav { AddServerContent(onClose, showBar = true, closeAsBack = onClose) }
}

@Composable
private fun CompositionLocalProviderNav(content: @Composable () -> Unit) {
    androidx.compose.runtime.CompositionLocalProvider(LocalNavigator provides Navigator(), content = content)
}

/**
 * Adds a Plex server by address, or picks one of the account's servers found over Tailscale
 * (the Android counterpart of the iOS Add Plex Server screen).
 */
@Composable
private fun AddServerContent(onClose: () -> Unit, showBar: Boolean, closeAsBack: (() -> Unit)? = null) {
    val scope = rememberCoroutineScope()
    var address by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var devices by remember { mutableStateOf<List<TailscaleDirectory.Device>?>(null) }
    var hasSavedClient by remember { mutableStateOf(TailscaleDirectory.saved != null) }
    var loadingDevices by remember { mutableStateOf(false) }
    var directoryError by remember { mutableStateOf<String?>(null) }
    val matches = remember { mutableStateListOf<PlexDiscovery.Match>() }
    var scanID by remember { mutableIntStateOf(0) }
    var scanning by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf<Job?>(null) }
    var enteringClient by remember { mutableStateOf(false) }

    if (enteringClient) {
        TailscaleClientForm(onBack = { enteringClient = false }) { list ->
            devices = list; directoryError = null; hasSavedClient = true; enteringClient = false
        }
        return
    }

    LaunchedEffect(scanID) {
        scanning = true
        if (scanID != 0) {
            message = null
            if (AppState.isSignedIn) {
                val before = AppState.servers.map { it.id }.toSet()
                val refreshed = AppState.refreshServers()
                val added = AppState.servers.count { it.id !in before }
                message = when {
                    !refreshed -> "Couldn’t refresh Plex. Checking saved servers."
                    added > 0 -> "Added $added Plex server${if (added == 1) "" else "s"} to your list."
                    else -> null
                }
            }
        }
        matches.clear()
        PlexDiscovery.scan(AppState.servers) { matches.add(it) }
        scanning = false
    }
    LaunchedEffect(scanID) {
        val saved = TailscaleDirectory.saved
        hasSavedClient = saved != null
        if (saved == null) return@LaunchedEffect
        loadingDevices = true
        directoryError = null
        try {
            val list = TailscaleDirectory.devices(saved.clientID, saved.secret)
            if (TailscaleDirectory.saved == saved) devices = list
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            if (TailscaleDirectory.saved == saved) directoryError = e.message
        } finally { loadingDevices = false }
    }

    fun connect(value: String, withToken: String? = null, expectedID: String? = null) {
        if (loading != null) return
        message = null
        loading = scope.launch {
            try {
                AppState.addPlexServer(value, withToken, expectedID)
                onClose()
            } catch (e: CancellationException) {
            } catch (e: Exception) {
                if (withToken == null) { address = value; token = "" }
                message = when {
                    e is PlexError -> e.message
                    PlexRoute.isTailscaleEntry(value) -> "Plex didn’t answer. Check Tailscale and the server port."
                    else -> e.message ?: "Couldn't connect."
                }
            } finally { loading = null }
        }
    }

    Column(Modifier.fillMaxSize().background(Cinema.background)) {
        if (showBar) {
            if (closeAsBack != null) androidx.compose.runtime.CompositionLocalProvider(LocalNavigator provides object : NavigatorProxy(closeAsBack) {}) { PageBar("Add Plex Server") }
            else PageBar("Add Plex Server")
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).imePadding().navigationBarsPadding().padding(bottom = 24.dp)) {
            message?.let { FormSection { FormRow(it) } }
            FormSection("Add by address", "Enter an IP address, a web address or a Tailscale MagicDNS name. Plex uses port 32400 by default.") {
                FormField(address, { address = it }, "Server address or name", keyboard = KeyboardType.Uri)
                FormDivider()
                FormField(token, { token = it }, "X-Plex-Token (optional if signed in)", secret = true)
                FormDivider()
                FormRow(if (loading == null) "Connect" else "Checking Plex…", color = Cinema.accent, enabled = address.isNotBlank() && loading == null,
                    onClick = { connect(address, token) }) {
                    if (loading != null) CircularProgressIndicator(color = Cinema.accent, modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                }
            }
            FormSection("Plex Servers on Tailscale",
                "Connect Tailscale on this device, then choose a server to use its Tailscale address. If yours isn’t listed, enter the name shown in Tailscale above.") {
                matches.forEach { m ->
                    val uri = URI(m.url)
                    val active = AppState.isOnline && AppState.api?.baseUrl == m.url
                    FormRow(m.name, "Plex · ${uri.host}:${if (uri.port == -1) 32400 else uri.port}", icon = Icons.Default.Dns, checked = active,
                        onClick = { connect(m.url, expectedID = m.serverID) })
                    FormDivider()
                }
                if (matches.isEmpty()) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (scanning) { CircularProgressIndicator(color = Cinema.accent, modifier = Modifier.size(18.dp), strokeWidth = 2.dp); Spacer(Modifier.width(12.dp)) }
                        Text(if (scanning) "Looking for Plex servers…" else "No matching servers found", color = Cinema.muted)
                    }
                    FormDivider()
                }
                FormRow("Refresh Server List", icon = Icons.Default.Refresh, color = Cinema.accent, enabled = !scanning, onClick = { scanID++ })
            }
            val matchedHosts = matches.mapNotNull { runCatching { URI(it.url).host }.getOrNull() }.toSet()
            val others = devices.orEmpty().filter { it.address !in matchedHosts }
            if (others.isNotEmpty()) {
                FormSection("Other Devices", "Choose a device to check it for Plex.") {
                    others.forEachIndexed { i, d ->
                        if (i > 0) FormDivider()
                        FormRow(d.name, d.address, icon = Icons.Default.Lan, onClick = { connect(d.address) })
                    }
                }
            }
            FormSection(footer = "Optional. Requires read-only access to your Tailscale device list. LotsOfMedia has no affiliation with or endorsement from Tailscale Inc.") {
                if (loadingDevices) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(color = Cinema.accent, modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(12.dp)); Text("Loading Tailscale devices…", color = Cinema.muted)
                    }
                } else if (devices == null) {
                    directoryError?.let { FormRow(it, color = MaterialTheme.colorScheme.error) ; FormDivider() }
                    FormRow("Load Tailscale Device List", icon = Icons.AutoMirrored.Filled.List, chevron = true, onClick = { enteringClient = true })
                }
                if (hasSavedClient) {
                    FormDivider()
                    FormRow("Forget Tailscale Credentials", color = MaterialTheme.colorScheme.error, onClick = {
                        TailscaleDirectory.saved = null; hasSavedClient = false; devices = null; directoryError = null
                    })
                }
            }
        }
    }
}

/** Lets a PageBar's back arrow close an overlay instead of popping a tab. */
private open class NavigatorProxy(private val close: () -> Unit) : Navigator() {
    init { stack.add(Route.AddServer) }
    override fun pop(): Boolean { close(); return true }
}

/** Enter an OAuth client for a read-only look at the tailnet's devices. It is saved once it works. */
@Composable
private fun TailscaleClientForm(onBack: () -> Unit, didLoad: (List<TailscaleDirectory.Device>) -> Unit) {
    val scope = rememberCoroutineScope()
    var clientID by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var request by remember { mutableStateOf<Job?>(null) }
    BackHandler { request?.cancel(); onBack() }
    Column(Modifier.fillMaxSize().background(Cinema.background)) {
        androidx.compose.runtime.CompositionLocalProvider(LocalNavigator provides object : NavigatorProxy({ request?.cancel(); onBack() }) {}) {
            PageBar("Tailscale Devices")
        }
        Column(Modifier.verticalScroll(rememberScrollState()).imePadding()) {
            FormSection("Tailscale OAuth client", "Create a Tailscale OAuth client with only the Devices Core read permission (devices:core:read).") {
                FormField(clientID, { clientID = it }, "OAuth client ID")
                FormDivider()
                FormField(secret, { secret = it }, "OAuth client secret", secret = true)
            }
            message?.let { FormSection { FormRow(it, color = MaterialTheme.colorScheme.error) } }
            FormSection(footer = "Only Tailscale receives these credentials. LotsOfMedia saves them on this device, encrypted, so you don’t need to enter them again. You can remove them at any time in Add Plex Server.") {
                FormRow(if (request == null) "Load Devices" else "Loading…", color = Cinema.accent,
                    enabled = clientID.isNotBlank() && secret.isNotBlank() && request == null, onClick = {
                        message = null
                        request = scope.launch {
                            try {
                                val list = TailscaleDirectory.devices(clientID, secret)
                                TailscaleDirectory.saved = TailscaleDirectory.Credentials(clientID.trim(), secret.trim())
                                secret = ""
                                didLoad(list)
                            } catch (e: CancellationException) { throw e } catch (e: Exception) { message = e.message } finally { request = null }
                        }
                    }) {
                    if (request != null) CircularProgressIndicator(color = Cinema.accent, modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                }
            }
        }
    }
}
