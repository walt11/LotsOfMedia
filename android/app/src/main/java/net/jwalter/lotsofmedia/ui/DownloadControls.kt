package net.jwalter.lotsofmedia.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.outlined.ArrowCircleDown
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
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
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import net.jwalter.lotsofmedia.plex.Fmt
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.downloads.DownloadManager
import net.jwalter.lotsofmedia.downloads.DownloadQuality
import net.jwalter.lotsofmedia.downloads.DownloadRecord
import net.jwalter.lotsofmedia.plex.Kind
import net.jwalter.lotsofmedia.plex.PlexMetadata

/** Download, or the state of the download with its actions; groups (shows, albums) download everything inside. */
@Composable
fun DownloadButton(item: PlexMetadata) {
    val sid = AppState.selectedServerID ?: return
    var menu by remember { mutableStateOf(false) }
    var options by remember { mutableStateOf(false) }
    val rec = if (item.isLeaf) DownloadManager.record(sid, item.ratingKey) else null
    val group = if (!item.isLeaf) DownloadManager.recordsUnder(item, sid) else emptyList()
    Box {
        Box(Modifier.size(48.dp).clip(CircleShape).background(Cinema.glass).border(1.dp, Cinema.border, CircleShape)
            .clickable { if (rec != null || group.isNotEmpty()) menu = true else options = true }, contentAlignment = Alignment.Center) {
            when {
                rec != null -> DownloadStateIcon(rec)
                group.isNotEmpty() -> {
                    val done = group.all { it.state == DownloadRecord.State.COMPLETED }
                    if (done) Icon(Icons.Default.CheckCircle, "Downloaded", tint = Cinema.accent, modifier = Modifier.size(22.dp))
                    else CircularProgressIndicator(color = Cinema.accent, strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
                }
                else -> Icon(Icons.Outlined.ArrowCircleDown, "Download", tint = Color.White, modifier = Modifier.size(24.dp))
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            if (rec != null) when (rec.state) {
                DownloadRecord.State.COMPLETED -> DropdownMenuItem(text = { Text("Remove Download", color = MaterialTheme.colorScheme.error) },
                    onClick = { menu = false; DownloadManager.delete(rec.id) })
                DownloadRecord.State.PAUSED, DownloadRecord.State.FAILED -> {
                    DropdownMenuItem(text = { Text("Resume Download") }, onClick = { menu = false; DownloadManager.resume(rec.id) })
                    DropdownMenuItem(text = { Text("Cancel Download", color = MaterialTheme.colorScheme.error) }, onClick = { menu = false; DownloadManager.delete(rec.id) })
                }
                else -> {
                    DropdownMenuItem(text = { Text("Pause Download") }, onClick = { menu = false; DownloadManager.pause(rec.id) })
                    DropdownMenuItem(text = { Text("Cancel Download", color = MaterialTheme.colorScheme.error) }, onClick = { menu = false; DownloadManager.delete(rec.id) })
                }
            } else {
                val n = group.size
                DropdownMenuItem(text = { Text("Download More…") }, onClick = { menu = false; options = true })
                DropdownMenuItem(text = { Text("Remove $n Download${if (n == 1) "" else "s"}", color = MaterialTheme.colorScheme.error) },
                    onClick = { menu = false; DownloadManager.deleteMany(group.map { it.id }) })
            }
        }
    }
    if (options) DownloadOptionsDialog(item) { options = false }
}

@Composable
fun DownloadStateIcon(rec: DownloadRecord, size: Int = 22) {
    when (rec.state) {
        DownloadRecord.State.COMPLETED -> Icon(Icons.Default.CheckCircle, "Downloaded", tint = Cinema.accent, modifier = Modifier.size(size.dp))
        DownloadRecord.State.FAILED -> Icon(Icons.Default.Error, "Download failed", tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(size.dp))
        DownloadRecord.State.PAUSED -> Icon(Icons.Default.PauseCircle, "Download paused", tint = Cinema.muted, modifier = Modifier.size(size.dp))
        DownloadRecord.State.DOWNLOADING -> CircularProgressIndicator(progress = { rec.fraction.toFloat().coerceAtLeast(0.02f) }, color = Cinema.accent,
            trackColor = Color.White.copy(alpha = 0.2f), strokeWidth = 3.dp, modifier = Modifier.size((size - 2).dp))
        DownloadRecord.State.PREPARING -> CircularProgressIndicator(progress = { ((rec.conversionProgress ?: 0.0) / 100).toFloat().coerceAtLeast(0.02f) },
            color = Cinema.converting, trackColor = Color.White.copy(alpha = 0.2f), strokeWidth = 3.dp, modifier = Modifier.size((size - 2).dp))
        DownloadRecord.State.QUEUED -> CircularProgressIndicator(color = Cinema.accent, strokeWidth = 3.dp, modifier = Modifier.size((size - 2).dp))
    }
}

/** Quality (and Unwatched Only for shows and seasons) before a download starts. */
@Composable
fun DownloadOptionsDialog(item: PlexMetadata, onDismiss: () -> Unit) {
    val jellyfin = AppState.selectedServer?.isJellyfin == true
    val music = item.kind in setOf(Kind.TRACK, Kind.ALBUM, Kind.ARTIST) || item.playlistType == "audio"
    val choices = if (jellyfin || music) listOf(DownloadQuality.ORIGINAL) else DownloadQuality.entries
    var quality by remember { mutableStateOf(if (DownloadManager.defaultQuality in choices) DownloadManager.defaultQuality else DownloadQuality.ORIGINAL) }
    var unwatchedOnly by remember { mutableStateOf(false) }
    var metadata by remember { mutableStateOf<PlexMetadata?>(null) }
    var allLeaves by remember { mutableStateOf<List<PlexMetadata>?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val source = metadata ?: item
    val leaves = allLeaves?.filter { !unwatchedOnly || (it.viewCount ?: 0) == 0 }
    LaunchedEffect(item.ratingKey) {
        val api = AppState.api ?: return@LaunchedEffect
        if (!AppState.isOnline) return@LaunchedEffect
        loading = true
        try {
            if (item.isLeaf) metadata = api.metadata(item.ratingKey)
            else allLeaves = DownloadPlan.playableLeaves(item, api)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
            error = "Couldn't refresh media details. Available cached details are shown."
        }
        loading = false
    }
    AlertDialog(
        onDismissRequest = onDismiss, containerColor = Cinema.surface,
        title = { Text("Download Options") },
        text = {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(item.title, color = Color.White, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
                choices.forEach { q ->
                    Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).clickable { quality = q }.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(quality == q, { quality = q }, colors = RadioButtonDefaults.colors(selectedColor = Cinema.accent))
                        Text(q.label, color = Color.White)
                    }
                }
                if (item.kind == Kind.SHOW || item.kind == Kind.SEASON) {
                    Row(Modifier.fillMaxWidth().clickable { unwatchedOnly = !unwatchedOnly }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(unwatchedOnly, { unwatchedOnly = it }, colors = CheckboxDefaults.colors(checkedColor = Cinema.accent))
                        Text("Unwatched Only", color = Color.White)
                    }
                }
                @Composable fun info(label: String, value: String) {
                    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                        Text(label, color = Color.White, modifier = Modifier.weight(1f))
                        Text(value, color = Cinema.muted, textAlign = androidx.compose.ui.text.style.TextAlign.End)
                    }
                }
                if (leaves != null) {
                    info("Items", "${leaves.size}")
                    info("Total storage", DownloadPlan(leaves, quality).sizeLabel)
                } else info("File size", DownloadPlan.sizeLabel(source, quality))
                info("Available on device", Fmt.bytes(DownloadManager.freeBytes()))
                if (!music) info("Subtitles", if (!item.isLeaf) "Varies by episode" else source.primaryPart?.let { part ->
                    val streams = part.subtitleStreams
                    if (streams.isEmpty()) "None listed by server" else "${streams.size} listed · ${streams.count { it.isSidecarText }} external text"
                } ?: "Unknown")
                Text(when {
                    jellyfin -> "Jellyfin downloads keep the original file. Smaller converted downloads are available with Plex."
                    !music -> quality.detail
                    else -> ""
                }, color = Cinema.muted, style = MaterialTheme.typography.bodySmall)
                if (!item.isLeaf) Text(if (music) "Downloads every song." else if (unwatchedOnly) "Downloads unwatched items in this group." else "Downloads all playable items in this group.",
                    color = Color.White, style = MaterialTheme.typography.bodySmall)
                if (loading) Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
                    CircularProgressIndicator(color = Cinema.accent, strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(8.dp)); Text("Checking media details…", color = Cinema.muted, style = MaterialTheme.typography.bodySmall)
                }
                error?.let { Text(it, color = Cinema.muted, style = MaterialTheme.typography.bodySmall) }
                if (!AppState.isOnline) Text("Connect to your server to start a new download.", color = Cinema.muted, style = MaterialTheme.typography.bodySmall)
                if (!DownloadManager.allowCellular && AppState.isCellular) {
                    Text("Downloads wait for Wi-Fi (Settings › Download Only on Wi-Fi).", color = Color(0xFFFFC857), style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = AppState.isOnline && !loading && (item.isLeaf || leaves?.isNotEmpty() == true), onClick = {
                onDismiss()
                val l = leaves
                if (l != null) DownloadManager.enqueue(l, AppState.selectedServerID ?: "", quality) else DownloadManager.download(source, quality, unwatchedOnly)
            }) { Text("Download", color = Cinema.accent) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", color = Cinema.accent) } },
    )
}

/** Storage needed for a set of downloads: file sizes, or bitrate estimates for converted copies. */
class DownloadPlan(items: List<PlexMetadata>, quality: DownloadQuality) {
    val count: Int
    val knownBytes: Long
    val unknownCount: Int
    val estimated: Boolean

    init {
        val seen = mutableSetOf<String>()
        val unique = items.filter { seen.add(it.ratingKey) }   // duplicate playlist entries count once
        count = unique.size
        var sum = 0L; var unknown = 0; var est = false
        for (item in unique) {
            val effective = effectiveQuality(item, quality)
            val bitrate = effective.bitrate
            val duration = item.duration ?: 0
            if (item.kind != Kind.TRACK && bitrate != null && duration > 0) {
                sum += (bitrate.toLong() * 1000 * duration / 1000 / 8); est = true
            } else {
                val bytes = item.primaryPart?.size
                if (bytes != null && bytes >= 0) {
                    sum += bytes
                    val media = item.primaryMedia
                    if (media != null && item.kind != Kind.TRACK && !net.jwalter.lotsofmedia.playback.PlaybackDecider.canPlayOnDevice(media, item.kind)) est = true
                } else unknown++
            }
        }
        knownBytes = sum; unknownCount = unknown; estimated = est
    }

    val sizeLabel: String
        get() = when {
            count == 0 -> "No items"
            unknownCount == count -> "Size unavailable for $count items"
            else -> (if (estimated) "About " else "") + Fmt.bytes(knownBytes) + if (unknownCount > 0) " + $unknownCount unknown" else ""
        }

    companion object {
        /** Lower quality only applies when it's actually smaller than the file. */
        fun effectiveQuality(item: PlexMetadata, quality: DownloadQuality): DownloadQuality {
            val target = quality.bitrate ?: return DownloadQuality.ORIGINAL
            val source = item.primaryMedia?.bitrate ?: return quality
            return if (target < source) quality else DownloadQuality.ORIGINAL
        }

        fun sizeLabel(item: PlexMetadata, quality: DownloadQuality): String {
            if (!item.isLeaf) return "Calculated for each item"
            val bitrate = quality.bitrate
            val duration = item.duration ?: 0
            if (bitrate != null && duration > 0 && item.kind != Kind.TRACK) return "About " + Fmt.bytes(bitrate.toLong() * duration / 8) + " (estimate)"
            val size = item.primaryPart?.size ?: return "Unknown until download starts"
            val conversion = item.primaryMedia?.let { !net.jwalter.lotsofmedia.playback.PlaybackDecider.canPlayOnDevice(it, item.kind) } ?: false
            return Fmt.bytes(size) + if (conversion && item.kind != Kind.TRACK) " source; converted size varies" else ""
        }

        /** Every playable song or video inside an album, artist, show, season or playlist. */
        suspend fun playableLeaves(item: PlexMetadata, api: net.jwalter.lotsofmedia.plex.PlexServerApi): List<PlexMetadata> {
            if (item.isLeaf) return listOf(item)
            val list = if (item.kind == Kind.PLAYLIST) api.playlistItems(item.ratingKey) else api.allLeaves(item.ratingKey)
            return list.filter { it.kind == Kind.TRACK || it.isPlayableVideo }
        }
    }
}

/** Add an item to one of your playlists of the same kind, or a new one. */
@Composable
fun AddToPlaylistDialog(item: PlexMetadata, onDismiss: () -> Unit) = AddToPlaylistDialog(listOf(item), onDismiss)

/** Adds several items (songs or videos, not both) to a playlist. */
@Composable
fun AddToPlaylistDialog(selection: List<PlexMetadata>, onDismiss: () -> Unit) {
    val item = selection.first()
    val scope = rememberCoroutineScope()
    val audio = item.kind in setOf(Kind.TRACK, Kind.ALBUM, Kind.ARTIST)
    val type = if (audio) "audio" else "video"
    var playlists by remember { mutableStateOf<List<PlexMetadata>?>(null) }
    var newName by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        playlists = runCatching { AppState.api?.playlists().orEmpty().filter { it.playlistType == type && it.smart != true } }
            .getOrElse { error = it.message; emptyList() }
    }
    fun run(block: suspend () -> Unit) {
        working = true
        scope.launch {
            try { block(); onDismiss() } catch (e: Exception) { error = e.message }
            working = false
        }
    }
    suspend fun items(): List<PlexMetadata> = selection.flatMap { if (it.isLeaf) listOf(it) else AppState.api?.allLeaves(it.ratingKey).orEmpty() }
    AlertDialog(
        onDismissRequest = onDismiss, containerColor = Cinema.surface,
        title = { Text(if (selection.size > 1) "Add ${selection.size} Items to Playlist" else "Add to Playlist") },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(newName, { newName = it }, label = { Text("New Playlist") }, singleLine = true, modifier = Modifier.weight(1f))
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = { run { AppState.api?.createPlaylist(newName.trim(), type, items()); AppState.libraryChanged() } },
                        enabled = newName.isNotBlank() && !working) { Text("Create", color = Cinema.accent) }
                }
                val list = playlists
                if (list == null) CircularProgressIndicator(color = Cinema.accent, modifier = Modifier.padding(16.dp).size(24.dp))
                else list.forEach { p ->
                    Text(p.title, color = Color.White, modifier = Modifier.fillMaxWidth().clickable(enabled = !working) {
                        run { AppState.api?.addToPlaylist(p.ratingKey, items()); AppState.libraryChanged() }
                    }.padding(vertical = 12.dp))
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", color = Cinema.accent) } },
    )
}
