package net.jwalter.lotsofmedia.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Photo
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.SubcomposeAsyncImage
import kotlinx.coroutines.launch
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.app.ConnectionStatus
import net.jwalter.lotsofmedia.plex.ExternalScore
import net.jwalter.lotsofmedia.plex.Kind
import net.jwalter.lotsofmedia.plex.PlexMetadata

/** Artwork from the server's photo transcoder, with a quiet placeholder. */
@Composable
fun PlexImage(path: String?, width: Int, height: Int, modifier: Modifier = Modifier, icon: ImageVector = Icons.Default.Movie,
              background: Color = Cinema.placeholder, contentScale: ContentScale = ContentScale.Crop) {
    val url = AppState.imageUrl(path, width, height)
    Box(modifier.background(background), contentAlignment = Alignment.Center) {
        if (url == null) {
            Icon(icon, null, tint = Cinema.muted.copy(alpha = 0.6f), modifier = Modifier.size(28.dp))
        } else {
            SubcomposeAsyncImage(
                model = url, contentDescription = null, contentScale = contentScale, modifier = Modifier.fillMaxSize(),
                error = { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Icon(icon, null, tint = Cinema.muted.copy(alpha = 0.6f)) } },
            )
        }
    }
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier, trailing: (@Composable () -> Unit)? = null) {
    Row(modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold, fontSize = 20.sp), color = Color.White,
            modifier = Modifier.weight(1f))
        trailing?.invoke()
    }
}

/** The connected server's name, styled identically wherever it appears. */
@Composable
fun ServerLabel(modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Default.Dns, null, tint = Cinema.muted, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(AppState.selectedServer?.name ?: "No server", color = Cinema.muted, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
    }
}

@Composable
fun EmptyState(title: String, icon: ImageVector, message: String, modifier: Modifier = Modifier, action: (@Composable () -> Unit)? = null) {
    Column(modifier.fillMaxWidth().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(icon, null, tint = Cinema.muted, modifier = Modifier.size(44.dp))
        Spacer(Modifier.height(12.dp))
        Text(title, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold), color = Color.White)
        Spacer(Modifier.height(6.dp))
        Text(message, color = Cinema.muted, style = MaterialTheme.typography.bodyMedium, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        action?.let { Spacer(Modifier.height(12.dp)); it() }
    }
}

/** Why the server can't be reached, with a retry, in place of content that can't load. */
@Composable
fun ConnectionNotice() {
    val scope = rememberCoroutineScope()
    val status = AppState.status
    val message = when {
        !AppState.isNetworkConnected -> "You're offline. Downloads are in the Downloads tab."
        status is ConnectionStatus.Failed -> "Couldn't reach ${AppState.selectedServer?.name ?: "the server"}. ${status.message}"
        AppState.selectedServer == null -> "Choose a server in Settings."
        else -> return
    }
    EmptyState("Can't Connect", Icons.Default.CloudOff, message) {
        if (AppState.selectedServer != null) {
            Button(onClick = { scope.launch { AppState.connect() } }, colors = ButtonDefaults.buttonColors(Cinema.accent, Color.Black)) { Text("Try Again") }
        }
    }
}

fun connectionProblem(): Boolean = !AppState.isNetworkConnected || AppState.status is ConnectionStatus.Failed || AppState.selectedServer == null

/** The green Play / Resume pill. */
@Composable
fun PlayButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector = Icons.Default.PlayArrow) {
    Button(onClick = onClick, modifier = modifier.height(48.dp), shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Cinema.accent, contentColor = Color.Black),
        contentPadding = PaddingValues(horizontal = 22.dp)) {
        Icon(icon, null, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(6.dp))
        Text(text, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Round glass button beside Play. */
@Composable
fun GlassCircle(icon: ImageVector, label: String, onClick: () -> Unit, modifier: Modifier = Modifier, tint: Color = Color.White) {
    Box(modifier.size(48.dp).clip(CircleShape).background(Cinema.glass).border(1.dp, Cinema.border, CircleShape).clickable(onClick = onClick),
        contentAlignment = Alignment.Center) {
        Icon(icon, label, tint = tint, modifier = Modifier.size(22.dp))
    }
}

@Composable
fun ProgressBar(progress: Double, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(3.dp).background(Color.White.copy(alpha = 0.25f))) {
        Box(Modifier.fillMaxWidth(progress.toFloat()).height(3.dp).background(Cinema.accent))
    }
}

@Composable
private fun BoxScope.WatchBadges(item: PlexMetadata) {
    val unwatched = item.unwatchedCount
    if (item.kind == Kind.SHOW || item.kind == Kind.SEASON) {
        if (unwatched != null && unwatched > 0) {
            Text("$unwatched", color = Color.Black, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.TopEnd).padding(5.dp).background(Cinema.accent, RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 1.dp))
        } else if (item.isWatched) WatchedCheck()
    } else if (item.isWatched && item.isPlayableVideo) WatchedCheck()
    item.progress?.let { ProgressBar(it, Modifier.align(Alignment.BottomCenter)) }
}

@Composable
private fun BoxScope.WatchedCheck() {
    Box(Modifier.align(Alignment.TopEnd).padding(5.dp).size(20.dp).background(Cinema.accent, CircleShape), contentAlignment = Alignment.Center) {
        Icon(Icons.Default.Check, "Watched", tint = Color.Black, modifier = Modifier.size(14.dp))
    }
}

/** A poster with its title and year under it; square for music. Long-press for actions. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PosterCard(item: PlexMetadata, width: Dp = Cinema.GRID_POSTER_WIDTH.dp, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    val nav = LocalNavigator.current
    var menu by remember { mutableStateOf(false) }
    val square = item.kind in setOf(Kind.ARTIST, Kind.ALBUM, Kind.TRACK, Kind.PLAYLIST)
    val density = LocalDensity.current
    val px = with(density) { width.roundToPx() }
    Column(modifier.width(width).combinedClickable(onClick = { onClick?.invoke() ?: open(item, nav) }, onLongClick = { menu = true })) {
        Box(Modifier.fillMaxWidth().aspectRatio(if (square) 1f else 2f / 3f).clip(RoundedCornerShape(if (item.kind == Kind.ARTIST) 999.dp else 10.dp))) {
            PlexImage(item.posterThumb, px * 2, if (square) px * 2 else px * 3, Modifier.fillMaxSize(), icon = placeholderIcon(item.kind))
            WatchBadges(item)
        }
        Spacer(Modifier.height(6.dp))
        Text(item.displayTitle, color = Color.White, style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        item.subtitleLine?.let { Text(it, color = Cinema.muted, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        ItemMenu(item, menu) { menu = false }
    }
}

/** A 16:9 card (episodes, Continue Watching, clips). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun WideCard(item: PlexMetadata, width: Dp = 240.dp, onClick: (() -> Unit)? = null, extraMenu: (@Composable (() -> Unit) -> Unit)? = null) {
    val nav = LocalNavigator.current
    var menu by remember { mutableStateOf(false) }
    val px = with(LocalDensity.current) { width.roundToPx() }
    Column(Modifier.width(width).combinedClickable(onClick = { onClick?.invoke() ?: open(item, nav) }, onLongClick = { menu = true })) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(10.dp))) {
            PlexImage(if (item.kind == Kind.EPISODE) item.thumb ?: item.backdrop else item.backdrop ?: item.thumb, px * 2, px * 9 / 8, Modifier.fillMaxSize())
            WatchBadges(item)
        }
        Spacer(Modifier.height(6.dp))
        Text(item.displayTitle, color = Color.White, style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium), maxLines = 1, overflow = TextOverflow.Ellipsis)
        val sub = listOfNotNull(item.subtitleLine, net.jwalter.lotsofmedia.plex.Fmt.remaining(item.duration, item.viewOffset)).joinToString(" · ")
        if (sub.isNotEmpty()) Text(sub, color = Cinema.muted, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        ItemMenu(item, menu, extra = extraMenu) { menu = false }
    }
}

fun open(item: PlexMetadata, nav: Navigator) {
    when {
        item.kind == Kind.TRACK -> AppState.play(item)
        item.kind == Kind.CLIP -> AppState.play(item)
        else -> nav.push(item.route())
    }
}

/** Long-press actions shared by every card (the iOS context menu). */
@Composable
fun ItemMenu(item: PlexMetadata, expanded: Boolean, extra: (@Composable (() -> Unit) -> Unit)? = null, dismiss: () -> Unit) {
    val nav = LocalNavigator.current
    val scope = rememberCoroutineScope()
    DropdownMenu(expanded = expanded, onDismissRequest = dismiss) {
        if (item.kind != Kind.PHOTO && item.kind != Kind.PHOTO_ALBUM) CollectionMenuItems(item, dismiss)
        if (item.isPlayableVideo) {
            DropdownMenuItem(text = { Text(if (item.progress != null) "Resume" else "Play") }, onClick = { dismiss(); AppState.play(item) })
            if (item.progress != null) DropdownMenuItem(text = { Text("Play from Beginning") }, onClick = { dismiss(); AppState.play(item, fromStart = true) })
        }
        if (item.kind == Kind.TRACK) {
            DropdownMenuItem(text = { Text("Play Next") }, onClick = { dismiss(); AppState.addToQueue(item, true) })
            DropdownMenuItem(text = { Text("Add to Queue") }, onClick = { dismiss(); AppState.addToQueue(item, false) })
        }
        if (item.kind in setOf(Kind.MOVIE, Kind.EPISODE, Kind.SHOW, Kind.SEASON, Kind.CLIP)) {
            DropdownMenuItem(text = { Text(if (item.isWatched) "Mark as Unwatched" else "Mark as Watched") }, onClick = {
                dismiss(); scope.launch { AppState.markWatched(item, !item.isWatched) }
            })
        }
        if (item.kind == Kind.EPISODE) item.grandparentRatingKey?.let { show ->
            DropdownMenuItem(text = { Text("Go to Show") }, onClick = { dismiss(); nav.push(Route.Item(show, item.grandparentTitle ?: "")) })
        }
        if (item.kind == Kind.EPISODE) item.parentRatingKey?.let { season ->
            DropdownMenuItem(text = { Text("Go to Season") }, onClick = { dismiss(); nav.push(Route.Item(season, item.parentTitle ?: "")) })
        }
        if (item.kind == Kind.TRACK) item.parentRatingKey?.let { album ->
            DropdownMenuItem(text = { Text("Go to Album") }, onClick = { dismiss(); nav.push(Route.Item(album, item.parentTitle ?: "")) })
        }
        if (item.kind == Kind.TRACK || item.kind == Kind.ALBUM) item.grandparentRatingKey?.let { artist ->
            DropdownMenuItem(text = { Text("Go to Artist") }, onClick = { dismiss(); nav.push(Route.Item(artist, item.grandparentTitle ?: "")) })
        }
        if (item.kind == Kind.ALBUM) item.parentRatingKey?.let { artist ->
            DropdownMenuItem(text = { Text("Go to Artist") }, onClick = { dismiss(); nav.push(Route.Item(artist, item.parentTitle ?: "")) })
        }
        extra?.invoke(dismiss)
    }
}

/** The placeholder shown while an item has no artwork. */
fun placeholderIcon(kind: Kind): ImageVector = when (kind) {
    Kind.ARTIST -> Icons.Default.Person
    Kind.ALBUM, Kind.TRACK -> Icons.Default.MusicNote
    Kind.PLAYLIST -> Icons.AutoMirrored.Filled.QueueMusic
    Kind.SHOW, Kind.SEASON, Kind.EPISODE -> Icons.Default.Tv
    Kind.PHOTO, Kind.PHOTO_ALBUM -> Icons.Default.Photo
    else -> Icons.Default.Movie
}

/** A titled row of posters (or wide cards), with "See All" when the server has more. */
@Composable
fun HubRow(title: String, items: List<PlexMetadata>, wide: Boolean = false, more: Route? = null) {
    val nav = LocalNavigator.current
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionTitle(title) {
            if (more != null) {
                TextButton(onClick = { nav.push(more) }) {
                    Text("See All", color = Cinema.accent)
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Cinema.accent)
                }
            }
        }
        LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(items, key = { it.id }) { item ->
                if (wide || item.kind == Kind.EPISODE || item.kind == Kind.CLIP) WideCard(item) else PosterCard(item)
            }
        }
    }
}

/** 4K · HDR · 5.1 · PG-13 badges. */
@Composable
fun QualityChips(item: PlexMetadata, includeRating: Boolean = true) {
    val media = item.primaryMedia
    val video = media?.parts?.firstOrNull()?.videoStream
    val chips = buildList {
        media?.resolutionLabel?.let { add(it) }
        when {
            video?.doviPresent == true -> add("Dolby Vision")
            video?.colorTrc == "smpte2084" -> add("HDR10")
            video?.colorTrc == "arib-std-b67" -> add("HLG")
        }
        media?.audioChannels?.let { if (it >= 6) add(if (it == 8) "7.1" else "5.1") }
        if (includeRating) item.contentRating?.let { add(it) }
    }
    if (chips.isEmpty()) return
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        chips.forEach {
            Text(it, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.border(1.dp, Color.White.copy(alpha = 0.5f), RoundedCornerShape(4.dp)).padding(horizontal = 5.dp, vertical = 1.dp))
        }
    }
}

@Composable
fun ExternalScoresRow(scores: List<ExternalScore>) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        scores.forEach { s ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                val (badge, color) = when (s.site) {
                    ExternalScore.Site.IMDB -> "IMDb" to Color(0xFFF5C518)
                    ExternalScore.Site.TOMATOES -> (if (s.positive) "🍅" else "🟢") to Color.Transparent
                    ExternalScore.Site.TOMATOES_AUDIENCE -> (if (s.positive) "🍿" else "🥤") to Color.Transparent
                    ExternalScore.Site.TMDB -> "TMDB" to Color(0xFF01D277)
                    ExternalScore.Site.TVDB -> "TVDB" to Color(0xFF6CD491)
                    ExternalScore.Site.COMMUNITY -> "★" to Color.Transparent
                }
                Text(badge, color = Color.Black, fontSize = 10.sp, fontWeight = FontWeight.Black,
                    modifier = Modifier.background(color, RoundedCornerShape(3.dp)).padding(horizontal = if (color == Color.Transparent) 0.dp else 3.dp))
                Spacer(Modifier.width(4.dp))
                Text(s.text, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
fun LoadingBox(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().padding(top = 120.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Cinema.accent) }
}

/** The loading shape of Home, instead of a spinner that jumps to content. */
@Composable
fun SkeletonRow(wide: Boolean = false) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.padding(horizontal = 16.dp).width(160.dp).height(20.dp).clip(RoundedCornerShape(6.dp)).background(Cinema.surface))
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            repeat(4) {
                Box(Modifier.width(if (wide) 240.dp else Cinema.GRID_POSTER_WIDTH.dp).aspectRatio(if (wide) 16f / 9f else 2f / 3f)
                    .clip(RoundedCornerShape(10.dp)).background(Cinema.surface))
            }
        }
    }
}

fun Modifier.cardShape(shape: Shape = RoundedCornerShape(14.dp)) = this.clip(shape).background(Cinema.surface).border(1.dp, Cinema.border, shape)

val heroGradient = Brush.verticalGradient(0.35f to Color.Transparent, 0.97f to Cinema.background)
