package net.jwalter.lotsofmedia.ui

import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DownloadForOffline
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.app.MediaMode
import net.jwalter.lotsofmedia.downloads.DownloadManager
import net.jwalter.lotsofmedia.downloads.DownloadRecord
import net.jwalter.lotsofmedia.playback.AudioPlayer
import net.jwalter.lotsofmedia.plex.Fmt
import net.jwalter.lotsofmedia.plex.Kind

@Composable
fun DownloadsScreen() {
    val mode = LocalMediaMode.current
    val all = DownloadManager.records.filter { it.isAudio == (mode == MediaMode.MUSIC) }
    val active = all.filter { it.state != DownloadRecord.State.COMPLETED }
    val done = all.filter { it.state == DownloadRecord.State.COMPLETED }
    val movies = done.filter { it.metadata.kind == Kind.MOVIE || it.metadata.kind == Kind.CLIP }
    val episodes = done.filter { it.metadata.kind == Kind.EPISODE }.groupBy { it.metadata.grandparentTitle ?: "TV" }
    val music = done.filter { it.isAudio }.groupBy { it.metadata.parentTitle ?: "Songs" }
    // Like iOS: one switch between what's ready and what's still on its way, opening on whichever has something.
    var showingQueue by rememberSaveable(mode) { mutableStateOf(done.isEmpty() && active.isNotEmpty()) }
    val readyLabel = "Ready Offline (${done.size})"
    val queueLabel = "In Progress (${active.size})"
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item { TabTitle("Downloads") }
        item {
            val used = DownloadManager.usedBytes()
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth().cardShape().padding(14.dp)) {
                Text(Fmt.bytes(used), color = Color.White, style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold))
                Text("downloaded · ${Fmt.bytes(DownloadManager.freeBytes())} free", color = Cinema.muted, style = MaterialTheme.typography.bodySmall)
                DownloadManager.waitingReason?.let { Text(it, color = Color(0xFFFFC857), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp)) }
            }
        }
        if (all.isEmpty()) item {
            EmptyState("No Downloads", Icons.Default.DownloadForOffline,
                if (mode == MediaMode.MUSIC) "Download albums, playlists and songs to listen offline." else "Download movies and shows to watch offline.")
        }
        if (all.isEmpty()) return@LazyColumn
        item {
            Box(Modifier.padding(top = 8.dp)) {
                PillPicker(listOf(readyLabel, queueLabel), if (showingQueue) queueLabel else readyLabel) { showingQueue = it == queueLabel }
            }
        }
        if (showingQueue) {
            if (active.isEmpty()) item { EmptyState("Queue Clear", Icons.Default.CheckCircle, "New downloads will appear here.") }
            else {
                item { SectionTitle("In Progress", Modifier.padding(top = 12.dp)) }
                items(active, key = { it.id }) { DownloadRow(it) }
            }
            return@LazyColumn
        }
        if (done.isEmpty()) item { EmptyState("Nothing Ready Yet", Icons.Default.DownloadForOffline, "Open In Progress to see your downloads.") }
        if (movies.isNotEmpty()) {
            item { SectionTitle("Movies & Videos", Modifier.padding(top = 12.dp)) }
            items(movies, key = { it.id }) { DownloadRow(it) }
        }
        episodes.forEach { (show, recs) ->
            item(key = "show-$show") { SectionTitle(show, Modifier.padding(top = 12.dp)) }
            items(recs.sortedWith(compareBy({ it.metadata.parentIndex ?: 0 }, { it.metadata.index ?: 0 })), key = { it.id }) { DownloadRow(it) }
        }
        music.forEach { (album, recs) ->
            item(key = "album-$album") { SectionTitle(album, Modifier.padding(top = 12.dp)) }
            items(recs.sortedBy { it.metadata.index ?: 0 }, key = { it.id }) { DownloadRow(it, recs) }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun DownloadRow(record: DownloadRecord, siblings: List<DownloadRecord> = emptyList()) {
    val nav = LocalNavigator.current
    var menu by remember { mutableStateOf(false) }
    val m = record.metadata
    val play = {
        if (record.state == DownloadRecord.State.COMPLETED) {
            if (record.isAudio) {
                val list = siblings.ifEmpty { listOf(record) }.filter { it.state == DownloadRecord.State.COMPLETED }
                AudioPlayer.play(list.map { it.metadata }, list.indexOf(record).coerceAtLeast(0), record.serverID)
            } else AppState.play(m, record.serverID)
        }
    }
    Row(Modifier.fillMaxWidth().combinedClickable(onClick = play, onLongClick = { menu = true }).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        val art = DownloadManager.artFile(record.id)
        Box(Modifier.width(if (record.isAudio) 48.dp else 56.dp).height(if (record.isAudio) 48.dp else 84.dp).clip(RoundedCornerShape(6.dp)).background(Cinema.placeholder)) {
            if (art.exists()) AsyncImage(art, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            else Icon(if (record.isAudio) Icons.Default.MusicNote else Icons.Default.DownloadForOffline, null, tint = Cinema.muted, modifier = Modifier.align(Alignment.Center))
            m.progress?.let { if (!record.isAudio) ProgressBar(it, Modifier.align(Alignment.BottomCenter)) }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(if (m.kind == Kind.EPISODE) "${m.subtitleLine}" else m.title, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val status = when (record.state) {
                DownloadRecord.State.COMPLETED -> listOfNotNull(if (m.kind == Kind.EPISODE) null else m.subtitleLine, record.totalBytes?.let(Fmt::bytes),
                    if (record.watched && !record.isAudio) "Watched" else null).joinToString(" · ")
                DownloadRecord.State.QUEUED -> "Waiting"
                DownloadRecord.State.PREPARING -> "Converting on server" + (record.conversionProgress?.let { " · ${it.toInt()}%" } ?: "")
                DownloadRecord.State.DOWNLOADING -> "${Fmt.bytes(record.receivedBytes)} of ${record.totalBytes?.let(Fmt::bytes) ?: "…"}"
                DownloadRecord.State.PAUSED -> "Paused"
                DownloadRecord.State.FAILED -> record.error ?: "Failed"
            }
            Text(status, color = if (record.state == DownloadRecord.State.FAILED) MaterialTheme.colorScheme.error else Cinema.muted,
                style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (record.state == DownloadRecord.State.DOWNLOADING) {
                LinearProgressIndicator(progress = { record.fraction.toFloat() }, color = Cinema.accent, trackColor = Cinema.placeholder,
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
            } else if (record.state == DownloadRecord.State.PREPARING) {
                LinearProgressIndicator(color = Cinema.converting, trackColor = Cinema.placeholder, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
            }
        }
        when (record.state) {
            DownloadRecord.State.DOWNLOADING, DownloadRecord.State.PREPARING, DownloadRecord.State.QUEUED ->
                IconButton(onClick = { DownloadManager.pause(record.id) }) { Icon(Icons.Default.Pause, "Pause", tint = Color.White) }
            DownloadRecord.State.PAUSED -> IconButton(onClick = { DownloadManager.resume(record.id) }) { Icon(Icons.Default.PlayArrow, "Resume", tint = Color.White) }
            DownloadRecord.State.FAILED -> IconButton(onClick = { DownloadManager.resume(record.id) }) { Icon(Icons.Default.ErrorOutline, "Try Again", tint = MaterialTheme.colorScheme.error) }
            else -> {}
        }
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "More", tint = Cinema.muted) }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                if (record.state == DownloadRecord.State.COMPLETED) DropdownMenuItem(text = { Text("Play") }, onClick = { menu = false; play() })
                if (AppState.selectedServerID == record.serverID) DropdownMenuItem(text = { Text("Details") }, onClick = { menu = false; nav.push(Route.Item(record.ratingKey, m.title)) })
                DropdownMenuItem(text = { Text(if (record.state == DownloadRecord.State.COMPLETED) "Remove Download" else "Cancel Download", color = MaterialTheme.colorScheme.error) },
                    onClick = { menu = false; DownloadManager.delete(record.id) })
            }
        }
    }
}
