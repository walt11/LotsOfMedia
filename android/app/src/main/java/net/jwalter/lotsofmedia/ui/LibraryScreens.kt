package net.jwalter.lotsofmedia.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.layout.layout
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.AccessTime
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.DownloadForOffline
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Inbox
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import net.jwalter.lotsofmedia.plex.removePlaylistEntry
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Photo
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.app.MediaMode
import net.jwalter.lotsofmedia.app.Tab
import net.jwalter.lotsofmedia.playback.AudioPlayer
import net.jwalter.lotsofmedia.plex.Fmt
import net.jwalter.lotsofmedia.plex.Kind
import net.jwalter.lotsofmedia.plex.PlexDirectory
import net.jwalter.lotsofmedia.plex.PlexHub
import net.jwalter.lotsofmedia.plex.PlexMetadata

fun PlexDirectory.icon(): ImageVector = when (type) {
    "movie" -> Icons.Default.Movie
    "show" -> Icons.Default.Tv
    "artist" -> Icons.Default.MusicNote
    "photo" -> Icons.Default.Photo
    else -> Icons.Default.Inbox
}

private fun PlexDirectory.countLabel(n: Int): String {
    val noun = when (type) {
        "movie" -> if (n == 1) "movie" else "movies"
        "show" -> if (n == 1) "show" else "shows"
        "artist" -> if (n == 1) "artist" else "artists"
        else -> if (n == 1) "item" else "items"
    }
    return "${Fmt.count(n)} $noun"
}

data class LibraryPreview(val count: Int?, val art: String?)

@Composable
fun LibrariesScreen() {
    val mode = LocalMediaMode.current
    val nav = LocalNavigator.current
    var sections by remember { mutableStateOf<List<PlexDirectory>>(emptyList()) }
    val previews = remember { mutableStateMapOf<String, LibraryPreview>() }
    var loaded by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    suspend fun load() {
        val api = AppState.browseAPI ?: return
        try { sections = api.sections().filter(mode::includes); error = null } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
        loaded = true
        coroutineScope {
            sections.map { s ->
                async {
                    val page = runCatching { api.page("/library/sections/${s.key}/all", 0, 1, listOf("sort" to "addedAt:desc")) }.getOrNull()
                    val newest = page?.metadata?.firstOrNull()
                    previews[s.key] = LibraryPreview(page?.totalSize, newest?.art ?: newest?.thumb ?: s.art)
                }
            }.awaitAll()
        }
    }
    LaunchedEffect(AppState.api?.baseUrl) { load() }

    // Listen with one music library: show it right here instead of a single card to tap.
    if (mode == MediaMode.MUSIC && loaded && sections.size == 1) {
        LibrarySectionScreen(sections.first(), title = "Library", isRoot = true)
        return
    }

    LazyVerticalGrid(GridCells.Adaptive(160.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item(span = { GridItemSpan(maxLineSpan) }) { Column { TabTitle("Library"); ServerLabel(Modifier.padding(bottom = 8.dp)) } }
        if (sections.isEmpty() && !loaded && error == null && !connectionProblem()) {
            items(4) { Box(Modifier.aspectRatio(16f / 11f).clip(RoundedCornerShape(16.dp)).background(Cinema.surface)) }
        }
        items(sections, key = { it.id }) { s -> LibraryCard(s, previews[s.key]) { nav.push(Route.Section(s)) } }
        if (sections.isEmpty() && connectionProblem()) item(span = { GridItemSpan(maxLineSpan) }) { ConnectionNotice() }
        else error?.takeIf { sections.isEmpty() }?.let { e ->
            item(span = { GridItemSpan(maxLineSpan) }) {
                EmptyState("Couldn't Load Libraries", Icons.Default.Warning, e) { TextButton(onClick = { scope.launch { load() } }) { Text("Try Again", color = Cinema.accent) } }
            }
        }
        if (loaded && sections.isEmpty() && error == null && !connectionProblem()) item(span = { GridItemSpan(maxLineSpan) }) {
            EmptyState("No ${mode.title} Libraries", if (mode == MediaMode.MUSIC) Icons.Default.MusicNote else Icons.Default.Movie,
                "Choose a server with ${if (mode == MediaMode.MUSIC) "music" else "movies or shows"} in Settings.")
        }
        if (mode == MediaMode.MUSIC && sections.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
            // Full width: the row scrolls edge to edge like Home's.
            Box(Modifier.layout { m, c ->
                val extra = 32.dp.roundToPx()
                val p = m.measure(c.copy(minWidth = c.maxWidth + extra, maxWidth = c.maxWidth + extra))
                layout(c.maxWidth, p.height) { p.place(-extra / 2, 0) }
            }) { MixesHomeSection() }
        }
        if (sections.isNotEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) { Text("More", color = Color.White, style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold), modifier = Modifier.padding(top = 12.dp)) }
            item(span = { GridItemSpan(maxLineSpan) }) {
                val tiles = buildList {
                    add(Triple("Favorites", Icons.Default.Favorite) { nav.push(Route.Favorites) })
                    if (mode == MediaMode.WATCH) {
                        add(Triple("Watch Later", Icons.Default.AccessTime) { nav.push(Route.WatchLater) })
                        if (AppState.isSignedIn) add(Triple("Watchlist", Icons.Default.Bookmark) { nav.push(Route.Watchlist) })
                    }
                    add(Triple("Playlists", Icons.AutoMirrored.Filled.QueueMusic) { nav.push(Route.Playlists) })
                    add(Triple("History", Icons.Default.History) { nav.push(Route.History) })
                    add(Triple("Downloads", Icons.Default.DownloadForOffline) { AppState.selectTab(Tab.DOWNLOADS, mode) })
                    add(Triple("Free Up Space", Icons.Default.DeleteSweep) { nav.push(Route.StorageCleanup) })
                }
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    tiles.chunked(2).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            row.forEach { (t, i, a) -> ShortcutTile(t, i, Modifier.weight(1f), a) }
                            if (row.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun LibraryCard(section: PlexDirectory, preview: LibraryPreview?, onClick: () -> Unit) {
    Box(Modifier.aspectRatio(16f / 11f).clip(RoundedCornerShape(16.dp)).border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(16.dp)).clickable(onClick = onClick)) {
        PlexImage(preview?.art, 640, 400, Modifier.fillMaxSize(), icon = section.icon())
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.1f), Color.Black.copy(alpha = 0.85f)))))
        Column(Modifier.fillMaxSize().padding(12.dp)) {
            Box(Modifier.size(34.dp).background(Cinema.accent, RoundedCornerShape(9.dp)), contentAlignment = Alignment.Center) {
                Icon(section.icon(), null, tint = Color.Black, modifier = Modifier.size(20.dp))
            }
            Spacer(Modifier.weight(1f))
            Text(section.title, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(preview?.count?.let(section::countLabel) ?: " ", color = Color.White.copy(alpha = 0.75f), style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun ShortcutTile(title: String, icon: ImageVector, modifier: Modifier, onClick: () -> Unit) {
    Column(modifier.background(Cinema.surface, RoundedCornerShape(14.dp)).clip(RoundedCornerShape(14.dp)).clickable(onClick = onClick).padding(vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(44.dp).background(Cinema.accent, CircleShape), contentAlignment = Alignment.Center) { Icon(icon, null, tint = Color.Black) }
        Text(title, color = Color.White, style = MaterialTheme.typography.labelMedium, maxLines = 1)
    }
}

/** Pill tabs (All / For You / Collections). */
@Composable
fun PillPicker(options: List<String>, selected: String, onSelect: (String) -> Unit) {
    LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(options) { o ->
            val on = o == selected
            Text(o, color = if (on) Color.Black else Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
                modifier = Modifier.clip(CircleShape).background(if (on) Cinema.accent else Cinema.placeholder).clickable { onSelect(o) }
                    .padding(horizontal = 14.dp, vertical = 7.dp))
        }
    }
}

private data class Sort(val key: String, val label: String)
private val SORTS = listOf(
    Sort("titleSort", "Title"), Sort("addedAt:desc", "Date Added"), Sort("originallyAvailableAt:desc", "Release Date"),
    Sort("lastViewedAt:desc", "Last Watched"), Sort("rating:desc", "Rating"),
)

/** A library: All (sorted and filtered), For You, Collections; Artists, Albums and Songs for music. */
@Composable
fun LibrarySectionScreen(section: PlexDirectory, title: String? = null, isRoot: Boolean = false, initialMode: String? = null) {
    val mediaMode = LocalMediaMode.current
    val modes = when (section.type) {
        "artist" -> listOf("Artists", "Albums", "Songs", "For You")
        "photo" -> listOf("All")
        else -> listOf("All", "For You", "Collections")
    }
    var mode by rememberSaveable(section.key) { mutableStateOf(initialMode?.takeIf { it in modes } ?: modes.first()) }
    var sort by rememberSaveable(section.key) { mutableStateOf(SORTS.first().key) }
    var unwatchedOnly by rememberSaveable(section.key) { mutableStateOf(false) }
    var genre by remember(section.key) { mutableStateOf<PlexDirectory?>(null) }
    var decade by remember(section.key) { mutableStateOf<PlexDirectory?>(null) }
    var only4K by rememberSaveable(section.key) { mutableStateOf(false) }
    var genres by remember { mutableStateOf<List<PlexDirectory>>(emptyList()) }
    var decades by remember { mutableStateOf<List<PlexDirectory>>(emptyList()) }
    var items by remember { mutableStateOf<List<PlexMetadata>>(emptyList()) }
    var hubs by remember { mutableStateOf<List<PlexHub>>(emptyList()) }
    var total by remember { mutableStateOf<Int?>(null) }
    var nextOffset by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var menu by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val pageSize = 60
    val isFiltered = unwatchedOnly || genre != null || decade != null || only4K
    val listKey = "$mode-$sort-$unwatchedOnly-${genre?.key}-${decade?.key}-$only4K"

    fun request(): Pair<String, List<Pair<String, String>>> {
        var path = "/library/sections/${section.key}/all"
        val q = mutableListOf("sort" to sort, "includeCollections" to "1")
        when (mode) {
            "Collections" -> { path = "/library/sections/${section.key}/collections"; q.clear() }
            "Albums" -> q += "type" to "9"
            "Songs" -> q += "type" to "10"
        }
        if (mode != "Collections") {
            if (unwatchedOnly) q += "unwatched" to "1"
            genre?.let { q += "genre" to it.key }
            decade?.let { q += "decade" to it.key }
            if (only4K) q += "resolution" to "4k"
        }
        return path to q
    }

    suspend fun loadMore() {
        val api = AppState.browseAPI ?: return
        if (loading) return
        total?.let { if (nextOffset >= it) return }
        loading = true
        try {
            val (path, q) = request()
            val page = api.page(path, nextOffset, pageSize, q)
            nextOffset += page.metadata.size
            val existing = items.map { it.id }.toMutableSet()
            items = items + page.metadata.filter { (if (mode == "Songs") it.kind == Kind.TRACK else mediaMode.includes(it) || it.kind == Kind.COLLECTION || it.kind == Kind.PHOTO) && existing.add(it.id) }
            total = if (page.metadata.isEmpty()) nextOffset else page.totalSize ?: if (page.metadata.size < pageSize) nextOffset else null
            error = null
        } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
        loading = false
    }

    LaunchedEffect(listKey, AppState.api?.baseUrl) {
        items = emptyList(); total = null; nextOffset = 0; error = null
        if (mode == "For You") {
            hubs = mediaMode.filter(runCatching { AppState.browseAPI?.sectionHubs(section.key) }.getOrNull().orEmpty())
        } else loadMore()
    }
    LaunchedEffect(section.key) {
        val api = AppState.browseAPI ?: return@LaunchedEffect
        if (section.type == "photo") return@LaunchedEffect
        genres = api.genres(section.key)
        decades = if (section.type == "artist") emptyList() else runCatching { api.container("/library/sections/${section.key}/decade").directories }.getOrDefault(emptyList())
    }

    val gridState = rememberLazyGridState()
    LaunchedEffect(gridState, listKey) {
        snapshotFlow { gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }.collect { last ->
            if (last >= gridState.layoutInfo.totalItemsCount - 8) loadMore()
        }
    }

    val selection = rememberBulkSelection()
    LaunchedEffect(mode) { selection.end() }
    Column(Modifier.fillMaxSize()) {
        val heading = title ?: section.title
        val sortMenu: @Composable () -> Unit = {
            if (mode in setOf("All", "Albums", "Songs") && section.type != "photo") BulkSelectButton(selection, items.map { it.ratingKey })
            if (mode in setOf("All", "Artists", "Albums", "Songs") && !selection.isActive) {
                Box {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Default.FilterList, "Sort and filter", tint = if (isFiltered) Cinema.accent else Color.White) }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        SORTS.forEach { s ->
                            val label = if (section.type == "artist" && s.key.startsWith("lastViewedAt")) "Last Played" else s.label
                            DropdownMenuItem(text = { Text(label) }, trailingIcon = { if (s.key == sort) Icon(Icons.Default.Check, null, tint = Cinema.accent) },
                                onClick = { sort = s.key; menu = false })
                        }
                        if (section.type == "movie" || section.type == "show") {
                            HorizontalDivider()
                            DropdownMenuItem(text = { Text("Unwatched Only") }, trailingIcon = { if (unwatchedOnly) Icon(Icons.Default.Check, null, tint = Cinema.accent) },
                                onClick = { unwatchedOnly = !unwatchedOnly; menu = false })
                        }
                        if (mode == "All" || mode == "Artists") {
                            if (genres.isNotEmpty()) {
                                HorizontalDivider()
                                Text("Genre", color = Cinema.muted, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                                DropdownMenuItem(text = { Text("Any") }, trailingIcon = { if (genre == null) Icon(Icons.Default.Check, null, tint = Cinema.accent) }, onClick = { genre = null; menu = false })
                                genres.forEach { g ->
                                    DropdownMenuItem(text = { Text(g.title) }, trailingIcon = { if (genre?.key == g.key) Icon(Icons.Default.Check, null, tint = Cinema.accent) },
                                        onClick = { genre = g; menu = false })
                                }
                            }
                            if (decades.isNotEmpty()) {
                                HorizontalDivider()
                                Text("Decade", color = Cinema.muted, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                                DropdownMenuItem(text = { Text("Any") }, trailingIcon = { if (decade == null) Icon(Icons.Default.Check, null, tint = Cinema.accent) }, onClick = { decade = null; menu = false })
                                decades.forEach { d ->
                                    DropdownMenuItem(text = { Text(d.title) }, trailingIcon = { if (decade?.key == d.key) Icon(Icons.Default.Check, null, tint = Cinema.accent) },
                                        onClick = { decade = d; menu = false })
                                }
                            }
                            if (section.type == "movie") {
                                DropdownMenuItem(text = { Text("4K Only") }, trailingIcon = { if (only4K) Icon(Icons.Default.Check, null, tint = Cinema.accent) },
                                    onClick = { only4K = !only4K; menu = false })
                            }
                            if (isFiltered) DropdownMenuItem(text = { Text("Clear Filters") }, onClick = {
                                unwatchedOnly = false; genre = null; decade = null; only4K = false; menu = false
                            })
                        }
                    }
                }
            }
        }
        if (isRoot) TabTitle(heading) { sortMenu() } else PageBar(heading) { sortMenu() }
        if (modes.size > 1) { PillPicker(modes, mode) { mode = it }; Spacer(Modifier.height(8.dp)) }

        Box(Modifier.weight(1f)) {
        when (mode) {
            "For You" -> LazyColumn(contentPadding = PaddingValues(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                items(hubs.filter { it.metadata.isNotEmpty() }, key = { it.id }) { hub ->
                    HubRow(hub.title, hub.metadata, more = if (hub.more == true) hub.key?.let { Route.Hub(it, hub.title) } else null)
                }
            }
            "Songs" -> LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                item {
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        QuickChip("Play", Icons.Default.PlayArrow) { AudioPlayer.play(items, 0, AppState.selectedServerID ?: "") }
                        QuickChip("Shuffle", Icons.Default.Shuffle) { AudioPlayer.playShuffled(items, AppState.selectedServerID ?: "") }
                        if (!selection.isActive) QuickChip("Select", Icons.Default.CheckCircle) { selection.isActive = true }
                    }
                }
                itemsIndexed(items, key = { _, it -> it.id }) { i, t ->
                    SelectableRow(t.ratingKey, selection) { TrackRow(t, null) { AudioPlayer.play(items, i, AppState.selectedServerID ?: "") } }
                    if (i >= items.size - 8) LaunchedEffect(items.size) { loadMore() }
                }
                if (loading) item { Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Cinema.accent) } }
            }
            else -> LazyVerticalGrid(GridCells.Adaptive(Cinema.GRID_POSTER_WIDTH.dp), state = gridState,
                contentPadding = PaddingValues(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                items(items, key = { it.id }) { item ->
                    Box {
                        PosterCard(item, Cinema.GRID_POSTER_WIDTH.dp, Modifier.fillMaxWidth())
                        if (selection.isActive) {
                            val on = item.ratingKey in selection
                            Box(Modifier.matchParentSize().background(if (on) Color.Black.copy(alpha = 0.25f) else Color.Transparent).clickable { selection.toggle(item.ratingKey) })
                            Icon(if (on) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked, null, tint = if (on) Cinema.accent else Color.White,
                                modifier = Modifier.align(Alignment.TopStart).padding(6.dp).background(Color.Black.copy(alpha = 0.4f), CircleShape))
                        }
                    }
                }
                if (loading) item(span = { GridItemSpan(maxLineSpan) }) { Box(Modifier.padding(16.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Cinema.accent) } }
                error?.let { e -> item(span = { GridItemSpan(maxLineSpan) }) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(e, color = Cinema.muted); TextButton(onClick = { scope.launch { loadMore() } }) { Text("Retry", color = Cinema.accent) }
                    }
                } }
                if (!loading && items.isEmpty() && error == null && total == 0) item(span = { GridItemSpan(maxLineSpan) }) {
                    EmptyState(if (isFiltered) "Nothing Matches" else "Nothing Here", Icons.Default.Inbox, "")
                }
            }
        }
        }
        if (selection.isActive) BulkActionBar(items.filter { it.ratingKey in selection }, onDone = { selection.end() }) { selection.end() }
    }
}

/** A song row: number or art, title, artist, duration; long-press for Play Next and more. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TrackRow(item: PlexMetadata, number: Int?, showArt: Boolean = number == null, onPlay: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val playing = AudioPlayer.current?.item?.ratingKey == item.ratingKey
    Row(Modifier.fillMaxWidth().combinedClickable(onClick = onPlay, onLongClick = { menu = true }).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (number != null) Text("$number", color = if (playing) Cinema.accent else Cinema.muted, fontSize = 14.sp, modifier = Modifier.width(28.dp))
        if (showArt) {
            PlexImage(item.posterThumb, 120, 120, Modifier.size(44.dp).clip(RoundedCornerShape(5.dp)), icon = Icons.Default.MusicNote)
            Spacer(Modifier.width(12.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(item.title, color = if (playing) Cinema.accent else Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val sub = listOfNotNull(item.grandparentTitle ?: item.originalTitle, if (showArt) item.parentTitle else null).joinToString(" · ")
            if (sub.isNotEmpty()) Text(sub, color = Cinema.muted, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Fmt.duration(item.duration)?.let { Text(net.jwalter.lotsofmedia.plex.Fmt.clock(item.duration!!.toLong()), color = Cinema.muted, fontSize = 13.sp) }
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "More for ${item.title}", tint = Cinema.muted) }
            ItemMenu(item, menu) { menu = false }
        }
    }
}

@Composable
fun HubGridScreen(key: String, title: String) {
    val mode = LocalMediaMode.current
    var items by remember { mutableStateOf<List<PlexMetadata>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    LaunchedEffect(key) {
        items = runCatching { AppState.browseAPI?.page(key, 0, 200)?.metadata }.getOrNull().orEmpty().filter(mode::includes)
        loading = false
    }
    PosterGridPage(title, items, loading)
}

@Composable
fun PosterGridPage(title: String, items: List<PlexMetadata>, loading: Boolean, header: (@Composable () -> Unit)? = null) {
    Column(Modifier.fillMaxSize()) {
        PageBar(title)
        LazyVerticalGrid(GridCells.Adaptive(Cinema.GRID_POSTER_WIDTH.dp), contentPadding = PaddingValues(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            header?.let { h -> item(span = { GridItemSpan(maxLineSpan) }) { h() } }
            items(items, key = { it.id }) { PosterCard(it, Cinema.GRID_POSTER_WIDTH.dp, Modifier.fillMaxWidth()) }
            if (loading) item(span = { GridItemSpan(maxLineSpan) }) { LoadingBox() }
            else if (items.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) { EmptyState("Nothing Here", Icons.Default.Inbox, "") }
        }
    }
}

@Composable
fun GenreScreen(section: PlexDirectory, genre: PlexDirectory) {
    var items by remember { mutableStateOf<List<PlexMetadata>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    LaunchedEffect(genre.key) {
        items = runCatching { AppState.browseAPI?.sectionItems(section.key, 0, 200, "titleSort", filters = listOf("genre" to genre.key))?.metadata }.getOrNull().orEmpty()
        loading = false
    }
    PosterGridPage(genre.title, items, loading)
}

/** A cast or crew member and everything they're in across your movie and TV libraries. */
@Composable
fun PersonScreen(name: String, filter: String, thumb: String?) {
    var items by remember { mutableStateOf<List<PlexMetadata>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    LaunchedEffect(filter) {
        val api = AppState.browseAPI
        items = if (api == null) emptyList() else api.titles(filter, runCatching { api.sections() }.getOrDefault(emptyList()))
        loading = false
    }
    PosterGridPage(name, items, loading) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            PlexImage(thumb, 300, 300, Modifier.size(120.dp).clip(CircleShape), icon = Icons.Default.Person)
            Spacer(Modifier.height(8.dp))
            Text(name, color = Color.White, style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold))
            if (!loading) Text("${items.size} title${if (items.size == 1) "" else "s"} in your library", color = Cinema.muted)
        }
    }
}

@Composable
fun PlaylistsScreen() {
    val mode = LocalMediaMode.current
    val nav = LocalNavigator.current
    var playlists by remember { mutableStateOf<List<PlexMetadata>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(AppState.contentVersion) {
        val api = AppState.browseAPI
        if (api == null) { loading = false; error = "Not connected to a server."; return@LaunchedEffect }
        try { playlists = api.playlists().filter(mode::includes); error = null } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
        loading = false
    }
    var creating by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        PageBar("Playlists") {
            if (AppState.isOnline) IconButton(onClick = { creating = true }) { Icon(Icons.Default.Add, "New Playlist", tint = Color.White) }
        }
        if (creating) CreatePlaylistDialog(mode, onDismiss = { creating = false })
        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
            items(playlists, key = { it.id }) { p -> PlaylistRow(p) { nav.push(Route.Playlist(p)) } }
            if (loading && playlists.isEmpty()) item { LoadingBox() }
            else if (error != null && playlists.isEmpty()) item { EmptyState("Couldn't Load Playlists", Icons.Default.Warning, error!!) }
            else if (playlists.isEmpty()) item {
                EmptyState("No Playlists", Icons.AutoMirrored.Filled.QueueMusic, "Make playlists in Plex to see them here.")
            }
        }
    }
}

@Composable
fun PlaylistRow(playlist: PlexMetadata, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        PlexImage(playlist.thumb ?: playlist.composite, 160, 160, Modifier.size(56.dp).clip(RoundedCornerShape(6.dp)),
            icon = if (playlist.playlistType == "audio") Icons.AutoMirrored.Filled.QueueMusic else Icons.AutoMirrored.Filled.PlaylistPlay)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(playlist.title, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (playlist.smart == true) { Spacer(Modifier.width(4.dp)); Icon(Icons.Default.AutoFixHigh, "Smart playlist", tint = Cinema.muted, modifier = Modifier.size(14.dp)) }
            }
            Text(listOfNotNull(playlist.leafCount?.let { "$it item${if (it == 1) "" else "s"}" }, Fmt.duration(playlist.duration)).joinToString(" · "),
                color = Cinema.muted, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
fun PlaylistDetailScreen(playlist: PlexMetadata) {
    var items by remember { mutableStateOf<List<PlexMetadata>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var title by remember { mutableStateOf(playlist.title) }
    LaunchedEffect(playlist.ratingKey, AppState.contentVersion) {
        try {
            items = AppState.browseAPI?.playlistItems(playlist.ratingKey).orEmpty(); error = null
            AppState.browseAPI?.let { api -> runCatching { api.container("/playlists/${playlist.ratingKey}").metadata.firstOrNull()?.title }.getOrNull()?.let { title = it } }
        }
        catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
        loading = false
    }
    val audio = playlist.playlistType == "audio"
    var editing by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    val selection = rememberBulkSelection()
    val listScope = rememberCoroutineScope()
    Column(Modifier.fillMaxSize()) {
        PageBar(title) {
            if (playlist.smart != true) Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "Playlist actions", tint = Color.White) }
                DropdownMenu(menu, { menu = false }) {
                    if (items.isNotEmpty()) DropdownMenuItem(text = { Text("Select") }, leadingIcon = { Icon(Icons.Default.CheckCircle, null) },
                        onClick = { menu = false; selection.isActive = true })
                    DropdownMenuItem(text = { Text("Edit Playlist") }, leadingIcon = { Icon(Icons.Default.Edit, null) },
                        enabled = !loading && AppState.isOnline, onClick = { menu = false; editing = true })
                }
            } else if (items.isNotEmpty()) BulkSelectButton(selection, items.mapIndexed { i, it -> it.playlistItemID ?: "${it.ratingKey}#$i" })
        }
        if (editing) PlaylistEditorDialog(playlist.ratingKey, title, items, onSaved = {
            AppState.libraryChanged()
        }, onDismiss = { editing = false })
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 24.dp)) {
            item {
                Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    PlexImage(playlist.thumb ?: playlist.composite, 500, 500, Modifier.size(180.dp).clip(RoundedCornerShape(12.dp)),
                        icon = Icons.AutoMirrored.Filled.QueueMusic)
                    Spacer(Modifier.height(12.dp))
                    Text(title, color = Color.White, style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold))
                    Text(listOfNotNull("${items.size} item${if (items.size == 1) "" else "s"}", Fmt.duration(playlist.duration)).joinToString(" · "), color = Cinema.muted)
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        PlayButton("Play", { AppState.playAll(items) })
                        GlassCircle(Icons.Default.Shuffle, "Shuffle", { AppState.playAll(items, shuffle = true) })
                    }
                }
            }
            itemsIndexed(items, key = { i, it -> (it.playlistItemID ?: it.id) + i }) { i, item ->
                SelectableRow(item.playlistItemID ?: "${item.ratingKey}#$i", selection) {
                    if (audio || item.kind == Kind.TRACK) TrackRow(item, i + 1, showArt = true) { AudioPlayer.play(items.filter { it.kind == Kind.TRACK }, items.filter { it.kind == Kind.TRACK }.indexOf(item), AppState.selectedServerID ?: "") }
                    else EpisodeRow(item) { AppState.play(item, queue = items.drop(i + 1)) }
                }
            }
            if (loading) item { LoadingBox() }
            error?.let { item { EmptyState("Couldn't Load", Icons.Default.Warning, it) } }
        }
        if (selection.isActive) {
            val chosen = items.filterIndexed { i, it -> (it.playlistItemID ?: "${it.ratingKey}#$i") in selection }
            BulkActionBar(chosen, removeLabel = "Remove", remove = if (playlist.smart == true) null else { removed ->
                listScope.launch {
                    val api = AppState.api ?: return@launch
                    try {
                        removed.mapNotNull { it.playlistItemID }.forEach { api.removePlaylistEntry(playlist.ratingKey, it) }
                    } catch (e: CancellationException) { throw e } catch (e: Exception) { AppState.actionError = e.message }
                    AppState.libraryChanged()
                }
            }, onDone = { selection.end() }) { selection.end() }
        }
    }
}

/** Episode / video row: still, title, summary, progress. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun EpisodeRow(item: PlexMetadata, current: Boolean = false, onPlay: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().combinedClickable(onClick = onPlay, onLongClick = { menu = true }).padding(horizontal = 16.dp, vertical = 8.dp)) {
        Box(Modifier.width(150.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(8.dp))) {
            PlexImage(item.thumb ?: item.backdrop, 400, 225, Modifier.fillMaxSize())
            item.progress?.let { ProgressBar(it, Modifier.align(Alignment.BottomCenter)) }
            if (item.isWatched) Box(Modifier.align(Alignment.TopEnd).padding(4.dp).size(18.dp).background(Cinema.accent, CircleShape), contentAlignment = Alignment.Center) {
                Icon(Icons.Default.Check, "Watched", tint = Color.Black, modifier = Modifier.size(12.dp))
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            val label = if (item.kind == Kind.EPISODE && item.index != null) "${item.index}. ${item.title}" else item.displayTitle
            Text(label, color = if (current) Cinema.accent else Color.White, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(listOfNotNull(if (item.kind != Kind.EPISODE) item.subtitleLine else null, Fmt.remaining(item.duration, item.viewOffset) ?: Fmt.duration(item.duration)).joinToString(" · "),
                color = Cinema.muted, style = MaterialTheme.typography.bodySmall)
            item.summary?.takeIf { it.isNotBlank() }?.let {
                Text(it, color = Cinema.muted, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        ItemMenu(item, menu) { menu = false }
    }
}

@Composable
fun HistoryScreen() {
    val mode = LocalMediaMode.current
    val nav = LocalNavigator.current
    var items by remember { mutableStateOf<List<PlexMetadata>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var exhausted by remember { mutableStateOf(false) }
    var raw by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    suspend fun more() {
        val api = AppState.browseAPI ?: run { loading = false; return }
        loading = true
        try {
            val page = api.history(AppState.selectedServer?.owned == true, raw, 60)
            raw += page.size
            exhausted = page.size < 60
            items = items + page.filter { mode.includes(it) || (mode == MediaMode.WATCH && it.kind == Kind.EPISODE) }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
        loading = false
    }
    LaunchedEffect(Unit) { more() }
    Column(Modifier.fillMaxSize()) {
        PageBar(if (mode == MediaMode.MUSIC) "Listening History" else "Watch History")
        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
            itemsIndexed(items, key = { i, it -> "${it.id}-$i" }) { i, item ->
                Row(Modifier.fillMaxWidth().clickable {
                    if (item.kind == Kind.TRACK) AppState.play(item) else nav.push(Route.Item(item.ratingKey, item.title))
                }.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    val episode = item.kind == Kind.EPISODE
                    PlexImage(if (episode) item.thumb else item.posterThumb ?: item.thumb, 200, 200,
                        Modifier.width(if (episode) 96.dp else 48.dp).height(if (episode) 54.dp else if (item.kind == Kind.TRACK) 48.dp else 72.dp).clip(RoundedCornerShape(4.dp)))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(item.displayTitle, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        item.subtitleLine?.let { Text(it, color = Cinema.muted, style = MaterialTheme.typography.bodySmall, maxLines = 1) }
                        item.viewedAt?.let {
                            Text(android.text.format.DateUtils.getRelativeTimeSpanString(it * 1000).toString(), color = Cinema.muted, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
                if (i == items.lastIndex && !exhausted && !loading) LaunchedEffect(i) { more() }
            }
            if (loading) item { LoadingBox() }
            if (!loading && items.isEmpty()) item { EmptyState("No History", Icons.Default.History, error ?: "What you play shows up here.") }
        }
    }
}
