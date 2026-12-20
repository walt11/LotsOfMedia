package net.jwalter.lotsofmedia.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccessTime
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.DownloadForOffline
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.LocalFireDepartment
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.outlined.Bedtime
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.app.MediaMode
import net.jwalter.lotsofmedia.playback.AudioPlayer
import net.jwalter.lotsofmedia.playback.StreamingQuality
import net.jwalter.lotsofmedia.plex.Fmt
import net.jwalter.lotsofmedia.plex.Kind
import net.jwalter.lotsofmedia.plex.PlexMetadata
import net.jwalter.lotsofmedia.support.MediaPreferences
import net.jwalter.lotsofmedia.support.MusicMix
import net.jwalter.lotsofmedia.support.MusicRadio
import net.jwalter.lotsofmedia.support.PlexWatchlist
import net.jwalter.lotsofmedia.support.SleepTimer
import java.text.DateFormat
import java.util.Date

// MARK: - Item menu additions

/** Favorites, Watch Later, Watchlist and Start Radio, shared by every item menu. */
@Composable
fun CollectionMenuItems(item: PlexMetadata, dismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val fav = MediaPreferences.isFavorite(item)
    DropdownMenuItem(text = { Text(if (fav) "Remove from Favorites" else "Add to Favorites") }, onClick = { dismiss(); MediaPreferences.toggleFavorite(item) })
    if (item.isPlayableVideo || item.kind == Kind.SHOW || item.kind == Kind.SEASON) {
        val later = MediaPreferences.isInWatchLater(item)
        DropdownMenuItem(text = { Text(if (later) "Remove from Watch Later" else "Add to Watch Later") }, onClick = { dismiss(); MediaPreferences.toggleWatchLater(item) })
        if (AppState.isSignedIn && PlexWatchlist.canAdd(item)) {
            val saved = PlexWatchlist.contains(item)
            val noun = if (item.kind == Kind.EPISODE || item.kind == Kind.SEASON) "Show " else ""
            DropdownMenuItem(text = { Text(if (saved) "Remove ${noun}from Watchlist" else "Add ${noun}to Watchlist") }, onClick = {
                dismiss()
                scope.launch { try { PlexWatchlist.toggle(item, AppState.accountToken) } catch (e: Exception) { AppState.actionError = e.message } }
            })
        }
    }
    if (item.kind == Kind.TRACK && AppState.isOnline) {
        DropdownMenuItem(text = { Text("Start Radio") }, onClick = { dismiss(); scope.launch { startRadio(item) } })
    }
}

suspend fun startRadio(seed: PlexMetadata) {
    val api = AppState.api ?: return
    try {
        val tracks = MusicRadio.tracks(seed, api)
        AudioPlayer.play(tracks, 0, api.serverID)
    } catch (e: Exception) { AppState.actionError = e.message }
}

// MARK: - Sleep timer

@Composable
fun SleepTimerButton(target: SleepTimer.Target, endLabel: String?, pause: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    val set = SleepTimer.isSet(target)
    Box {
        IconButton(onClick = { open = true }) {
            Icon(if (set) Icons.Filled.Bedtime else Icons.Outlined.Bedtime, "Sleep Timer", tint = if (set) Cinema.accent else Color.White)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (set) {
                val at = SleepTimer.deadline
                Text(if (at != null) "Stops at ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(at))}" else "Stops at end of current item",
                    color = Cinema.muted, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                DropdownMenuItem(text = { Text("Cancel Timer") }, onClick = { open = false; SleepTimer.cancel() })
            }
            listOf(15, 30, 45, 60, 90).forEach { m ->
                DropdownMenuItem(text = { Text("$m minutes") }, onClick = { open = false; SleepTimer.set(m, target, pause) })
            }
            endLabel?.let { DropdownMenuItem(text = { Text(it) }, onClick = { open = false; SleepTimer.finishItem(target, pause) }) }
        }
    }
}

// MARK: - Favorites

@Composable
fun FavoritesHomeSection() {
    val items = MediaPreferences.favorites(mode = LocalMediaMode.current)
    if (items.isNotEmpty()) HubRow("Favorites", items.take(12), more = Route.Favorites)
}

@Composable
fun FavoritesScreen() {
    val mode = LocalMediaMode.current
    val nav = LocalNavigator.current
    val items = MediaPreferences.favorites(mode = mode)
    val selection = rememberBulkSelection()
    Column(Modifier.fillMaxSize()) {
        PageBar("Favorites") { if (items.isNotEmpty()) BulkSelectButton(selection, items.map { it.ratingKey }) }
        if (items.isEmpty()) EmptyState("No Favorites Yet", Icons.Default.Favorite, "Add favorites from an item's menu.")
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 24.dp)) {
            items(items, key = { it.ratingKey }) { item ->
                SelectableRow(item.ratingKey, selection) {
                    if (item.kind == Kind.TRACK) TrackRow(item, null) { AudioPlayer.play(listOf(item), 0, AppState.selectedServerID ?: "") }
                    else ListRow(item) { nav.push(item.route()) }
                }
            }
        }
        if (selection.isActive) BulkActionBar(items.filter { it.ratingKey in selection }, "Remove",
            remove = { chosen -> chosen.forEach { if (MediaPreferences.isFavorite(it)) MediaPreferences.toggleFavorite(it) } }) { selection.end() }
    }
}

/** A poster, title and one line; long-press for the item menu. */
@Composable
fun ListRow(item: PlexMetadata, trailing: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Box {
        Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            val square = item.kind in setOf(Kind.ALBUM, Kind.ARTIST, Kind.TRACK, Kind.PLAYLIST)
            PlexImage(item.posterThumb, 120, if (square) 120 else 180, Modifier.width(48.dp).height(if (square) 48.dp else 72.dp).clip(RoundedCornerShape(6.dp)))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(item.displayTitle, color = Color.White, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold), maxLines = 2, overflow = TextOverflow.Ellipsis)
                val sub = if (item.kind == Kind.EPISODE) item.subtitleLine else item.year?.toString() ?: item.parentTitle
                sub?.let { Text(it, color = Cinema.muted, style = MaterialTheme.typography.bodySmall, maxLines = 1) }
                Fmt.remaining(item.duration, item.viewOffset)?.let { Text(it, color = Cinema.accent, style = MaterialTheme.typography.bodySmall) }
            }
            trailing?.invoke()
            IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "More", tint = Cinema.muted) }
        }
        Box(Modifier.align(Alignment.TopEnd)) { ItemMenu(item, menu) { menu = false } }
    }
}

// MARK: - Watch Later

@Composable
fun WatchLaterHomeSection() {
    val items = MediaPreferences.watchLater()
    LaunchedEffect(AppState.contentVersion) { MediaPreferences.refreshWatchLater() }
    if (items.isNotEmpty()) HubRow("Watch Later", items.take(12), more = Route.WatchLater)
}

@Composable
fun WatchLaterScreen() {
    val nav = LocalNavigator.current
    val items = MediaPreferences.watchLater()
    var menu by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    val selection = rememberBulkSelection()
    LaunchedEffect(AppState.contentVersion) { MediaPreferences.refreshWatchLater() }
    Column(Modifier.fillMaxSize()) {
        PageBar("Watch Later") {
            if (items.isNotEmpty() && !editing) BulkSelectButton(selection, items.map { it.ratingKey })
            if (!selection.isActive) Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "More", tint = Color.White) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Remove Watched Items" + if (MediaPreferences.watchLaterRemovesWatched) "  ✓" else "") },
                        onClick = { menu = false; MediaPreferences.watchLaterRemovesWatched = !MediaPreferences.watchLaterRemovesWatched })
                    if (items.isNotEmpty()) DropdownMenuItem(text = { Text(if (editing) "Done" else "Edit") }, onClick = { menu = false; editing = !editing })
                }
            }
        }
        if (items.isEmpty()) EmptyState("Nothing to Watch Later", Icons.Default.AccessTime, "Choose Add to Watch Later from a movie's or show's menu.")
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 24.dp)) {
            itemsIndexed(items, key = { _, it -> it.ratingKey }) { i, item ->
                SelectableRow(item.ratingKey, selection) { ListRow(item, trailing = if (editing) { {
                    IconButton(onClick = { MediaPreferences.setWatchLater(items.toMutableList().apply { add(i - 1, removeAt(i)) }) }, enabled = i > 0) {
                        Icon(Icons.Default.ArrowUpward, "Move Up", tint = Color.White) }
                    IconButton(onClick = { MediaPreferences.setWatchLater(items.toMutableList().apply { add(i + 1, removeAt(i)) }) }, enabled = i < items.lastIndex) {
                        Icon(Icons.Default.ArrowDownward, "Move Down", tint = Color.White) }
                    IconButton(onClick = { MediaPreferences.setWatchLater(items.filter { it.ratingKey != item.ratingKey }) }) {
                        Icon(Icons.Default.Close, "Remove", tint = MaterialTheme.colorScheme.error) }
                } } else null) { nav.push(item.route()) } }
            }
        }
        if (selection.isActive) BulkActionBar(items.filter { it.ratingKey in selection }, "Remove",
            remove = { chosen -> val gone = chosen.map { it.ratingKey }.toSet(); MediaPreferences.setWatchLater(items.filter { it.ratingKey !in gone }) }) { selection.end() }
    }
}

// MARK: - Watchlist (plex.tv)

@Composable
fun WatchlistScreen() {
    val nav = LocalNavigator.current
    val local = remember { mutableStateMapOf<String, PlexMetadata?>() }
    LaunchedEffect(AppState.accountToken, AppState.selectedServerID, AppState.contentVersion) {
        PlexWatchlist.refresh(AppState.accountToken)
        val api = AppState.browseAPI ?: return@LaunchedEffect
        for (entry in PlexWatchlist.items) {
            val key = PlexWatchlist.discoverKey(entry) ?: entry.ratingKey
            if (!local.containsKey(key)) local[key] = PlexWatchlist.localMatch(entry, api)
        }
    }
    Column(Modifier.fillMaxSize()) {
        PageBar("Watchlist")
        val items = PlexWatchlist.items
        when {
            items.isEmpty() && PlexWatchlist.isLoading -> LoadingBox()
            items.isEmpty() && PlexWatchlist.error != null -> EmptyState("Couldn't Load Watchlist", Icons.Default.CloudOff, PlexWatchlist.error ?: "")
            items.isEmpty() -> EmptyState("Your Watchlist Is Empty", Icons.Default.Bookmark,
                "Choose Add to Watchlist from a movie's or show's menu. Your Watchlist is shared with the other Plex apps.")
        }
        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
            items(items, key = { it.ratingKey }) { entry ->
                val key = PlexWatchlist.discoverKey(entry) ?: entry.ratingKey
                val checked = local.containsKey(key)
                val match = local[key]
                Row(Modifier.fillMaxWidth().alpha(if (checked && match == null) 0.6f else 1f).clickable(enabled = match != null) { match?.let { nav.push(it.route()) } }
                    .padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    coil.compose.AsyncImage(entry.thumb, null, contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                        modifier = Modifier.width(48.dp).height(72.dp).clip(RoundedCornerShape(6.dp)).background(Cinema.placeholder))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(entry.title, color = Color.White, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium), maxLines = 2)
                        Text(listOfNotNull(if (entry.kind == Kind.SHOW) "Show" else "Movie", entry.year?.toString()).joinToString(" · "),
                            color = Cinema.muted, style = MaterialTheme.typography.bodySmall)
                        if (checked) Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(if (match != null) Icons.Default.CheckCircle else Icons.Default.CloudOff, null,
                                tint = if (match != null) Color(0xFF34C759) else Cinema.muted, modifier = Modifier.size(12.dp))
                            Text(if (match != null) " On this server" else " Not on this server", color = if (match != null) Color(0xFF34C759) else Cinema.muted,
                                style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    val scope = rememberCoroutineScope()
                    IconButton(onClick = { scope.launch { try { PlexWatchlist.toggle(entry, AppState.accountToken) } catch (e: Exception) { AppState.actionError = e.message } } }) {
                        Icon(Icons.Default.Close, "Remove from Watchlist", tint = Cinema.muted)
                    }
                }
            }
        }
    }
}

// MARK: - Mixes

private fun mixIcon(mix: MusicMix): ImageVector = when (mix) {
    MusicMix.FAVORITES_NOT_RECENT -> Icons.Default.Favorite
    MusicMix.RECENTLY_ADDED -> Icons.Default.AutoAwesome
    MusicMix.DOWNLOADED -> Icons.Default.DownloadForOffline
    MusicMix.MOST_PLAYED -> Icons.Default.LocalFireDepartment
    MusicMix.REDISCOVER -> Icons.Default.History
}

@Composable
fun MixesHomeSection() {
    val nav = LocalNavigator.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionTitle("Mixes", Modifier.clickable { nav.push(Route.Mixes) })
        LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(MusicMix.entries) { mix ->
                Column(Modifier.width(160.dp).height(120.dp).clip(RoundedCornerShape(12.dp)).background(Cinema.glass).clickable { nav.push(Route.Mix(mix) ) }.padding(12.dp)) {
                    Icon(mixIcon(mix), null, tint = Cinema.accent, modifier = Modifier.size(26.dp))
                    Spacer(Modifier.weight(1f))
                    Text(mix.title, color = Color.White, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold), maxLines = 1)
                    Text(mix.subtitle, color = Cinema.muted, style = MaterialTheme.typography.labelSmall, maxLines = 2)
                }
            }
        }
    }
}

@Composable
fun MixesScreen() {
    val nav = LocalNavigator.current
    Column(Modifier.fillMaxSize()) {
        PageBar("Mixes")
        MusicMix.entries.forEach { mix ->
            Row(Modifier.fillMaxWidth().clickable { nav.push(Route.Mix(mix)) }.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(mixIcon(mix), null, tint = Cinema.accent)
                Spacer(Modifier.width(16.dp))
                Column {
                    Text(mix.title, color = Color.White, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold))
                    Text(mix.subtitle, color = Cinema.muted, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
fun MixScreen(mix: MusicMix) {
    var tracks by remember { mutableStateOf<List<PlexMetadata>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(AppState.contentVersion) {
        loading = true
        try { tracks = MusicMix.load(mix); error = null }
        catch (e: Exception) { error = if (mix.isOffline) e.message else "Connect to your server to build this mix, or open Downloaded Songs." }
        loading = false
    }
    val sid = AppState.selectedServerID ?: ""
    Column(Modifier.fillMaxSize()) {
        PageBar(mix.title)
        when {
            loading && tracks.isEmpty() -> LoadingBox()
            error != null && tracks.isEmpty() -> EmptyState("Couldn't Build Mix", Icons.Default.CloudOff, error ?: "")
            tracks.isEmpty() -> EmptyState("No Songs Yet", mixIcon(mix), mix.subtitle)
        }
        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
            if (tracks.isNotEmpty()) item {
                Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    PlayButton("Play", { AudioPlayer.play(tracks, 0, sid) }, Modifier.weight(1f))
                    QuickChip("Shuffle", Icons.Default.Shuffle) { AudioPlayer.playShuffled(tracks, sid) }
                }
            }
            itemsIndexed(tracks, key = { _, t -> t.ratingKey }) { i, t -> TrackRow(t, null) { AudioPlayer.play(tracks, i, sid) } }
        }
    }
}

// MARK: - Customize Home

@Composable
fun HomeCustomizeScreen() {
    val mode = LocalMediaMode.current
    val layout = MediaPreferences.layout(mode)
    Column(Modifier.fillMaxSize()) {
        PageBar("Customize ${mode.title}")
        Column(Modifier.verticalScroll(rememberScrollState())) {
            FormSection("Reorder with the arrows; toggle to show or hide") {
                layout.order.forEachIndexed { i, id ->
                    if (i > 0) FormDivider()
                    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(MediaPreferences.sectionTitle(id, mode), color = Color.White, modifier = Modifier.weight(1f))
                        IconButton(onClick = { MediaPreferences.setLayout(layout.copy(order = layout.order.toMutableList().apply { add(i - 1, removeAt(i)) }), mode) },
                            enabled = i > 0) { Icon(Icons.Default.ArrowUpward, "Move Up", tint = if (i > 0) Color.White else Cinema.muted) }
                        IconButton(onClick = { MediaPreferences.setLayout(layout.copy(order = layout.order.toMutableList().apply { add(i + 1, removeAt(i)) }), mode) },
                            enabled = i < layout.order.lastIndex) { Icon(Icons.Default.ArrowDownward, "Move Down", tint = if (i < layout.order.lastIndex) Color.White else Cinema.muted) }
                        Switch(id !in layout.hidden, { visible ->
                            MediaPreferences.setLayout(layout.copy(hidden = if (visible) layout.hidden - id else layout.hidden + id), mode)
                        }, colors = SwitchDefaults.colors(checkedTrackColor = Cinema.accent))
                    }
                }
            }
            FormSection { FormRow("Restore Default Layout", color = Cinema.accent, onClick = { MediaPreferences.resetLayout(mode) }) }
        }
    }
}

// MARK: - Playback preferences

@Composable
fun PlaybackPreferencesScreen() {
    Column(Modifier.fillMaxSize()) {
        PageBar("Playback Preferences")
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            FormSection("Music") {
                FormPicker("Streaming Quality", MediaPreferences.musicBitrate, listOf(0, 320, 192, 128), { if (it == 0) "Original" else "$it kbps" }) {
                    MediaPreferences.musicBitrate = it
                }
                FormDivider()
                FormToggle("Stream over Cellular", MediaPreferences.allowsCellular(MediaMode.MUSIC)) { MediaPreferences.setCellular(it, MediaMode.MUSIC) }
                FormDivider()
                FormPicker("Crossfade", MediaPreferences.musicCrossfadeSeconds, MediaPreferences.crossfadeChoices,
                    { if (it == 0) "Off" else "$it seconds" }) { MediaPreferences.musicCrossfadeSeconds = it }
                FormDivider()
                if (MediaPreferences.musicCrossfadeSeconds == 0) {
                    FormPicker("Fade Between Songs", MediaPreferences.musicFadeSeconds, MediaPreferences.fadeChoices,
                        { if (it == 0) "Off" else "$it seconds" }) { MediaPreferences.musicFadeSeconds = it }
                    FormDivider()
                }
                FormToggle("Sound Check", MediaPreferences.musicSoundCheck) { MediaPreferences.musicSoundCheck = it; AudioPlayer.applySoundCheck() }
            }
            FormSection("Watch") {
                FormPicker("Streaming Quality", AppState.streamingQuality, StreamingQuality.entries, { it.label }) { AppState.setQuality(it) }
                FormDivider()
                FormToggle("Stream over Cellular", MediaPreferences.allowsCellular(MediaMode.WATCH)) { MediaPreferences.setCellular(it, MediaMode.WATCH) }
            }
        }
    }
}
