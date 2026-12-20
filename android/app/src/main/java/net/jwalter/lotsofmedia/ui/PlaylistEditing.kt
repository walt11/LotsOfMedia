package net.jwalter.lotsofmedia.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Photo
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.RemoveCircle
import androidx.compose.material.icons.filled.RemoveCircleOutline
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.app.MediaMode
import net.jwalter.lotsofmedia.plex.PlexDirectory
import net.jwalter.lotsofmedia.plex.PlexError
import net.jwalter.lotsofmedia.plex.PlexMetadata
import net.jwalter.lotsofmedia.plex.ServerDirectory
import net.jwalter.lotsofmedia.plex.movePlaylistEntry
import net.jwalter.lotsofmedia.plex.removePlaylistEntry
import net.jwalter.lotsofmedia.plex.renamePlaylist
import net.jwalter.lotsofmedia.plex.uploadPlaylistArtwork
import java.io.ByteArrayOutputStream

/** A full-screen form in a dialog, with Cancel and a confirm action in its bar. */
@Composable
fun FormDialog(title: String, action: String?, actionEnabled: Boolean, busy: Boolean, onDismiss: () -> Unit, onAction: () -> Unit,
               dismissLabel: String = "Cancel", content: @Composable () -> Unit) {
    Dialog(onDismissRequest = { if (!busy) onDismiss() }, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        Column(Modifier.fillMaxSize().background(Cinema.background).statusBarsPadding().navigationBarsPadding().imePadding()) {
            Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onDismiss, enabled = !busy) { Text(dismissLabel, color = Cinema.accent) }
                Text(title, color = Color.White, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (action != null) TextButton(onClick = onAction, enabled = actionEnabled && !busy) {
                    Text(action, color = if (actionEnabled && !busy) Cinema.accent else Cinema.muted, fontWeight = FontWeight.SemiBold)
                } else Spacer(Modifier.width(72.dp))
            }
            Box(Modifier.weight(1f)) { content() }
        }
    }
}

@Composable
fun FormHeader(text: String) {
    Text(text.uppercase(), color = Cinema.muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 6.dp))
}

/** Reads a picked image and shrinks it to at most 1200 px, as JPEG. */
private suspend fun loadArtwork(context: android.content.Context, uri: android.net.Uri): ByteArray = withContext(Dispatchers.IO) {
    val bitmap = context.contentResolver.openInputStream(uri)?.use(BitmapFactory::decodeStream)
        ?: throw PlexError.Unsupported("Couldn't read this image.")
    val scale = minOf(1f, 1200f / maxOf(bitmap.width, bitmap.height))
    val sized = if (scale < 1f) Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt(), (bitmap.height * scale).toInt(), true) else bitmap
    ByteArrayOutputStream().also { sized.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
}

/**
 * Rename a manual playlist, delete or reorder entries, and choose artwork. Duplicate songs keep
 * separate playlist entry IDs. Saving checks for changes made on another device first.
 */
@Composable
fun PlaylistEditorDialog(id: String, initialTitle: String, initialItems: List<PlexMetadata>, onSaved: () -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val source = remember { AppState.api }
    val jellyfin = source?.isJellyfin == true
    var title by remember { mutableStateOf(initialTitle) }
    var originalTitle by remember { mutableStateOf(initialTitle) }
    var original by remember { mutableStateOf(initialItems) }
    var items by remember { mutableStateOf(initialItems) }
    var artwork by remember { mutableStateOf<ByteArray?>(null) }
    var loadingArtwork by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch {
            loadingArtwork = true
            try { artwork = loadArtwork(context, uri) } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
            loadingArtwork = false
        }
    }

    suspend fun save() {
        val api = source
        if (api == null || api.serverID != AppState.api?.serverID || !ServerDirectory.authorizes(api)) {
            error = "The active server changed. Reopen the playlist to edit it."; return
        }
        if (original.any { it.playlistItemID == null }) { error = "This server did not provide playlist entry IDs. Refresh and try again."; return }
        saving = true
        try {
            val current = api.playlistItems(id)
            if (current.map { it.playlistItemID } != original.map { it.playlistItemID }) {
                error = "This playlist changed on another device. Close the editor and refresh before editing again."; return
            }
            if (title != originalTitle && !jellyfin) { api.renamePlaylist(id, title); originalTitle = title }
            val kept = items.mapNotNull { it.playlistItemID }.toSet()
            for (entry in original) if (entry.playlistItemID!! !in kept) api.removePlaylistEntry(id, entry.playlistItemID)
            val order = original.mapNotNull { it.playlistItemID }.filter { it in kept }.toMutableList()
            val target = items.mapNotNull { it.playlistItemID }
            if (order.size != target.size || order.toSet().size != order.size) throw PlexError.InvalidResponse
            target.forEachIndexed { index, entry ->
                if (order[index] != entry) {
                    val from = order.indexOf(entry)
                    if (from < 0 || !ServerDirectory.authorizes(api)) throw PlexError.InvalidResponse
                    api.movePlaylistEntry(id, entry, if (index > 0) order[index - 1] else null)
                    order.removeAt(from)
                    order.add(index, entry)
                }
            }
            artwork?.let { if (!jellyfin) api.uploadPlaylistArtwork(id, it) }
            val verified = api.playlistItems(id)
            if (verified.mapNotNull { it.playlistItemID } != target) throw PlexError.Unsupported("The server returned a different order. Refresh the playlist.")
            onSaved(); onDismiss()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Never treat another editor's additions as the baseline for pending removals.
            runCatching { api.playlistItems(id) }.getOrNull()?.let { refreshed ->
                if (refreshed.mapNotNull { it.playlistItemID }.toSet().all { it in original.mapNotNull { o -> o.playlistItemID }.toSet() }) original = refreshed
            }
            error = "Some changes may have saved. ${e.message ?: ""}".trim()
            onSaved()
        } finally {
            saving = false
        }
    }

    FormDialog("Edit Playlist", "Save", title.isNotBlank() && !loadingArtwork, saving, onDismiss, { scope.launch { save() } }) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            item { FormHeader("Playlist") }
            if (jellyfin) {
                item {
                    Column(Modifier.padding(horizontal = 16.dp)) {
                        Text(title, color = Color.White)
                        Text("Change the name and artwork in Jellyfin. You can reorder or remove items here.", color = Cinema.muted, fontSize = 13.sp)
                    }
                }
            } else {
                item {
                    OutlinedTextField(title, { title = it }, label = { Text("Name") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp))
                }
                item {
                    Row(Modifier.fillMaxWidth().clickable { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
                        .padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Photo, null, tint = Cinema.accent)
                        Spacer(Modifier.width(10.dp))
                        Text(if (artwork == null) "Choose Artwork" else "Artwork Selected", color = Cinema.accent)
                        if (loadingArtwork) { Spacer(Modifier.width(10.dp)); CircularProgressIndicator(color = Cinema.accent, strokeWidth = 2.dp, modifier = Modifier.size(16.dp)) }
                    }
                }
                artwork?.let { bytes ->
                    item {
                        val bmp = remember(bytes) { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }
                        if (bmp != null) Image(bmp, null, Modifier.padding(horizontal = 16.dp).height(100.dp).clip(RoundedCornerShape(8.dp)))
                    }
                }
            }
            item { FormHeader("Tracks / Videos") }
            itemsIndexed(items, key = { i, it -> (it.playlistItemID ?: it.ratingKey) + "#" + i }) { i, item ->
                Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { items = items.toMutableList().also { it.removeAt(i) } }) {
                        Icon(Icons.Default.RemoveCircle, "Remove ${item.title}", tint = Color(0xFFFF453A))
                    }
                    Column(Modifier.weight(1f)) {
                        Text(item.title, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        (item.grandparentTitle ?: item.parentTitle)?.let { Text(it, color = Cinema.muted, fontSize = 12.sp, maxLines = 1) }
                    }
                    IconButton(onClick = { items = items.toMutableList().also { java.util.Collections.swap(it, i, i - 1) } }, enabled = i > 0) {
                        Icon(Icons.Default.KeyboardArrowUp, "Move up", tint = if (i > 0) Color.White else Cinema.muted.copy(alpha = 0.4f))
                    }
                    IconButton(onClick = { items = items.toMutableList().also { java.util.Collections.swap(it, i, i + 1) } }, enabled = i < items.size - 1) {
                        Icon(Icons.Default.KeyboardArrowDown, "Move down", tint = if (i < items.size - 1) Color.White else Cinema.muted.copy(alpha = 0.4f))
                    }
                }
            }
            error?.let { item { Text(it, color = Color(0xFFFF6B6B), modifier = Modifier.padding(16.dp)) } }
            if (saving) item {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(color = Cinema.accent, strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(10.dp)); Text("Saving playlist…", color = Cinema.muted)
                }
            }
        }
    }
}

/**
 * New playlist: name, media type (from the current mode), a library, and items chosen from it.
 * Selections persist across pages and title filters.
 */
@Composable
fun CreatePlaylistDialog(mode: MediaMode, seedItems: List<PlexMetadata> = emptyList(), initialSection: PlexDirectory? = null, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val api = remember { AppState.api }
    val serverName = AppState.selectedServer?.name ?: "your server"
    val category = mode.playlistType
    var title by remember { mutableStateOf("") }
    var sections by remember { mutableStateOf<List<PlexDirectory>>(emptyList()) }
    var sectionID by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var candidates by remember { mutableStateOf<List<PlexMetadata>>(emptyList()) }
    var selected by remember { mutableStateOf(seedItems.filter(mode::includes)) }
    var offset by remember { mutableStateOf(0) }
    var hasMore by remember { mutableStateOf(true) }
    var loadingPage by remember { mutableStateOf(false) }
    var loadingLibraries by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var created by remember { mutableStateOf<PlexMetadata?>(null) }
    var generation by remember { mutableStateOf(0) }
    val available = sections.filter { if (category == "audio") it.type == "artist" else it.type in setOf("movie", "show") }
    val current = sections.firstOrNull { it.key == sectionID }

    suspend fun loadLibraries() {
        loadingLibraries = true
        if (api == null) { error = "Connect to your server to choose media."; loadingLibraries = false; return }
        try {
            sections = api.sections()
            val ok = sections.filter { if (category == "audio") it.type == "artist" else it.type in setOf("movie", "show") }
            sectionID = ok.firstOrNull { it.key == initialSection?.key }?.key ?: ok.firstOrNull()?.key ?: ""
            error = null
        } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
        loadingLibraries = false
    }
    suspend fun loadMore() {
        val section = current ?: return
        if (!hasMore || api == null || loadingPage) return
        val gen = generation
        loadingPage = true
        val type = when (section.type) { "artist" -> "10"; "show" -> "4"; else -> "1" }
        val filters = mutableListOf("type" to type, "sort" to "titleSort")
        query.trim().takeIf { it.isNotEmpty() }?.let { filters += "title" to it }
        try {
            val page = api.page("/library/sections/${section.key}/all", offset, 60, filters)
            if (gen == generation) {
                val seen = candidates.map { it.ratingKey }.toMutableSet()
                candidates = candidates + page.metadata.filter { seen.add(it.ratingKey) }
                offset += page.metadata.size
                hasMore = page.metadata.isNotEmpty() && (page.totalSize?.let { offset < it } ?: (page.metadata.size == 60))
                error = null
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { if (gen == generation) error = e.message }
        if (gen == generation) loadingPage = false
    }
    LaunchedEffect(Unit) { loadLibraries() }
    LaunchedEffect(sectionID, query) {
        generation++; loadingPage = false
        offset = 0; candidates = emptyList(); hasMore = true; error = null
        delay(250)
        loadMore()
    }
    fun toggle(item: PlexMetadata) {
        selected = if (selected.any { it.ratingKey == item.ratingKey }) selected.filter { it.ratingKey != item.ratingKey } else selected + item
    }

    val done = created
    FormDialog("New Playlist", if (done == null) "Create" else null, title.isNotBlank() && selected.isNotEmpty() && api != null, saving, onDismiss, {
        scope.launch {
            val a = api ?: return@launch
            saving = true
            try { created = a.createPlaylist(title.trim(), category, selected); AppState.libraryChanged(); error = null }
            catch (e: CancellationException) { throw e } catch (e: Exception) { error = "Couldn't create the playlist: ${e.message}" }
            saving = false
        }
    }, dismissLabel = if (done == null) "Cancel" else "Close") {
        if (done != null) {
            EmptyState("Playlist Created", Icons.Default.CheckCircle, "“${done.title}” is saved to $serverName with ${selected.size} items.",
                Modifier.padding(top = 80.dp)) { PlayButton("Done", onDismiss) }
            return@FormDialog
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            item { FormHeader("Playlist") }
            item {
                OutlinedTextField(title, { title = it }, label = { Text("Playlist name") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp))
            }
            item {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Text("Media", color = Color.White, modifier = Modifier.weight(1f))
                    Text(if (mode == MediaMode.MUSIC) "Music" else "Videos", color = Cinema.muted)
                }
            }
            if (available.isNotEmpty()) item {
                FormPicker("Library", available.firstOrNull { it.key == sectionID } ?: available.first(), available, { it.title }) { sectionID = it.key }
            }
            if (selected.isNotEmpty()) {
                item { FormHeader("Selected · ${selected.size}") }
                items(selected, key = { "s" + it.ratingKey }) { item ->
                    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(item.title, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            item.grandparentTitle?.let { Text(it, color = Cinema.muted, fontSize = 12.sp) }
                        }
                        IconButton(onClick = { toggle(item) }) { Icon(Icons.Default.RemoveCircleOutline, "Remove ${item.title}", tint = Cinema.accent) }
                    }
                }
            }
            item { FormHeader(if (category == "audio") "Choose Songs" else "Choose Videos") }
            item {
                OutlinedTextField(query, { query = it }, placeholder = { Text("Filter by title") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp))
            }
            if (!loadingLibraries && available.isEmpty()) item {
                Text("No compatible libraries are available on this server.", color = Cinema.muted, modifier = Modifier.padding(16.dp))
            }
            items(candidates, key = { "c" + it.ratingKey }) { item ->
                val on = selected.any { it.ratingKey == item.ratingKey }
                Row(Modifier.fillMaxWidth().clickable { toggle(item) }.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (on) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked, if (on) "Deselect" else "Select",
                        tint = if (on) Cinema.accent else Cinema.muted)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(item.title, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val sub = listOfNotNull(item.grandparentTitle, item.parentTitle).joinToString(" · ")
                        if (sub.isNotEmpty()) Text(sub, color = Cinema.muted, fontSize = 12.sp, maxLines = 1)
                    }
                }
            }
            if (loadingLibraries || loadingPage) item {
                Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = Cinema.accent, strokeWidth = 2.dp, modifier = Modifier.size(22.dp))
                }
            }
            if (hasMore && !loadingPage && current != null && candidates.isNotEmpty()) item {
                TextButton(onClick = { scope.launch { loadMore() } }, modifier = Modifier.padding(horizontal = 8.dp)) { Text("Load More", color = Cinema.accent) }
            }
            if (candidates.isEmpty() && !loadingPage && !loadingLibraries && error == null && current != null) item {
                Text("No matching items.", color = Cinema.muted, modifier = Modifier.padding(16.dp))
            }
            error?.let { e ->
                item {
                    Column(Modifier.padding(16.dp)) {
                        Text(e, color = Color(0xFFFF6B6B))
                        TextButton(onClick = { scope.launch { if (sections.isEmpty()) loadLibraries() else loadMore() } }) { Text("Retry Loading", color = Cinema.accent) }
                    }
                }
            }
            if (api == null) item { Text("Connect to your server to create a playlist.", color = Cinema.muted, modifier = Modifier.padding(16.dp)) }
            if (saving) item {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(color = Cinema.accent, strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(10.dp)); Text("Creating playlist…", color = Cinema.muted)
                }
            }
        }
    }
}
