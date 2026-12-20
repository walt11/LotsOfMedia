package net.jwalter.lotsofmedia.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DownloadForOffline
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.RemoveCircleOutline
import androidx.compose.material.icons.filled.WatchLater
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.downloads.DownloadManager
import net.jwalter.lotsofmedia.plex.Kind
import net.jwalter.lotsofmedia.plex.PlexMetadata
import net.jwalter.lotsofmedia.support.MediaPreferences

/** Multi-select for lists of songs and videos: rows become checkable and a bar of actions applies to everything selected. */
@Stable
class BulkSelection {
    var isActive by mutableStateOf(false)
    var ids by mutableStateOf<List<String>>(emptyList()); private set
    operator fun contains(id: String) = id in ids
    fun toggle(id: String) { ids = if (id in ids) ids - id else ids + id }
    fun set(all: List<String>) { ids = all }
    fun end() { isActive = false; ids = emptyList() }
    val count get() = ids.size
}

@Composable
fun rememberBulkSelection() = remember { BulkSelection() }

/** Wraps a row so that, while selecting, tapping toggles it instead of opening or playing it. */
@Composable
fun SelectableRow(id: String, selection: BulkSelection, content: @Composable () -> Unit) {
    if (!selection.isActive) { content(); return }
    val on = id in selection
    Row(Modifier.fillMaxWidth().clickable { selection.toggle(id) }.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(if (on) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked, if (on) "Selected" else "Not selected",
            tint = if (on) Cinema.accent else Cinema.muted)
        // The row underneath doesn't get taps while selecting.
        Box(Modifier.weight(1f)) {
            content()
            Box(Modifier.matchParentSize().clickable { selection.toggle(id) })
        }
    }
}

/** Select / Done, with Select All while selecting. For a page bar's actions. */
@Composable
fun BulkSelectButton(selection: BulkSelection, allIDs: List<String>) {
    var menu by remember { mutableStateOf(false) }
    if (selection.isActive) Box {
        TextButton(onClick = { menu = true }) { Text("Done", color = Cinema.accent, fontWeight = FontWeight.SemiBold) }
        DropdownMenu(menu, { menu = false }) {
            DropdownMenuItem(text = { Text(if (selection.count == allIDs.size) "Deselect All" else "Select All") }, onClick = {
                menu = false; selection.set(if (selection.count == allIDs.size) emptyList() else allIDs)
            })
            DropdownMenuItem(text = { Text("Done") }, onClick = { menu = false; selection.end() })
        }
    } else if (allIDs.isNotEmpty()) TextButton(onClick = { selection.isActive = true }) { Text("Select", color = Cinema.accent) }
}

/**
 * Actions for the selected items. `remove` is the context's own removal (from a playlist, say);
 * without it, Remove deletes downloads.
 */
@Composable
fun BulkActionBar(items: List<PlexMetadata>, removeLabel: String = "Remove", remove: ((List<PlexMetadata>) -> Unit)? = null,
                  onDone: (() -> Unit)? = null, finish: () -> Unit) {
    var addingToPlaylist by remember { mutableStateOf(false) }
    val sid = AppState.selectedServerID ?: ""
    val playable = items.filter { it.kind == Kind.TRACK || it.isPlayableVideo }
    val downloaded = items.mapNotNull { DownloadManager.record(sid, it.ratingKey) }
    val allFavorite = items.isNotEmpty() && items.all { MediaPreferences.isFavorite(it) }
    val videos = items.filter { it.isPlayableVideo || it.kind == Kind.SHOW || it.kind == Kind.SEASON }
    // Plex playlists hold either songs or videos, not both.
    val sameKind = playable.all { it.kind == Kind.TRACK } || playable.all { it.isPlayableVideo }
    Column(Modifier.fillMaxWidth().background(Cinema.surface).padding(top = 8.dp, bottom = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.fillMaxWidth()) {
            Text(if (items.isEmpty()) "Select items" else "${items.size} selected", color = Cinema.muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.align(Alignment.Center))
            if (onDone != null) TextButton(onClick = onDone, modifier = Modifier.align(Alignment.CenterEnd)) { Text("Done", color = Cinema.accent, fontWeight = FontWeight.SemiBold) }
        }
        Row(Modifier.fillMaxWidth()) {
            Action("Playlist", Icons.AutoMirrored.Filled.PlaylistAdd, playable.isEmpty() || !AppState.isOnline || !sameKind) { addingToPlaylist = true }
            Action(if (allFavorite) "Unfavorite" else "Favorite", if (allFavorite) Icons.Default.FavoriteBorder else Icons.Default.Favorite, items.isEmpty()) {
                items.filter { MediaPreferences.isFavorite(it) == allFavorite }.forEach { MediaPreferences.toggleFavorite(it) }
                finish()
            }
            if (videos.isNotEmpty()) Action("Later", Icons.Default.WatchLater, false) {
                videos.filter { !MediaPreferences.isInWatchLater(it) }.forEach { MediaPreferences.toggleWatchLater(it) }
                finish()
            }
            Action("Download", Icons.Default.DownloadForOffline, items.isEmpty() || !AppState.isOnline) {
                DownloadManager.enqueue(items.filter { it.isLeaf }, sid)
                items.filter { !it.isLeaf }.forEach { DownloadManager.download(it) }
                finish()
            }
            if (remove != null) Action(removeLabel, Icons.Default.RemoveCircleOutline, items.isEmpty(), destructive = true) { remove(items); finish() }
            else if (downloaded.isNotEmpty()) Action("Remove", Icons.Default.Delete, false, destructive = true) {
                DownloadManager.deleteMany(downloaded.map { it.id }); finish()
            }
        }
    }
    if (addingToPlaylist && playable.isNotEmpty()) AddToPlaylistDialog(playable) { addingToPlaylist = false; finish() }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.Action(title: String, icon: ImageVector, disabled: Boolean, destructive: Boolean = false, run: () -> Unit) {
    val color = if (destructive) Color(0xFFFF453A) else Cinema.accent
    Column(Modifier.weight(1f).heightIn(min = 48.dp).clickable(enabled = !disabled, onClick = run).alpha(if (disabled) 0.4f else 1f).padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(icon, null, tint = color)
        Spacer(Modifier.width(2.dp))
        Text(title, color = color, fontSize = 11.sp, fontWeight = FontWeight.Medium)
    }
}
