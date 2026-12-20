package net.jwalter.lotsofmedia.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ClosedCaption
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.playback.AudioPlayer
import net.jwalter.lotsofmedia.playback.PlaybackDecider
import net.jwalter.lotsofmedia.plex.Fmt
import net.jwalter.lotsofmedia.plex.Kind
import net.jwalter.lotsofmedia.plex.MediaVersionChoice
import net.jwalter.lotsofmedia.plex.PlexError
import net.jwalter.lotsofmedia.plex.PlexHub
import net.jwalter.lotsofmedia.plex.PlexMetadata
import net.jwalter.lotsofmedia.plex.PlexServerApi

private enum class DetailTab(val title: String) { EPISODES("Episodes"), SEASONS("Seasons"), EXTRAS("Extras"), CAST("Cast"), RELATED("Related"), DETAILS("Details") }

private suspend fun childrenOf(item: PlexMetadata, api: PlexServerApi): List<PlexMetadata> = when (item.kind) {
    Kind.SHOW, Kind.SEASON, Kind.ARTIST, Kind.ALBUM, Kind.PHOTO_ALBUM, Kind.COLLECTION -> runCatching {
        api.container(if (item.kind == Kind.COLLECTION) "/library/collections/${item.ratingKey}/children" else "/library/metadata/${item.ratingKey}/children").metadata
    }.getOrDefault(emptyList())
    else -> emptyList()
}

/** The artist's five most played songs. */
private suspend fun popularSongs(artist: PlexMetadata, api: PlexServerApi): List<PlexMetadata> {
    artist.librarySectionID?.let { section ->
        val top = runCatching {
            api.page("/library/sections/$section/all", 0, 5, listOf("type" to "10", "artist.id" to artist.ratingKey, "sort" to "viewCount:desc")).metadata
        }.getOrNull()
        if (!top.isNullOrEmpty() && top.all { it.grandparentRatingKey == null || it.grandparentRatingKey == artist.ratingKey }) return top
    }
    val songs = runCatching { api.allLeaves(artist.ratingKey) }.getOrDefault(emptyList())
    return songs.withIndex().sortedWith(compareByDescending<IndexedValue<PlexMetadata>> { it.value.viewCount ?: 0 }.thenBy { it.index }).map { it.value }.take(5)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ItemDetailScreen(ratingKey: String, fallbackTitle: String) {
    val mediaMode = LocalMediaMode.current
    val nav = LocalNavigator.current
    val scope = rememberCoroutineScope()
    var item by remember { mutableStateOf<PlexMetadata?>(null) }
    var children by remember { mutableStateOf<List<PlexMetadata>>(emptyList()) }
    var related by remember { mutableStateOf<List<PlexHub>>(emptyList()) }
    var extras by remember { mutableStateOf<List<PlexMetadata>>(emptyList()) }
    var popular by remember { mutableStateOf<List<PlexMetadata>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var tab by remember { mutableStateOf<DetailTab?>(null) }
    var summaryExpanded by remember { mutableStateOf(false) }
    var reloadTick by remember { mutableIntStateOf(0) }

    LaunchedEffect(ratingKey, AppState.contentVersion, reloadTick) {
        val api = AppState.browseAPI ?: run { error = "You're offline and this item isn't downloaded."; return@LaunchedEffect }
        try {
            val fresh = api.metadata(ratingKey) ?: throw PlexError.Http(404, null)
            item = fresh
            coroutineScope {
                val kids = async { childrenOf(fresh, api) }
                val pop = async { if (fresh.kind == Kind.ARTIST) popularSongs(fresh, api) else emptyList() }
                val rel = async { if (fresh.kind == Kind.MOVIE || fresh.kind == Kind.SHOW) api.related(ratingKey) else emptyList() }
                val ext = async { if (fresh.kind in setOf(Kind.MOVIE, Kind.SHOW, Kind.SEASON)) api.extras(ratingKey) else emptyList() }
                children = kids.await().filter { mediaMode.includes(it) || it.kind == Kind.PHOTO || fresh.kind == Kind.COLLECTION }
                popular = pop.await()
                related = mediaMode.filter(rel.await()).take(2)
                extras = ext.await()
            }
            error = null
        } catch (e: CancellationException) { throw e } catch (e: Exception) { if (item == null) error = e.message }
    }

    val current = item
    val music = current != null && (current.kind == Kind.ALBUM || current.kind == Kind.ARTIST)
    val targetTint = rememberArtworkTint(current?.let { AppState.imageUrl(it.posterThumb ?: it.thumb ?: it.backdrop, 120, 180) }, music)
    val tint by animateColorAsState(targetTint, tween(600), label = "tint")
    val trailer = extras.firstOrNull { it.subtype == "trailer" }
    val usesTabs = current != null && current.kind in setOf(Kind.MOVIE, Kind.EPISODE, Kind.SHOW, Kind.SEASON, Kind.CLIP)

    val selection = rememberBulkSelection()
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(tint, tint.copy(alpha = 0.55f).compositeOver(Cinema.background), Cinema.background)))) {
        if (current == null) {
            if (error != null) EmptyState("Unavailable", Icons.Default.Warning, error!!, Modifier.padding(top = 80.dp)) else LoadingBox()
        } else {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                item { if (music) MusicHeader(current, children, tint) else Header(current, tint) }
                item {
                    if (music) MusicActions(current, children) { selection.isActive = true }
                    else Actions(current, trailer) { reloadTick++ }
                }
                if (current.isPlayableVideo) item { StreamPickers(current) { reloadTick++ } }
                if (!music) current.summary?.takeIf { it.isNotBlank() }?.let { s ->
                    item {
                        Text(s, color = Color.White.copy(alpha = 0.85f), style = MaterialTheme.typography.bodyMedium,
                            maxLines = if (summaryExpanded) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 16.dp).clickable { summaryExpanded = !summaryExpanded })
                    }
                }
                if (usesTabs) {
                    val available = buildList {
                        when (current.kind) {
                            Kind.EPISODE, Kind.SEASON -> add(DetailTab.EPISODES)
                            Kind.SHOW -> if (children.isNotEmpty()) add(DetailTab.SEASONS)
                            else -> {}
                        }
                        if (extras.isNotEmpty()) add(DetailTab.EXTRAS)
                        if (current.roles.isNotEmpty()) add(DetailTab.CAST)
                        if (related.any { it.metadata.isNotEmpty() }) add(DetailTab.RELATED)
                        if (current.isPlayableVideo || current.kind == Kind.SHOW || current.kind == Kind.SEASON) add(DetailTab.DETAILS)
                    }
                    if (available.isNotEmpty()) {
                        val selected = tab?.takeIf { it in available } ?: available.first()
                        item {
                            LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                                items(available) { t ->
                                    Column(Modifier.clickable { tab = t }, horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text(t.title, color = if (t == selected) Color.White else Color.White.copy(alpha = 0.55f), fontWeight = FontWeight.SemiBold)
                                        Spacer(Modifier.height(6.dp))
                                        Box(Modifier.width(28.dp).height(2.dp).background(if (t == selected) Color.White else Color.Transparent))
                                    }
                                }
                            }
                        }
                        when (selected) {
                            DetailTab.EPISODES -> if (current.kind == Kind.EPISODE) item { SeasonBrowser(current) } else {
                                itemsIndexed(children, key = { _, it -> it.id }) { _, ep -> EpisodeRow(ep) { nav.push(ep.route()) } }
                            }
                            DetailTab.SEASONS -> item { HubRow("Seasons", children) }
                            DetailTab.EXTRAS -> item { ExtrasGrid(extras) }
                            DetailTab.CAST -> item { CastGrid(current) }
                            DetailTab.RELATED -> related.filter { it.metadata.isNotEmpty() }.forEach { hub -> item(key = "rel" + hub.id) { HubRow(hub.title, hub.metadata) } }
                            DetailTab.DETAILS -> item { DetailsPanel(current) }
                        }
                    }
                } else {
                    if (current.kind == Kind.ARTIST && popular.isNotEmpty()) {
                        item { SectionTitle("Popular") }
                        itemsIndexed(popular, key = { _, it -> "pop" + it.id }) { i, t -> TrackRow(t, i + 1, showArt = true) { AudioPlayer.play(popular, i, AppState.selectedServerID ?: "") } }
                    }
                    when (current.kind) {
                        Kind.ARTIST -> if (children.isNotEmpty()) item {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                SectionTitle("Albums")
                                FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                    children.forEach { PosterCard(it) }
                                }
                            }
                        }
                        Kind.ALBUM -> itemsIndexed(children, key = { _, it -> it.id }) { i, t ->
                            SelectableRow(t.ratingKey, selection) {
                                TrackRow(t, t.index ?: (i + 1), showArt = false) { AudioPlayer.play(children, i, AppState.selectedServerID ?: "") }
                            }
                        }
                        Kind.PHOTO_ALBUM, Kind.COLLECTION -> item {
                            FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                children.forEach { PosterCard(it) }
                            }
                        }
                        else -> {}
                    }
                    if (current.roles.isNotEmpty()) item { CastRow(current) }
                    related.filter { it.metadata.isNotEmpty() }.forEach { hub -> item(key = "rel" + hub.id) { HubRow(hub.title, hub.metadata) } }
                    if (music) current.summary?.takeIf { it.isNotBlank() }?.let { s ->
                        item {
                            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("About", color = Color.White, style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold))
                                Text(s, color = Color.White.copy(alpha = 0.75f), maxLines = if (summaryExpanded) Int.MAX_VALUE else 4, overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.clickable { summaryExpanded = !summaryExpanded })
                            }
                        }
                    }
                }
            }
        }
        IconButton(onClick = { nav.pop() }, modifier = Modifier.statusBarsPadding().padding(8.dp).background(Color.Black.copy(alpha = 0.35f), CircleShape)) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White)
        }
        if (selection.isActive) Box(Modifier.align(Alignment.BottomCenter)) {
            BulkActionBar(children.filter { it.ratingKey in selection }, onDone = { selection.end() }) { selection.end() }
        }
    }
}

private fun Color.compositeOver(background: Color): Color {
    val a = alpha
    return Color(red * a + background.red * (1 - a), green * a + background.green * (1 - a), blue * a + background.blue * (1 - a))
}

private fun metaLine(item: PlexMetadata): String? {
    val parts = mutableListOf<String>()
    when (item.kind) {
        Kind.EPISODE -> {
            if (item.parentIndex != null && item.index != null) parts += "S${item.parentIndex} · E${item.index}"
            item.originallyAvailableAt?.let(parts::add)
        }
        Kind.SEASON -> item.leafCount?.let { parts += "$it episodes" }
        else -> item.year?.let { parts += "$it" }
    }
    if (item.kind != Kind.EPISODE) item.genres.firstOrNull()?.tag?.let(parts::add)
    Fmt.duration(item.duration)?.let(parts::add)
    if (item.kind == Kind.SHOW) item.childCount?.let { parts += "$it season${if (it == 1) "" else "s"}" }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

@Composable
private fun Header(item: PlexMetadata, tint: Color) {
    val nav = LocalNavigator.current
    Box(Modifier.fillMaxWidth().height(420.dp)) {
        PlexImage(if (item.kind == Kind.EPISODE) item.thumb ?: item.backdrop else item.backdrop ?: item.thumb, 1280, 900, Modifier.fillMaxSize(), background = Color.Transparent)
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.3f to Color.Transparent, 1f to tint)))
        Column(Modifier.align(Alignment.BottomStart).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val showLink: Pair<String, String?>? = when (item.kind) {
                Kind.EPISODE -> item.grandparentTitle?.let { it to item.grandparentRatingKey }
                Kind.SEASON -> item.parentTitle?.let { it to item.parentRatingKey }
                else -> null
            }
            showLink?.let { (title, key) ->
                Row(Modifier.clickable(enabled = key != null) { key?.let { nav.push(Route.Item(it, title)) } }, verticalAlignment = Alignment.CenterVertically) {
                    Text(title, color = Color.White.copy(alpha = 0.9f), fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodyMedium)
                    if (key != null) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Color.White.copy(alpha = 0.9f), modifier = Modifier.size(16.dp))
                }
            }
            Text(item.title.uppercase(), color = Color.White, fontSize = 32.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold, maxLines = 3, overflow = TextOverflow.Ellipsis)
            metaLine(item)?.let { Text(it, color = Color.White.copy(alpha = 0.75f), style = MaterialTheme.typography.bodyMedium) }
            MediaVersionChoice.revision
            QualityChips(item)
            val scores = item.externalScores
            if (scores.isNotEmpty()) ExternalScoresRow(scores)
        }
    }
}

@Composable
private fun MusicHeader(item: PlexMetadata, children: List<PlexMetadata>, tint: Color) {
    val nav = LocalNavigator.current
    if (item.kind == Kind.ARTIST) {
        Box(Modifier.fillMaxWidth().height(380.dp)) {
            PlexImage(item.backdrop ?: item.thumb, 1280, 900, Modifier.fillMaxSize(), icon = Icons.Default.Person, background = Color.Transparent)
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.35f to Color.Transparent, 1f to tint)))
            Text(item.title, color = Color.White, fontSize = 44.sp, lineHeight = 46.sp, fontWeight = FontWeight.ExtraBold, maxLines = 2,
                modifier = Modifier.align(Alignment.BottomStart).padding(horizontal = 16.dp))
        }
    } else {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 96.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            PlexImage(item.posterThumb, 600, 600, Modifier.align(Alignment.CenterHorizontally).widthIn(max = 250.dp).fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(4.dp)))
            Text(item.title, color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold, maxLines = 3)
            item.parentTitle?.let { artist ->
                Row(Modifier.clickable(enabled = item.parentRatingKey != null) { item.parentRatingKey?.let { nav.push(Route.Item(it, artist)) } },
                    verticalAlignment = Alignment.CenterVertically) {
                    PlexImage(item.parentThumb, 60, 60, Modifier.size(24.dp).clip(CircleShape), icon = Icons.Default.Person)
                    Spacer(Modifier.width(8.dp))
                    Text(artist, color = Color.White, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                }
            }
            val parts = mutableListOf("Album")
            item.year?.let { parts += "$it" }
            val songs = children.filter { it.kind == Kind.TRACK }
            if (songs.isNotEmpty()) {
                val minutes = songs.sumOf { it.duration ?: 0 } / 60_000
                parts += "${songs.size} song${if (songs.size == 1) "" else "s"}, " + if (minutes >= 60) "${minutes / 60}h ${minutes % 60}m" else "$minutes min"
            }
            Text(parts.joinToString(" · "), color = Cinema.muted, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun MusicActions(item: PlexMetadata, children: List<PlexMetadata>, select: () -> Unit) {
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }
    suspend fun tracks(): List<PlexMetadata> {
        val list = if (item.kind == Kind.ALBUM) children.filter { it.kind == Kind.TRACK } else emptyList()
        return list.ifEmpty { runCatching { AppState.browseAPI?.allLeaves(item.ratingKey) }.getOrNull().orEmpty() }
    }
    Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        PlayButton("Play", { scope.launch { AudioPlayer.play(tracks(), 0, AppState.selectedServerID ?: "") } })
        GlassCircle(Icons.Default.Shuffle, "Shuffle", { scope.launch { AudioPlayer.playShuffled(tracks(), AppState.selectedServerID ?: "") } })
        DownloadButton(item)
        var adding by remember { mutableStateOf(false) }
        Box {
            GlassCircle(Icons.Default.MoreHoriz, "More actions", { menu = true })
            ItemMenu(item, menu, extra = { dismiss ->
                androidx.compose.material3.DropdownMenuItem(text = { Text("Add to Playlist…") }, onClick = { dismiss(); adding = true })
                if (item.kind == Kind.ALBUM && children.any { it.kind == Kind.TRACK })
                    androidx.compose.material3.DropdownMenuItem(text = { Text("Select Songs") }, onClick = { dismiss(); select() })
            }) { menu = false }
        }
        if (adding) AddToPlaylistDialog(item) { adding = false }
    }
}

@Composable
private fun Actions(item: PlexMetadata, trailer: PlexMetadata?, reload: () -> Unit) {
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            when {
                item.isPlayableVideo -> {
                    val label = if (item.progress != null) "Resume" + (Fmt.remaining(item.duration, item.viewOffset)?.let { " · $it" } ?: "") else "Play"
                    PlayButton(label, { AppState.play(item) })
                    if (item.progress != null) GlassCircle(Icons.Default.Replay, "Play from Beginning", { AppState.play(item, fromStart = true) })
                }
                item.kind == Kind.SHOW || item.kind == Kind.SEASON -> PlayButton("Play", {
                    scope.launch {
                        val leaves = runCatching { AppState.api?.allLeaves(item.ratingKey) }.getOrNull().orEmpty()
                        val next = leaves.firstOrNull { it.viewOffset != null } ?: leaves.firstOrNull { (it.viewCount ?: 0) == 0 } ?: leaves.firstOrNull()
                        next?.let { AppState.play(it) }
                    }
                })
                item.kind == Kind.TRACK -> PlayButton("Play", { AppState.play(item) })
            }
            trailer?.let { t -> GlassCircle(Icons.Default.Movie, "Play Trailer", { AppState.play(t, fromStart = true) }) }
            if (item.kind !in setOf(Kind.PHOTO, Kind.COLLECTION, Kind.PLAYLIST)) DownloadButton(item)
            var adding by remember { mutableStateOf(false) }
            Box {
                GlassCircle(Icons.Default.MoreHoriz, "More actions", { menu = true })
                ItemMenu(item, menu, extra = if (item.kind == Kind.TRACK || item.isPlayableVideo) { dismiss ->
                    androidx.compose.material3.DropdownMenuItem(text = { Text("Add to Playlist…") }, onClick = { dismiss(); adding = true })
                } else null) { menu = false }
            }
            if (adding) AddToPlaylistDialog(item) { adding = false }
        }
        if (item.kind == Kind.SHOW || item.kind == Kind.SEASON) SmartDownloadControl(item)
        if (item.isPlayableVideo && item.media.size > 1) VersionPicker(item)
        if (item.kind in setOf(Kind.MOVIE, Kind.SHOW, Kind.SEASON, Kind.EPISODE, Kind.ARTIST, Kind.ALBUM, Kind.TRACK)) UserRating(item)
        val media = item.primaryMedia
        if (item.isPlayableVideo && media != null) {
            val problems = PlaybackDecider.incompatibilities(media, item.kind)
            if (problems.isNotEmpty()) {
                Row(Modifier.padding(horizontal = 16.dp).fillMaxWidth().background(Color.White.copy(alpha = 0.08f), RoundedCornerShape(12.dp))
                    .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(12.dp)).padding(10.dp)) {
                    Icon(Icons.Default.Info, null, tint = Color.White.copy(alpha = 0.85f), modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("This device can't play ${problems.joinToString(", ")}. It streams converted by your server.",
                        color = Color.White.copy(alpha = 0.85f), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

/** Your rating, 0–5 stars (Plex stores 0–10). */
@Composable
private fun UserRating(item: PlexMetadata) {
    val scope = rememberCoroutineScope()
    var rating by remember(item.ratingKey, item.userRating) { mutableStateOf(item.userRating) }
    Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Your Rating", color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.width(10.dp))
        (1..5).forEach { n ->
            val on = (rating ?: 0.0) >= n * 2
            Icon(if (on) Icons.Default.Star else Icons.Default.StarBorder, "$n star${if (n == 1) "" else "s"}", tint = if (on) Cinema.accent else Color.White.copy(alpha = 0.5f),
                modifier = Modifier.size(28.dp).clickable {
                    val new = if (rating == n * 2.0) null else n * 2.0
                    rating = new
                    scope.launch {
                        try { AppState.api?.rate(item.ratingKey, new) } catch (e: Exception) { AppState.actionError = e.message; rating = item.userRating }
                    }
                })
        }
    }
}

@Composable
private fun VersionPicker(item: PlexMetadata) {
    var open by remember { mutableStateOf(false) }
    MediaVersionChoice.revision
    val current = item.media.indexOfFirst { it.id == item.primaryMedia?.id }.coerceAtLeast(0)
    Box(Modifier.padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth().background(Color.White.copy(alpha = 0.08f), RoundedCornerShape(12.dp)).clickable { open = true }.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(item.primaryMedia?.versionLabel() ?: "", color = Color.White, style = MaterialTheme.typography.bodyMedium)
                Text("Version ${current + 1} of ${item.media.size}", color = Color.White.copy(alpha = 0.6f), style = MaterialTheme.typography.labelSmall)
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Color.White.copy(alpha = 0.6f))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            item.media.forEach { m ->
                DropdownMenuItem(text = { Text(m.versionLabel()) }, trailingIcon = { if (m.id == item.primaryMedia?.id) Icon(Icons.Default.Check, null, tint = Cinema.accent) },
                    onClick = { MediaVersionChoice.choose(m, item); open = false })
            }
        }
    }
}

@Composable
private fun StreamPickers(item: PlexMetadata, reload: () -> Unit) {
    val part = item.primaryPart ?: return
    if (!AppState.isOnline || (part.audioStreams.size <= 1 && part.subtitleStreams.isEmpty())) return
    val scope = rememberCoroutineScope()
    var audioMenu by remember { mutableStateOf(false) }
    var subMenu by remember { mutableStateOf(false) }
    Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (part.audioStreams.size > 1) Box {
            PickerChip(Icons.AutoMirrored.Filled.VolumeUp, part.selectedAudio?.label ?: "Audio") { audioMenu = true }
            DropdownMenu(expanded = audioMenu, onDismissRequest = { audioMenu = false }) {
                part.audioStreams.forEach { s ->
                    DropdownMenuItem(text = { Text(s.label) }, trailingIcon = { if (s.id == part.selectedAudio?.id) Icon(Icons.Default.Check, null, tint = Cinema.accent) }, onClick = {
                        audioMenu = false
                        scope.launch { runCatching { AppState.api?.selectStreams(part.id, s.id, null) }; reload() }
                    })
                }
            }
        }
        if (part.subtitleStreams.isNotEmpty()) Box {
            PickerChip(Icons.Default.ClosedCaption, part.selectedSubtitle?.label ?: "Subtitles Off") { subMenu = true }
            DropdownMenu(expanded = subMenu, onDismissRequest = { subMenu = false }) {
                DropdownMenuItem(text = { Text("None") }, trailingIcon = { if (part.selectedSubtitle == null) Icon(Icons.Default.Check, null, tint = Cinema.accent) }, onClick = {
                    subMenu = false
                    scope.launch { runCatching { AppState.api?.selectStreams(part.id, null, 0) }; reload() }
                })
                part.subtitleStreams.forEach { s ->
                    DropdownMenuItem(text = { Text(s.label) }, trailingIcon = { if (s.id == part.selectedSubtitle?.id) Icon(Icons.Default.Check, null, tint = Cinema.accent) }, onClick = {
                        subMenu = false
                        scope.launch { runCatching { AppState.api?.selectStreams(part.id, null, s.id) }; reload() }
                    })
                }
            }
        }
    }
}

@Composable
private fun PickerChip(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    Row(Modifier.widthIn(max = 200.dp).background(Color.White.copy(alpha = 0.1f), RoundedCornerShape(8.dp)).clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = Cinema.accent, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(label, color = Cinema.accent, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** An episode's page: the season's episodes, with a season switcher. */
@Composable
private fun SeasonBrowser(episode: PlexMetadata) {
    val nav = LocalNavigator.current
    var seasons by remember { mutableStateOf<List<PlexMetadata>>(emptyList()) }
    var season by remember { mutableStateOf(episode.parentRatingKey) }
    var episodes by remember { mutableStateOf<List<PlexMetadata>>(emptyList()) }
    var menu by remember { mutableStateOf(false) }
    LaunchedEffect(episode.grandparentRatingKey) {
        episode.grandparentRatingKey?.let { show -> seasons = runCatching { AppState.browseAPI?.children(show) }.getOrNull().orEmpty().filter { it.kind == Kind.SEASON } }
    }
    LaunchedEffect(season) { season?.let { s -> episodes = runCatching { AppState.browseAPI?.children(s) }.getOrNull().orEmpty() } }
    Column {
        Row(Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Episodes", color = Color.White, style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold), modifier = Modifier.weight(1f))
            if (seasons.size > 1) Box {
                Text(seasons.firstOrNull { it.ratingKey == season }?.title ?: "Season", color = Cinema.accent, modifier = Modifier.clickable { menu = true })
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    seasons.forEach { s -> DropdownMenuItem(text = { Text(s.title) }, onClick = { season = s.ratingKey; menu = false }) }
                }
            }
        }
        episodes.forEach { ep ->
            val here = ep.ratingKey == episode.ratingKey
            EpisodeRow(ep, current = here) { if (!here) nav.push(ep.route()) else AppState.play(ep) }
            if (here) Text("Now Viewing", color = Cinema.accent, fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 178.dp))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExtrasGrid(extras: List<PlexMetadata>) {
    FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        extras.forEach { extra ->
            Column(Modifier.width(220.dp).clickable { AppState.play(extra, fromStart = true) }) {
                Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(10.dp))) {
                    PlexImage(extra.thumb, 480, 270, Modifier.fillMaxSize())
                    Fmt.duration(extra.duration)?.let {
                        Text(it, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp).background(Color.Black.copy(alpha = 0.6f), CircleShape).padding(horizontal = 6.dp, vertical = 2.dp))
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(extra.title, color = Color.White, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(PlexMetadata.extraKind(extra.subtype), color = Cinema.muted, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun Person(tag: net.jwalter.lotsofmedia.plex.PlexTag, size: Int) {
    val nav = LocalNavigator.current
    Column(Modifier.width((size + 14).dp).clickable(enabled = tag.filter != null || tag.id != null) {
        nav.push(Route.Person(tag.tag, tag.filter ?: "actor=${tag.id}", tag.thumb))
    }, horizontalAlignment = Alignment.CenterHorizontally) {
        PlexImage(tag.thumb, 180, 180, Modifier.size(size.dp).clip(CircleShape), icon = Icons.Default.Person)
        Spacer(Modifier.height(4.dp))
        Text(tag.tag, color = Color.White, style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(tag.role ?: "", color = Color.White.copy(alpha = 0.6f), style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CastGrid(item: PlexMetadata) {
    FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item.roles.take(30).forEach { Person(it, 78) }
    }
}

@Composable
private fun CastRow(item: PlexMetadata) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionTitle("Cast")
        LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(item.roles.take(20)) { Person(it, 72) }
        }
    }
}

@Composable
private fun DetailsPanel(item: PlexMetadata) {
    MediaVersionChoice.revision
    val rows = buildList {
        if (item.directors.isNotEmpty()) add("Director" to item.directors.take(2).joinToString(", ") { it.tag })
        if (item.genres.isNotEmpty()) add("Genres" to item.genres.take(4).joinToString(", ") { it.tag })
        item.studio?.let { add("Studio" to it) }
        item.originallyAvailableAt?.let { add("Released" to it) }
        val media = item.primaryMedia
        val part = media?.parts?.firstOrNull()
        if (media != null && part != null) {
            val video = part.videoStream
            val v = listOfNotNull(media.videoCodec?.uppercase(), media.resolutionLabel).toMutableList()
            if (video?.doviPresent == true) v += "Dolby Vision" else if (video?.colorTrc == "smpte2084") v += "HDR10"
            media.bitrate?.let { v += "%.1f Mbps".format(it / 1000.0) }
            if (v.isNotEmpty()) add("Video" to v.joinToString(" · "))
            (part.selectedAudio ?: part.audioStreams.firstOrNull())?.let { add("Audio" to it.label) } ?: media.audioCodec?.let { add("Audio" to it.uppercase()) }
            val subs = part.subtitleStreams.map { it.language ?: it.label }.distinct()
            if (subs.isNotEmpty()) add("Subtitles" to subs.take(6).joinToString(", "))
            val file = listOfNotNull((part.container ?: media.container)?.uppercase(), part.size?.let(Fmt::bytes))
            if (file.isNotEmpty()) add("File" to file.joinToString(" · "))
            val problems = PlaybackDecider.incompatibilities(media, item.kind)
            add("Playback" to if (problems.isEmpty()) "Plays as the original file" else "Converted by your server (${problems.joinToString(", ")})")
        }
        if ((item.kind == Kind.SHOW || item.kind == Kind.SEASON) && item.leafCount != null) add("Episodes" to "${item.leafCount} (${item.viewedLeafCount ?: 0} watched)")
    }
    Column(Modifier.padding(horizontal = 16.dp)) {
        rows.forEachIndexed { i, (k, v) ->
            Row(Modifier.padding(vertical = 10.dp)) {
                Text(k.uppercase(), color = Color.White.copy(alpha = 0.55f), fontSize = 11.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace,
                    modifier = Modifier.width(96.dp))
                Text(v, color = Color.White, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            }
            if (i < rows.lastIndex) HorizontalDivider(color = Color.White.copy(alpha = 0.1f))
        }
    }
}
