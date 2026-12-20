package net.jwalter.lotsofmedia.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.SmartDisplay
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.plex.PlayerDiscovery
import net.jwalter.lotsofmedia.plex.PlexMetadata
import net.jwalter.lotsofmedia.plex.PlexPlayerTarget
import net.jwalter.lotsofmedia.plex.ServerDirectory
import net.jwalter.lotsofmedia.plex.handoff

private fun PlexPlayerTarget.icon(): ImageVector {
    val p = (product ?: name).lowercase()
    return when {
        "plexamp" in p -> Icons.Default.Speaker
        listOf("tv", "roku", "shield", "fire").any { it in p } -> Icons.Default.Tv
        listOf("web", "htpc", "desktop", "mac", "windows").any { it in p } -> Icons.Default.Computer
        else -> Icons.Default.SmartDisplay
    }
}

/**
 * "Play on Another Device": sends the current item and position to a Plex player. Local playback
 * pauses only after the player accepts; on failure the error shows and playback continues here.
 */
@Composable
fun HandoffDialog(item: PlexMetadata, serverID: String, positionMs: () -> Long, pauseLocal: () -> Unit, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var players by remember { mutableStateOf<List<PlexPlayerTarget>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var sendingTo by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(attempt) {
        loading = true
        val api = ServerDirectory.api(serverID)
        if (api == null) error = "Server unavailable." else {
            players = PlayerDiscovery.discover(api, AppState.accountToken)
            error = null
        }
        loading = false
    }
    AlertDialog(
        onDismissRequest = onDismiss, containerColor = Cinema.surface,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Play on Another Device", modifier = Modifier.weight(1f))
                IconButton(onClick = { attempt++ }, enabled = !loading) { Icon(Icons.Default.Refresh, "Look again", tint = Cinema.accent) }
            }
        },
        text = {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
                Text("CONTINUE ON A PLEX PLAYER", color = Cinema.muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                players.forEach { target ->
                    Row(Modifier.fillMaxWidth().clickable(enabled = sendingTo == null) {
                        scope.launch {
                            val api = ServerDirectory.api(serverID) ?: run { error = "Server unavailable."; return@launch }
                            sendingTo = target.id
                            try {
                                api.handoff(item, positionMs(), target)
                                pauseLocal()
                                onDismiss()
                            } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
                            sendingTo = null
                        }
                    }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(target.icon(), null, tint = Cinema.accent, modifier = Modifier.size(26.dp))
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(target.name, color = Color.White)
                            target.product?.let { Text(it, color = Cinema.muted, fontSize = 12.sp) }
                        }
                        if (sendingTo == target.id) CircularProgressIndicator(color = Cinema.accent, strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                    }
                }
                if (loading) Row(Modifier.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(color = Cinema.accent, strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(10.dp)); Text("Looking for Plex players…", color = Cinema.muted)
                } else if (players.isEmpty()) Column(Modifier.padding(vertical = 8.dp)) {
                    Text("No Plex players found", color = Color.White, fontWeight = FontWeight.SemiBold)
                    Text("Open Plex or Plexamp on the TV, computer or phone you want to use, make sure it's on the same Wi-Fi, then look again.",
                        color = Cinema.muted, fontSize = 12.sp)
                }
                error?.let { Text(it, color = Color(0xFFFF6B6B), modifier = Modifier.padding(top = 8.dp).background(Color.Transparent)) }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done", color = Cinema.accent) } },
    )
}
