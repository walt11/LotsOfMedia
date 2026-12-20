package net.jwalter.lotsofmedia.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.app.ConnectionStatus
import net.jwalter.lotsofmedia.downloads.DownloadManager
import net.jwalter.lotsofmedia.downloads.DownloadQuality
import net.jwalter.lotsofmedia.playback.StreamingQuality
import net.jwalter.lotsofmedia.plex.Fmt
import net.jwalter.lotsofmedia.plex.PlexClient
import net.jwalter.lotsofmedia.plex.PlexHomeUser
import net.jwalter.lotsofmedia.plex.PlexRoute
import java.net.URI

private const val PRIVACY_URL = "https://walt11.github.io/LotsOfMedia/privacy-policy.html"
private const val SUPPORT_URL = "https://walt11.github.io/LotsOfMedia/support.html"

/** A row that opens a menu of choices, like an iOS Picker in a Form. */
@Composable
fun <T> FormPicker(title: String, value: T, options: List<T>, label: (T) -> String, onPick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    androidx.compose.foundation.layout.Box {
        FormRow(title, value = label(value), onClick = { open = true })
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { o -> DropdownMenuItem(text = { Text(label(o) + if (o == value) "  ✓" else "") }, onClick = { open = false; onPick(o) }) }
        }
    }
}

@Composable
fun SettingsScreen() {
    val nav = LocalNavigator.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var confirmSignOut by remember { mutableStateOf(false) }
    var confirmSwitch by remember { mutableStateOf(false) }
    var confirmDeleteAll by remember { mutableStateOf(false) }
    var showUsers by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { AppState.loadHomeUsers() }
    fun open(url: String) = context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))

    Column(Modifier.fillMaxSize()) {
        PageBar("Settings")
        Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 24.dp)) {
            FormSection("Account") {
                AppState.jellyfinUser?.let { FormRow("Jellyfin", value = it); FormDivider() }
                val user = AppState.user
                if (user != null) {
                    FormRow(if (AppState.jellyfinUser == null) "Signed in as" else "Plex account", value = user.title ?: user.username ?: user.email ?: "Plex user")
                    if (AppState.canSwitchUsers) { FormDivider(); FormRow("Switch Home User", icon = Icons.Default.People, color = Cinema.accent, onClick = { showUsers = true }) }
                } else if (AppState.isSignedIn) FormRow("Signed in", value = "Plex account")
                else if (AppState.jellyfinUser == null) FormRow("Not signed in (manual server)", color = Cinema.muted)
                FormDivider()
                FormRow(if (AppState.isSignedIn) "Sign In with Another Plex Account" else "Sign In with Plex", icon = Icons.Default.PersonAdd, color = Cinema.accent,
                    onClick = { confirmSwitch = true })
                if (AppState.isSignedIn) { FormDivider(); FormRow("Sign Out of Plex", color = MaterialTheme.colorScheme.error, onClick = { confirmSignOut = true }) }
            }
            FormSection("Server") {
                FormRow("Server", value = AppState.selectedServer?.name ?: "None", chevron = true, onClick = { nav.push(Route.Servers) })
                FormDivider()
                FormRow("Connection") {
                    when (val s = AppState.status) {
                        ConnectionStatus.Connected -> Text(
                            if (PlexRoute.isTailscaleIP(AppState.api?.baseUrl?.let { runCatching { URI(it).host }.getOrNull() })) "Tailscale IP"
                            else if (AppState.isLocalConnection) "Local" else "Remote", color = Cinema.accent)
                        ConnectionStatus.Connecting -> CircularProgressIndicator(color = Cinema.accent, modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        is ConnectionStatus.Failed -> Text("Unavailable", color = MaterialTheme.colorScheme.error)
                        ConnectionStatus.Idle -> Text("—", color = Cinema.muted)
                    }
                }
                AppState.api?.baseUrl?.let { runCatching { URI(it).host }.getOrNull() }?.let { FormDivider(); FormRow("Address", value = it) }
                FormDivider()
                FormRow("Reconnect", color = Cinema.accent, onClick = { scope.launch { AppState.connect() } })
            }
            FormSection("Playback", "Original plays files as they are when this device can. Lower qualities are converted by your server, which helps away from home.") {
                FormPicker("Streaming Quality", AppState.streamingQuality, StreamingQuality.entries, { it.label }) { AppState.setQuality(it) }
                FormDivider()
                FormRow("Music & Watch Preferences", chevron = true, onClick = { nav.push(Route.PlaybackPreferences) })
            }
            FormSection("Downloads", DownloadManager.defaultQuality.detail) {
                FormPicker("Download Quality", DownloadManager.defaultQuality, DownloadQuality.entries, { it.label }) { DownloadManager.setQuality(it) }
                FormDivider()
                FormToggle("Download Only on Wi-Fi", !DownloadManager.allowCellular) { DownloadManager.updateAllowCellular(!it) }
                FormDivider()
                FormPicker("Remove Watched Videos", DownloadManager.removeWatchedAfterDays, listOf(0, 1, 3, 7, 14, 30),
                    { when (it) { 0 -> "Never"; 1 -> "After 1 Day"; else -> "After $it Days" } }) { DownloadManager.updateRemoveWatchedAfterDays(it) }
                FormDivider()
                FormToggle("Download Only While Charging", DownloadManager.chargingOnly) { DownloadManager.updateChargingOnly(it) }
                FormDivider()
                FormPicker("Storage Limit", DownloadManager.storageCapGB, listOf(0, 5, 10, 25, 50, 100, 250, 500),
                    { if (it == 0) "No Limit" else "$it GB" }) { DownloadManager.updateStorageCapGB(it) }
                if (DownloadManager.storageCapGB > 0) {
                    FormDivider()
                    FormToggle("Remove Watched to Make Room", DownloadManager.freeSpaceWithWatched) { DownloadManager.updateFreeSpaceWithWatched(it) }
                }
                FormDivider()
                val smart = net.jwalter.lotsofmedia.downloads.SmartDownloads.all().size
                FormRow("Smart Downloads", value = if (smart == 0) "Off" else "$smart show${if (smart == 1) "" else "s"}", chevron = true,
                    onClick = { nav.push(Route.SmartDownloads) })
                FormDivider()
                FormRow("Storage Used", value = Fmt.bytes(DownloadManager.usedBytes()))
                FormDivider()
                FormRow("Delete All Downloads", color = MaterialTheme.colorScheme.error, enabled = DownloadManager.records.isNotEmpty(), onClick = { confirmDeleteAll = true })
            }
            SettingsBackupSection()
            FormSection {
                FormRow("Privacy Policy", color = Cinema.accent, onClick = { open(PRIVACY_URL) })
                FormDivider()
                FormRow("Support", color = Cinema.accent, onClick = { open(SUPPORT_URL) })
                FormDivider()
                FormRow("Acknowledgements", chevron = true, onClick = { nav.push(Route.Acknowledgements) })
            }
            Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("LotsOfMedia ${PlexClient.version} · Client ID ${PlexClient.identifier.take(8)}", color = Cinema.muted, style = MaterialTheme.typography.bodySmall)
                Text("© 2026 John Walter. All rights reserved.", color = Cinema.muted, style = MaterialTheme.typography.bodySmall)
                Text("Plex is a trademark of Plex, Inc. Tailscale is a trademark of Tailscale Inc. LotsOfMedia is independently developed and has no affiliation with or endorsement from Plex, Inc., the Jellyfin Project or Tailscale Inc.",
                    color = Cinema.muted, style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center)
            }
        }
    }
    if (showUsers) UserPickerDialog { showUsers = false }
    if (confirmSignOut) ConfirmDialog("Sign out? Downloads stay on this device.", null, "Sign Out", destructive = true, onDismiss = { confirmSignOut = false }) { AppState.signOut() }
    if (confirmSwitch) ConfirmDialog("Sign in with another Plex account?",
        "You'll be signed out of ${AppState.user?.title ?: AppState.user?.username ?: "this account"}, then Plex asks which account to use. Downloads stay on this device.",
        "Continue", onDismiss = { confirmSwitch = false }) { AppState.switchAccount() }
    if (confirmDeleteAll) ConfirmDialog("Delete all downloaded media?", null, "Delete All", destructive = true, onDismiss = { confirmDeleteAll = false }) { DownloadManager.deleteAll() }
}

@Composable
fun ConfirmDialog(title: String, message: String?, action: String, destructive: Boolean = false, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss, containerColor = Cinema.surface,
        title = { Text(title) }, text = message?.let { { Text(it) } },
        confirmButton = { TextButton(onClick = { onDismiss(); onConfirm() }) { Text(action, color = if (destructive) MaterialTheme.colorScheme.error else Cinema.accent) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", color = Cinema.accent) } },
    )
}

/** Every server this device knows; choose one, add one, or remove one. */
@Composable
fun ServersScreen() {
    val nav = LocalNavigator.current
    val scope = rememberCoroutineScope()
    var removing by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize()) {
        PageBar("Servers") {
            androidx.compose.material3.IconButton(onClick = { scope.launch { AppState.refreshServers() } }, enabled = !AppState.isRefreshingServers) {
                androidx.compose.material3.Icon(Icons.Default.Refresh, "Refresh", tint = Color.White)
            }
        }
        Column(Modifier.verticalScroll(rememberScrollState())) {
            FormSection(footer = "Long-press a server you added by address or Jellyfin to remove it.") {
                AppState.servers.forEachIndexed { i, s ->
                    if (i > 0) FormDivider()
                    val local = s.connections.firstOrNull { it.uri == net.jwalter.lotsofmedia.plex.ServerDirectory.endpointUri(s.id) }?.local
                    androidx.compose.foundation.layout.Box(Modifier.fillMaxWidth()) {
                        FormRow(s.name, s.kindLabel(local) + if (s.owned) "" else " · Shared", icon = Icons.Default.Dns, checked = s.id == AppState.selectedServerID, onClick = {
                            AppState.select(s.id); scope.launch { AppState.connect() }; nav.pop()
                        })
                        if (s.isManual || s.isJellyfin) TextButton(onClick = { removing = s.id }, modifier = Modifier.align(Alignment.CenterEnd).padding(end = 36.dp)) {
                            Text("Remove", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
                if (AppState.servers.isEmpty()) FormRow("No servers yet", color = Cinema.muted)
            }
            var jellyfin by remember { mutableStateOf(false) }
            FormSection {
                FormRow("Add Plex Server", icon = Icons.Default.Add, color = Cinema.accent, onClick = { nav.push(Route.AddServer) })
                FormDivider()
                FormRow("Add Jellyfin Server", icon = Icons.Default.Add, color = Cinema.accent, onClick = { jellyfin = true })
            }
            if (jellyfin) androidx.compose.ui.window.Dialog(onDismissRequest = { jellyfin = false },
                properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
                JellyfinSignInSheet(onClose = { jellyfin = false })
            }
        }
    }
    removing?.let { id ->
        ConfirmDialog("Remove ${AppState.servers.firstOrNull { it.id == id }?.name ?: "server"}?", "Its downloads stay on this device.", "Remove", true,
            onDismiss = { removing = null }) { AppState.removeServer(id) }
    }
}

/** Who's watching? Plex Home users, with a PIN for protected ones. */
@Composable
fun UserPickerDialog(onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var pinFor by remember { mutableStateOf<PlexHomeUser?>(null) }
    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }
    fun switch(u: PlexHomeUser, code: String?) {
        working = true; error = null
        scope.launch {
            try { AppState.switchUser(u, code); onClose() } catch (e: Exception) { error = e.message }
            working = false
        }
    }
    AlertDialog(
        onDismissRequest = onClose, containerColor = Cinema.surface,
        title = { Text(if (pinFor == null) "Who's Watching?" else "Enter PIN for ${pinFor!!.title}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val target = pinFor
                if (target == null) {
                    AppState.homeUsers.forEach { u ->
                        Row(Modifier.fillMaxWidth().clip(CircleShape).clickable(enabled = !working) {
                            if (u.isProtected && u.uuid != AppState.currentUserID) { pinFor = u; pin = "" } else if (u.uuid != AppState.currentUserID) switch(u, null) else onClose()
                        }.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            PlexImage(u.thumb, 80, 80, Modifier.size(40.dp).clip(CircleShape), icon = Icons.Default.Person)
                            Spacer(Modifier.width(12.dp))
                            Text(u.title, color = if (u.uuid == AppState.currentUserID) Cinema.accent else Color.White, modifier = Modifier.weight(1f))
                            if (u.isProtected) androidx.compose.material3.Icon(Icons.Default.Lock, "PIN protected", tint = Cinema.muted, modifier = Modifier.size(16.dp))
                        }
                    }
                } else {
                    OutlinedTextField(pin, { if (it.length <= 4 && it.all(Char::isDigit)) pin = it }, label = { Text("PIN") }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
                }
                if (working) CircularProgressIndicator(color = Cinema.accent, modifier = Modifier.size(20.dp).padding(top = 4.dp))
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            if (pinFor != null) TextButton(onClick = { switch(pinFor!!, pin) }, enabled = pin.length == 4 && !working) { Text("Switch", color = Cinema.accent) }
        },
        dismissButton = { TextButton(onClick = { if (pinFor != null) pinFor = null else onClose() }) { Text(if (pinFor != null) "Back" else "Cancel", color = Cinema.accent) } },
    )
}

@Composable
fun AcknowledgementsScreen() {
    val notices = listOf(
        "AndroidX Media3 (ExoPlayer)" to "Copyright The Android Open Source Project. Licensed under the Apache License, Version 2.0.",
        "Jetpack Compose and AndroidX" to "Copyright The Android Open Source Project. Licensed under the Apache License, Version 2.0.",
        "Kotlin and kotlinx libraries" to "Copyright JetBrains s.r.o. and Kotlin Programming Language contributors. Licensed under the Apache License, Version 2.0.",
        "OkHttp" to "Copyright Square, Inc. Licensed under the Apache License, Version 2.0.",
        "Coil" to "Copyright Coil Contributors. Licensed under the Apache License, Version 2.0.",
        "Plex" to "Plex is a trademark of Plex, Inc. LotsOfMedia is independently developed and has no affiliation with or endorsement from Plex, Inc.",
        "Jellyfin" to "Jellyfin is a project of the Jellyfin Project contributors. LotsOfMedia has no affiliation with or endorsement from the Jellyfin Project.",
        "Tailscale" to "Tailscale is a trademark of Tailscale Inc. LotsOfMedia has no affiliation with or endorsement from Tailscale Inc. The optional device list uses Tailscale's public API with credentials you provide.",
    )
    Column(Modifier.fillMaxSize()) {
        PageBar("Acknowledgements")
        Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 24.dp)) {
            notices.forEach { (t, body) -> FormSection(t) { Text(body, color = Color.White.copy(alpha = 0.85f), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(16.dp)) } }
            Text("Apache License 2.0: http://www.apache.org/licenses/LICENSE-2.0", color = Cinema.muted, style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(horizontal = 28.dp).height(40.dp))
        }
    }
}

/** Back up preferences, Favorites, Watch Later and Home layouts to a file, or restore one. */
@Composable
private fun SettingsBackupSection() {
    val context = androidx.compose.ui.platform.LocalContext.current
    var message by remember { mutableStateOf<String?>(null) }
    val create = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/json")) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        message = runCatching {
            context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(net.jwalter.lotsofmedia.support.SettingsTransfer.export().toByteArray()) }
            "Settings saved. Restore them from this file on another device."
        }.getOrElse { "Couldn't save the backup: ${it.message}" }
    }
    val open = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        message = runCatching {
            val text = context.contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() }
            val count = net.jwalter.lotsofmedia.support.SettingsTransfer.restore(text)
            "Restored $count setting${if (count == 1) "" else "s"}. Some take effect the next time the app opens."
        }.getOrElse { it.message ?: "Couldn't restore that file." }
    }
    FormSection("Backup", message ?: "Preferences, Favorites, Watch Later and Home layouts. Sign-ins and servers aren't included.") {
        FormRow("Back Up Settings", color = Cinema.accent, onClick = { create.launch("LotsOfMedia Settings.json") })
        FormDivider()
        FormRow("Restore Settings…", color = Cinema.accent, onClick = { open.launch(arrayOf("application/json", "application/octet-stream", "text/plain")) })
    }
}
