package net.jwalter.lotsofmedia.ui

import net.jwalter.lotsofmedia.widget.WidgetSnapshot
import androidx.compose.foundation.ExperimentalFoundationApi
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.ui.draw.clip
import net.jwalter.lotsofmedia.plex.PlexDirectory
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.DownloadForOffline
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.app.ConnectionStatus
import net.jwalter.lotsofmedia.app.MediaMode
import net.jwalter.lotsofmedia.plex.Fmt
import net.jwalter.lotsofmedia.plex.Holiday
import net.jwalter.lotsofmedia.plex.Kind
import net.jwalter.lotsofmedia.plex.PlexHub
import net.jwalter.lotsofmedia.plex.PlexMetadata

private fun hubRank(hub: PlexHub): Int {
    val name = ((hub.hubIdentifier ?: "") + hub.title).lowercase()
    return when {
        name.contains("recent") -> 0
        name.contains("ondeck") || name.contains("next") -> 1
        else -> 2
    }
}

private fun isContinueHub(hub: PlexHub): Boolean {
    val id = (hub.hubIdentifier ?: "").lowercase()
    val title = hub.title.lowercase()
    return id.contains("continue") || id.contains("ondeck") || id.contains("inprogress") || title == "continue watching" || title == "on deck"
}

/** New episodes and seasons show as their show, once each. */
fun showLevel(items: List<PlexMetadata>): List<PlexMetadata> {
    val seen = mutableSetOf<String>()
    return items.filter { seen.add(if (it.kind == Kind.EPISODE || it.kind == Kind.SEASON) it.grandparentRatingKey ?: it.parentRatingKey ?: it.ratingKey else it.ratingKey) }
        .map { m ->
            when (m.kind) {
                Kind.EPISODE -> m.grandparentRatingKey?.let { key ->
                    m.copy(ratingKey = key, key = "/library/metadata/$key/children", type = "show", title = m.grandparentTitle ?: m.title,
                        thumb = m.grandparentThumb ?: m.thumb, art = m.grandparentArt ?: m.art, viewOffset = null, duration = null, year = null)
                } ?: m
                Kind.SEASON -> m.parentRatingKey?.let { key ->
                    m.copy(ratingKey = key, type = "show", title = m.parentTitle ?: m.title, thumb = m.parentThumb ?: m.thumb, year = null)
                } ?: m
                else -> m
            }
        }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen() {
    val mode = LocalMediaMode.current
    val scope = rememberCoroutineScope()
    var continueWatching by remember { mutableStateOf<List<PlexMetadata>>(emptyList()) }
    var nextEpisodes by remember { mutableStateOf<List<PlexMetadata>>(emptyList()) }
    var hubs by remember { mutableStateOf<List<PlexHub>>(emptyList()) }
    var holiday by remember { mutableStateOf<Holiday?>(null) }
    var holidayItems by remember { mutableStateOf<List<PlexMetadata>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    suspend fun load() {
        val api = AppState.browseAPI ?: return
        loading = true
        try {
            val generation = AppState.sessionGeneration
            val owner = AppState.currentUserID
            val (cw, loaded, deck) = api.homeAndDeck()
            if (generation != AppState.sessionGeneration || owner != AppState.currentUserID || api.serverID != AppState.selectedServerID ||
                !net.jwalter.lotsofmedia.plex.ServerDirectory.authorizes(api)) {
                loading = false
                return
            }
            val watching = cw ?: continueWatching
            continueWatching = watching.filter(mode::includes)
            if (cw != null) WidgetSnapshot.save(AppState.context, cw.filter(MediaMode.WATCH::includes), api.serverID,
                AppState.currentUserID) { path -> api.imageUrl(path, 640, 360) }
            val seen = mutableSetOf<String>()
            nextEpisodes = (deck + watching).filter { it.kind == Kind.EPISODE && it.progress == null && seen.add(it.ratingKey) }
            hubs = mode.filter(loaded)
            error = null
        } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
        loading = false
        val coming = Holiday.current()
        holidayItems = if (coming == null) emptyList() else Holiday.picks(api, coming)
        holiday = coming
    }
    LaunchedEffect(AppState.api?.baseUrl, AppState.contentVersion) { load() }

    val heroItems = remember(hubs, continueWatching) {
        val recentHubs = hubs.filter { (it.hubIdentifier ?: "").lowercase().contains("recent") || it.title.lowercase().startsWith("recently added") }
        val recent = mutableListOf<PlexMetadata>()
        for (i in 0 until 6) for (hub in recentHubs) hub.metadata.getOrNull(i)?.let(recent::add)
        val seen = mutableSetOf<String>()
        (continueWatching.take(2) + recent)
            .filter { it.kind in setOf(Kind.MOVIE, Kind.SHOW, Kind.EPISODE, Kind.SEASON) && it.backdrop != null }
            .filter { seen.add(if (it.kind == Kind.EPISODE) it.grandparentRatingKey ?: it.ratingKey else it.ratingKey) }
            .take(6)
    }

    PullToRefreshBox(isRefreshing = loading && hubs.isNotEmpty(), onRefresh = { scope.launch { load() } }) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
            item { HomeTitle() }
            if (hubs.isEmpty() && continueWatching.isEmpty() && connectionProblem() && AppState.status !is ConnectionStatus.Connecting) {
                item { ConnectionNotice() }
            } else if ((AppState.status == ConnectionStatus.Connecting || loading) && hubs.isEmpty() && continueWatching.isEmpty()) {
                item { SkeletonRow(wide = true) }
                item { SkeletonRow() }
                item { SkeletonRow() }
            }
            val layout = net.jwalter.lotsofmedia.support.MediaPreferences.layout(MediaMode.WATCH)
            layout.order.filter { it !in layout.hidden }.forEach { section ->
                when (section) {
                    "resume" -> {
                        val resume = continueWatching.filter { it.progress != null }
                        if (resume.isNotEmpty()) item(key = "resume") {
                            ContinueWatchingRow(resume) { removed -> continueWatching = continueWatching.filter { it.id != removed.id } }
                        }
                    }
                    "recent" -> hubs.filter { hubRank(it) == 0 && it.metadata.isNotEmpty() }.forEach { hub ->
                        item(key = "r" + hub.id) { HubRow(hub.title, showLevel(hub.metadata)) }
                    }
                    "holiday" -> { val h = holiday; if (h != null && holidayItems.size >= 3) item(key = "holiday") { HubRow(h.rowTitle, holidayItems) } }
                    "next" -> if (nextEpisodes.isNotEmpty()) item(key = "next") { HubRow("Next Episodes", nextEpisodes, wide = true) }
                    "recommendations" -> hubs.filter { hubRank(it) != 0 && it.metadata.isNotEmpty() && !isContinueHub(it) }.sortedBy(::hubRank).forEach { hub ->
                        item(key = "h" + hub.id) {
                            HubRow(hub.title, hub.metadata, wide = hub.type == "clip" || hub.style == "hero",
                                more = if (hub.more == true) hub.key?.let { Route.Hub(it, hub.title) } else null)
                        }
                    }
                    "featured" -> if (heroItems.isNotEmpty()) item(key = "featured") { HeroCarousel(heroItems) }
                    "favorites" -> if (net.jwalter.lotsofmedia.support.MediaPreferences.favorites(mode = MediaMode.WATCH).isNotEmpty())
                        item(key = "favorites") { FavoritesHomeSection() }
                    "watchLater" -> if (net.jwalter.lotsofmedia.support.MediaPreferences.watchLater().isNotEmpty())
                        item(key = "watchLater") { WatchLaterHomeSection() }
                }
            }
            if (AppState.isOnline && !loading && error == null && hubs.all { it.metadata.isEmpty() } && continueWatching.isEmpty()) {
                item { EmptyState("Nothing on Deck", Icons.Default.AutoAwesome, "Browse your libraries in the Library tab.") }
            }
            val e = error
            if (e != null && hubs.isEmpty() && AppState.isOnline) item { EmptyState("Couldn't Load", Icons.Default.Warning, e) }
        }
    }
}

@Composable
fun ContinueWatchingRow(items: List<PlexMetadata>, removed: (PlexMetadata) -> Unit) {
    val scope = rememberCoroutineScope()
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionTitle("Continue Watching")
        LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(items, key = { it.id }) { item ->
                WideCard(item, onClick = { AppState.play(item) }, extraMenu = { dismiss ->
                    DropdownMenuItem(text = { Text("Remove from Continue Watching") }, onClick = {
                        dismiss()
                        scope.launch {
                            try { AppState.api?.removeFromContinueWatching(item.ratingKey); removed(item) }
                            catch (e: Exception) { AppState.actionError = e.message }
                        }
                    })
                })
            }
        }
    }
}

/** Full-bleed swipeable artwork at the top of Home; moves on every 8 seconds. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun HeroCarousel(items: List<PlexMetadata>) {
    val pager = rememberPagerState { items.size }
    val nav = LocalNavigator.current
    LaunchedEffect(pager.currentPage, items.size) {
        delay(8000)
        if (items.size > 1) pager.animateScrollToPage((pager.currentPage + 1) % items.size)
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        HorizontalPager(state = pager, modifier = Modifier.fillMaxWidth().height(460.dp)) { page ->
            val item = items[page]
            Box(Modifier.fillMaxSize().clickable { nav.push(item.route()) }) {
                PlexImage(item.backdrop, 1280, 1000, Modifier.fillMaxSize())
                Box(Modifier.fillMaxSize().background(heroGradient))
                Column(Modifier.align(Alignment.BottomStart).widthIn(max = 560.dp).padding(horizontal = 20.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    QualityChips(item, includeRating = false)
                    val heading = when (item.kind) {
                        Kind.EPISODE -> item.grandparentTitle ?: item.title
                        Kind.SEASON -> item.parentTitle ?: item.title
                        else -> item.title
                    }
                    Text(heading.uppercase(), color = Color.White, fontSize = 40.sp, lineHeight = 42.sp, fontWeight = FontWeight.Bold,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    val meta = buildList {
                        if (item.kind == Kind.EPISODE && item.parentIndex != null && item.index != null) add("S${item.parentIndex} E${item.index} · ${item.title}")
                        else item.year?.let { add("$it") }
                        item.genres.firstOrNull()?.tag?.let(::add)
                        val left = Fmt.remaining(item.duration, item.viewOffset)
                        if (left != null) add(left) else if (item.kind != Kind.SHOW) Fmt.duration(item.duration)?.let(::add)
                    }.joinToString(" · ")
                    if (meta.isNotEmpty()) Text(meta, color = Color.White.copy(alpha = 0.75f), style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(top = 4.dp)) {
                        if (item.isPlayableVideo) PlayButton(if (item.progress != null) "Resume" else "Play", { AppState.play(item) })
                        else PlayButton("View", { nav.push(item.route()) })
                        GlassCircle(Icons.Default.Info, "Details", { nav.push(item.route()) })
                        if (item.isLeaf || item.kind == Kind.SHOW || item.kind == Kind.SEASON) DownloadButton(item)
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
            items.indices.forEach { i ->
                val on = i == pager.currentPage
                Box(Modifier.padding(horizontal = 2.5.dp).size(width = if (on) 16.dp else 6.dp, height = 6.dp)
                    .background(if (on) Color.White else Color.White.copy(alpha = 0.3f), CircleShape))
            }
        }
    }
}

/** Listen mode's Home: sections in the order chosen in Customize Home. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MusicHomeScreen() {
    val scope = rememberCoroutineScope()
    val nav = LocalNavigator.current
    var recommendations by remember { mutableStateOf<List<PlexHub>>(emptyList()) }
    var recent by remember { mutableStateOf<List<PlexMetadata>>(emptyList()) }
    var albums by remember { mutableStateOf<List<PlexMetadata>>(emptyList()) }
    var playlists by remember { mutableStateOf<List<PlexMetadata>>(emptyList()) }
    var sections by remember { mutableStateOf<List<PlexDirectory>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    suspend fun load() {
        val api = AppState.browseAPI ?: return
        loading = true
        try {
            val libraries = api.sections().filter { MediaMode.MUSIC.includes(it) }
            val played = mutableListOf<PlexMetadata>()
            val added = mutableListOf<PlexMetadata>()
            val hubs = mutableListOf<PlexHub>()
            for (section in libraries) {
                played += api.page("/library/sections/${section.key}/all", 0, 16, listOf("type" to "10", "sort" to "lastViewedAt:desc"))
                    .metadata.filter { it.kind == Kind.TRACK && (it.lastViewedAt ?: 0) > 0 }
                added += api.page("/library/sections/${section.key}/all", 0, 16, listOf("type" to "9", "sort" to "addedAt:desc")).metadata.filter { it.kind == Kind.ALBUM }
                hubs += runCatching { api.sectionHubs(section.key) }.getOrDefault(emptyList())
            }
            sections = libraries
            recent = played.sortedByDescending { it.lastViewedAt ?: 0 }.take(16)
            playlists = runCatching { api.playlists() }.getOrDefault(emptyList()).filter { it.kind == Kind.PLAYLIST && it.playlistType == "audio" }
                .sortedWith(compareByDescending<PlexMetadata> { it.lastViewedAt ?: 0 }.thenByDescending { it.addedAt ?: 0 })
            albums = added.sortedByDescending { it.addedAt ?: 0 }.take(24)
            val seen = mutableSetOf<String>()
            recommendations = MediaMode.MUSIC.filter(hubs).filter { seen.add(it.id) && !(it.hubIdentifier ?: it.title).lowercase().contains("recent") && !it.title.contains("[no ") && it.metadata.isNotEmpty() }
            error = null
        } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
        loading = false
    }
    LaunchedEffect(AppState.api?.baseUrl, AppState.contentVersion) { load() }

    PullToRefreshBox(isRefreshing = loading && (recent.isNotEmpty() || playlists.isNotEmpty()), onRefresh = { scope.launch { load() } }) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
            item { HomeTitle() }
            val layout = net.jwalter.lotsofmedia.support.MediaPreferences.layout(MediaMode.MUSIC)
            layout.order.filter { it !in layout.hidden }.forEach { id ->
                when (id) {
                    "shortcuts" -> item(key = "shortcuts") {
                        LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            sections.firstOrNull()?.let { s ->
                                item { QuickChip("Artists", Icons.Default.Mic) { nav.push(Route.Section(s, "Artists")) } }
                                item { QuickChip("Albums", Icons.Default.Album) { nav.push(Route.Section(s, "Albums")) } }
                                item { QuickChip("Songs", Icons.Default.MusicNote) { nav.push(Route.Section(s, "Songs")) } }
                            }
                            item { QuickChip("Playlists", Icons.AutoMirrored.Filled.QueueMusic) { nav.push(Route.Playlists) } }
                            item { QuickChip("Downloaded", Icons.Default.DownloadForOffline) { AppState.selectTab(net.jwalter.lotsofmedia.app.Tab.DOWNLOADS, MediaMode.MUSIC) } }
                        }
                    }
                    "recent" -> {
                        // Quick access: albums and playlists you played last, two to a row.
                        val seen = mutableSetOf<String>()
                        val quick = (playlists.filter { (it.lastViewedAt ?: 0) > 0 }.take(2).map { it to (it.lastViewedAt ?: 0) } +
                            recent.filter { it.parentRatingKey != null }.map { t ->
                                t.copy(ratingKey = t.parentRatingKey!!, key = "/library/metadata/${t.parentRatingKey}/children", type = "album",
                                    title = t.parentTitle ?: t.title, parentTitle = t.grandparentTitle, thumb = t.parentThumb ?: t.thumb) to (t.lastViewedAt ?: 0)
                            }).sortedByDescending { it.second }.map { it.first }.filter { seen.add(it.ratingKey) }.take(8)
                        if (quick.isNotEmpty()) item(key = "recent") {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                SectionTitle("Recently Played")
                                quick.chunked(2).forEach { row ->
                                    Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        row.forEach { q -> QuickTile(q, Modifier.weight(1f)) { nav.push(q.route()) } }
                                        if (row.size == 1) Spacer(Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                    }
                    "playlists" -> if (playlists.isNotEmpty()) item(key = "playlists") { HubRow("Playlists", playlists, more = Route.Playlists) }
                    "mixes" -> item(key = "mixes") { MixesHomeSection() }
                    "albums" -> if (albums.isNotEmpty()) item(key = "albums") { HubRow("New Albums", albums) }
                    "recommendations" -> recommendations.forEach { hub ->
                        item(key = "rec" + hub.id) { HubRow(hub.title, hub.metadata, more = if (hub.more == true) hub.key?.let { Route.Hub(it, hub.title) } else null) }
                    }
                    "favorites" -> if (net.jwalter.lotsofmedia.support.MediaPreferences.favorites(mode = MediaMode.MUSIC).isNotEmpty())
                        item(key = "favorites") { FavoritesHomeSection() }
                }
            }
            if (recent.isEmpty() && playlists.isEmpty() && connectionProblem() && AppState.status !is ConnectionStatus.Connecting) item { ConnectionNotice() }
            else if (loading && recent.isEmpty() && playlists.isEmpty()) { item { SkeletonRow() }; item { SkeletonRow() } }
            val e = error
            if (e != null && !connectionProblem()) item { EmptyState("Couldn't Load Music", Icons.Default.Warning, e) }
            else if (!loading && sections.isEmpty() && e == null && !connectionProblem()) item {
                EmptyState("Your Music", Icons.Default.MusicNote, if (AppState.isOnline) "Add a music library to your Plex server to browse it here."
                    else "Connect to your server, or open Downloads to listen offline.")
            }
        }
    }
}

/** A compact artwork-and-title tile for Recently Played. */
@Composable
fun QuickTile(item: PlexMetadata, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Row(modifier.height(56.dp).clip(RoundedCornerShape(8.dp)).background(Cinema.glass).clickable(onClick = onClick), verticalAlignment = Alignment.CenterVertically) {
        PlexImage(item.posterThumb ?: item.thumb, 112, 112, Modifier.size(56.dp), icon = Icons.Default.MusicNote)
        Text(item.title, color = Color.White, style = MaterialTheme.typography.labelLarge, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 10.dp))
    }
}

@Composable
fun QuickChip(title: String, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit) {
    Row(Modifier.background(Cinema.surface, RoundedCornerShape(20.dp)).clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically) {
        androidx.compose.material3.Icon(icon, null, tint = Cinema.accent, modifier = Modifier.size(18.dp))
        Spacer(Modifier.size(6.dp))
        Text(title, color = Color.White, style = MaterialTheme.typography.labelLarge)
    }
}
