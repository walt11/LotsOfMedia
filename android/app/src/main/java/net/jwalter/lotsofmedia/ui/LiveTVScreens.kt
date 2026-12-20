package net.jwalter.lotsofmedia.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.ChildCare
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Newspaper
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RadioButtonChecked
import androidx.compose.material.icons.filled.SportsSoccer
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.ViewModule
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.SettingsInputAntenna
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.downloads.DownloadManager
import net.jwalter.lotsofmedia.livetv.GuideCategory
import net.jwalter.lotsofmedia.livetv.LiveAiring
import net.jwalter.lotsofmedia.livetv.LiveChannel
import net.jwalter.lotsofmedia.livetv.LiveFmt
import net.jwalter.lotsofmedia.livetv.LiveLauncher
import net.jwalter.lotsofmedia.livetv.LiveSubscription
import net.jwalter.lotsofmedia.livetv.LiveTVStore
import net.jwalter.lotsofmedia.livetv.Notifier
import net.jwalter.lotsofmedia.livetv.RecordingOption
import net.jwalter.lotsofmedia.livetv.ScheduledRecording
import net.jwalter.lotsofmedia.livetv.liveProgram
import net.jwalter.lotsofmedia.livetv.nowSeconds
import net.jwalter.lotsofmedia.livetv.recordingOptions
import net.jwalter.lotsofmedia.plex.PlexMetadata

private enum class LiveMode(val title: String) { ON_NOW("On Now"), GUIDE("Guide"), RECORDINGS("Recordings") }

/** The current time in seconds, ticking every `periodSeconds`. */
@Composable
private fun rememberNow(periodSeconds: Long): Long {
    var now by remember { mutableLongStateOf(nowSeconds()) }
    LaunchedEffect(periodSeconds) { while (true) { delay(periodSeconds * 1000); now = nowSeconds() } }
    return now
}

// MARK: - Live tab

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LiveTVScreen() {
    val store = LiveTVStore
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    var mode by remember { mutableStateOf(LiveMode.ON_NOW) }
    var selected by remember { mutableStateOf<LiveAiring?>(null) }
    var newCollectionFor by remember { mutableStateOf<LiveChannel?>(null) }
    var refreshing by remember { mutableStateOf(false) }

    suspend fun reload(force: Boolean) { AppState.api?.let { store.refresh(it, force) } }
    // Also when the app comes back after a while (contentVersion), so the guide isn't stale.
    LaunchedEffect(AppState.api?.baseUrl, AppState.contentVersion) { reload(false) }
    LaunchedEffect(mode) { focus.clearFocus() }

    Column(Modifier.fillMaxSize().background(Cinema.background).statusBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Live TV", color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            if (store.isLoadingGuide) CircularProgressIndicator(color = Cinema.accent, strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
        }
        if (mode != LiveMode.RECORDINGS) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    store.channelQuery, { store.channelQuery = it }, placeholder = { Text("Filter channels") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done),
                    keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { focus.clearFocus() }),
                    trailingIcon = if (store.channelQuery.isNotEmpty()) ({
                        IconButton(onClick = { store.channelQuery = "" }) { Icon(Icons.Default.Cancel, "Clear filter", tint = Cinema.muted) }
                    }) else null,
                    modifier = Modifier.weight(1f).height(52.dp),
                )
                store.lastChannel?.let { last ->
                    TextButton(onClick = { LiveLauncher.watch(context, last) }) {
                        Icon(Icons.AutoMirrored.Filled.Undo, "Return to ${last.title}", tint = Cinema.accent, modifier = Modifier.size(18.dp))
                        Text(" ${last.number}", color = Cinema.accent)
                    }
                }
            }
            LiveFilterBar()
            if (store.visibleChannels.isEmpty() && store.channels.isNotEmpty()) {
                Text("No matching channels. Clear the filter, or press and hold a channel to add it to Favorites or a collection.",
                    color = Cinema.muted, fontSize = 12.sp, modifier = Modifier.padding(16.dp))
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(22.dp)) {
            LiveMode.entries.forEach { m ->
                val on = m == mode
                Column(Modifier.clickable { mode = m; focus.clearFocus() }, horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(m.title, fontSize = 15.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold, color = if (on) Color.White else Cinema.muted)
                    Spacer(Modifier.height(6.dp))
                    Box(Modifier.width(if (on) 40.dp else 0.dp).height(3.dp).background(Cinema.accent, CircleShape))
                }
            }
        }
        PullToRefreshBox(isRefreshing = refreshing, onRefresh = {
            scope.launch { refreshing = true; reload(true); refreshing = false }
        }, modifier = Modifier.weight(1f)) {
            if (store.channels.isEmpty()) {
                val error = store.error
                if (error != null) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                        EmptyState("Live TV Unavailable", Icons.Default.SettingsInputAntenna, error)
                    }
                } else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Cinema.accent) }
            } else when (mode) {
                LiveMode.ON_NOW -> OnNowList({ selected = it }, { newCollectionFor = it })
                LiveMode.GUIDE -> GuideView({ selected = it }, { newCollectionFor = it })
                LiveMode.RECORDINGS -> RecordingsList { selected = it }
            }
        }
    }

    selected?.let { airing -> ProgramSheet(airing, onDismiss = { selected = null }) { ch -> selected = null; LiveLauncher.watch(context, ch) } }
    newCollectionFor?.let { ch ->
        var name by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { newCollectionFor = null }, containerColor = Cinema.surface,
            title = { Text("New Collection") },
            text = { TextField(name, { name = it }, placeholder = { Text("Name") }, singleLine = true) },
            confirmButton = { TextButton(onClick = { store.createCollection(name, ch.id); newCollectionFor = null }) { Text("Create", color = Cinema.accent) } },
            dismissButton = { TextButton(onClick = { newCollectionFor = null }) { Text("Cancel", color = Cinema.accent) } },
        )
    }
}

// MARK: - Shared bits

private fun GuideCategory.icon(): ImageVector = when (this) {
    GuideCategory.MOVIES -> Icons.Default.Movie
    GuideCategory.SPORTS -> Icons.Default.SportsSoccer
    GuideCategory.NEWS -> Icons.Default.Newspaper
    GuideCategory.KIDS -> Icons.Default.ChildCare
    GuideCategory.SERIES -> Icons.Default.Tv
}

/** All Channels, Favorites, your collections, then program categories. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LiveFilterBar() {
    val store = LiveTVStore
    LazyRow(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        item { Pill("All", null, !store.favoritesOnly && store.collectionFilter == null) { store.favoritesOnly = false; store.collectionFilter = null } }
        item { Pill("Favorites", Icons.Default.Star, store.favoritesOnly) { store.favoritesOnly = !store.favoritesOnly } }
        items(store.collectionNames) { name ->
            var menu by remember { mutableStateOf(false) }
            Box {
                Pill(name, Icons.Default.Layers, store.collectionFilter == name, onLongClick = { menu = true }) {
                    store.collectionFilter = if (store.collectionFilter == name) null else name
                }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem(text = { Text("Delete Collection", color = Color(0xFFFF6B6B)) }, leadingIcon = { Icon(Icons.Default.Delete, null) },
                        onClick = { menu = false; store.deleteCollection(name) })
                }
            }
        }
        item { Box(Modifier.width(1.dp).height(22.dp).background(Cinema.border)) }
        items(GuideCategory.entries) { c ->
            Pill(c.title, c.icon(), store.category == c) { store.category = if (store.category == c) null else c }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Pill(title: String, icon: ImageVector?, on: Boolean, onLongClick: (() -> Unit)? = null, onClick: () -> Unit) {
    Row(Modifier.clip(CircleShape).background(if (on) Cinema.accent else Color.White.copy(alpha = 0.08f))
        .combinedClickable(onLongClick = onLongClick, onClick = onClick).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        val color = if (on) Color.Black else Color.White
        if (icon != null) { Icon(icon, null, tint = color, modifier = Modifier.size(14.dp)); Spacer(Modifier.width(4.dp)) }
        Text(title, color = color, fontSize = 14.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal)
    }
}

/** Long-press menu for a channel: favorite it and add it to collections. */
@Composable
private fun ChannelMenu(channel: LiveChannel, expanded: Boolean, onDismiss: () -> Unit, onNewCollection: (LiveChannel) -> Unit) {
    val store = LiveTVStore
    DropdownMenu(expanded, onDismiss) {
        val fav = channel.id in store.favoriteIDs
        DropdownMenuItem(text = { Text(if (fav) "Remove from Favorites" else "Add to Favorites") },
            leadingIcon = { Icon(if (fav) Icons.Default.StarBorder else Icons.Default.Star, null) },
            onClick = { onDismiss(); store.toggleFavorite(channel) })
        store.collectionNames.forEach { name ->
            val inIt = channel.id in store.channels(name)
            DropdownMenuItem(text = { Text(if (inIt) "Remove from $name" else "Add to $name") }, leadingIcon = { Icon(Icons.Default.Layers, null) },
                onClick = { onDismiss(); store.toggle(channel.id, name) })
        }
        DropdownMenuItem(text = { Text("New Collection…") }, leadingIcon = { Icon(Icons.Default.Add, null) },
            onClick = { onDismiss(); onNewCollection(channel) })
    }
}

@Composable
fun ChannelLogo(channel: LiveChannel, size: Int = 44) {
    Box(Modifier.size(size.dp).clip(RoundedCornerShape(8.dp)).background(Color.White.copy(alpha = 0.08f)), contentAlignment = Alignment.Center) {
        Text(channel.number, color = Color.White.copy(alpha = 0.8f), fontSize = (size * 0.28).sp, fontWeight = FontWeight.Bold)
        val thumb = channel.thumb
        if (!thumb.isNullOrEmpty()) {
            AsyncImage(model = if (thumb.startsWith("http")) thumb else AppState.imageUrl(thumb, size * 3, size * 3), contentDescription = null,
                contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize().padding((size * 0.12).dp))
        }
    }
}

/** Small red dot / label for airings set to record. */
@Composable
private fun RecordBadge(state: LiveTVStore.RecordState, compact: Boolean = true) {
    when (state) {
        LiveTVStore.RecordState.NONE -> {}
        LiveTVStore.RecordState.RECORDING -> Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.FiberManualRecord, null, tint = Color.Red, modifier = Modifier.size(11.dp))
            Text(if (compact) " REC" else " Recording", color = Color.Red, fontSize = 10.sp, fontWeight = FontWeight.Black)
        }
        LiveTVStore.RecordState.SCHEDULED -> Icon(Icons.Default.FiberManualRecord, "Will record", tint = Color.Red, modifier = Modifier.size(11.dp))
        LiveTVStore.RecordState.SERIES -> Icon(Icons.Default.RadioButtonChecked, "Series recording", tint = Color.Red, modifier = Modifier.size(11.dp))
    }
}

// MARK: - On Now

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun OnNowList(select: (LiveAiring) -> Unit, onNewCollection: (LiveChannel) -> Unit) {
    val store = LiveTVStore
    val context = LocalContext.current
    val now = rememberNow(30)
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        items(store.visibleChannels, key = { it.id }) { ch ->
            val airing = store.current(ch.id, now)
            val next = store.next(ch.id, now)
            var menu by remember { mutableStateOf(false) }
            Box {
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Cinema.glass)
                    .combinedClickable(onLongClick = { menu = true }) { airing?.let(select) }.padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    val fav = ch.id in store.favoriteIDs
                    IconButton(onClick = { store.toggleFavorite(ch) }, modifier = Modifier.size(36.dp)) {
                        Icon(if (fav) Icons.Default.Star else Icons.Default.StarBorder,
                            if (fav) "Remove ${ch.title} from favorites" else "Favorite ${ch.title}", tint = Cinema.accent)
                    }
                    Box(Modifier.size(128.dp, 72.dp).clip(RoundedCornerShape(10.dp)).clickable { LiveLauncher.watch(context, ch) }) {
                        PlexImage(airing?.backdrop, 320, 180, Modifier.fillMaxSize(), icon = Icons.Default.Tv)
                        Text(ch.number, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Black,
                            modifier = Modifier.align(Alignment.BottomStart).padding(5.dp).background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(4.dp))
                                .padding(horizontal = 5.dp, vertical = 2.dp))
                        Box(Modifier.align(Alignment.Center).size(34.dp).background(Color.Black.copy(alpha = 0.45f), CircleShape), contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.PlayArrow, "Watch ${ch.title} live", tint = Color.White)
                        }
                    }
                    Column(Modifier.weight(1f).padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(airing?.showTitle ?: ch.title, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                            if (airing != null) { Spacer(Modifier.width(6.dp)); RecordBadge(store.recordState(airing)) }
                        }
                        Text(airing?.episodeLine ?: "${ch.number} ${ch.title}", color = Cinema.muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (airing != null) Row(verticalAlignment = Alignment.CenterVertically) {
                            LinearProgressIndicator(progress = { airing.progress(now) }, color = Cinema.accent, trackColor = Color.White.copy(alpha = 0.15f),
                                modifier = Modifier.width(90.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("${LiveFmt.minutes(((airing.endsAt - now) / 60).toInt())} left", color = Cinema.muted, fontSize = 11.sp)
                        }
                        if (next != null) Text("Next ${LiveFmt.time(next.beginsAt)} · ${next.showTitle}", color = Cinema.muted, fontSize = 11.sp, maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                    }
                }
                ChannelMenu(ch, menu, { menu = false }, onNewCollection)
            }
        }
    }
}

// MARK: - Guide grid

private const val PER_MINUTE = 4.4f        // 30 minutes ≈ 132dp
private const val ROW_HEIGHT = 62
private const val CHANNEL_WIDTH = 70
private const val RULER_HEIGHT = 28

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GuideView(select: (LiveAiring) -> Unit, onNewCollection: (LiveChannel) -> Unit) {
    val store = LiveTVStore
    val context = LocalContext.current
    val now = rememberNow(60)
    val start = store.guideStart
    val end = store.loadedUntil
    val width = (((end - start) / 60f) * PER_MINUTE).coerceAtLeast(0f)
    // One horizontal position shared by the ruler and every row.
    val h = rememberScrollState()
    LaunchedEffect(h, end) {
        snapshotFlow { h.value to h.maxValue }.collect { (v, max) ->
            if (max > 0 && v > max - 400) AppState.api?.let { store.loadMore(it) }
        }
    }
    val nowX = ((now - start) / 60f) * PER_MINUTE
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.height(RULER_HEIGHT.dp)) {
            Spacer(Modifier.width(CHANNEL_WIDTH.dp))
            TimeRuler(start, end, width, h)
        }
        LazyColumn(Modifier.fillMaxSize()) {
            items(store.visibleChannels, key = { it.id }) { ch ->
                var menu by remember { mutableStateOf(false) }
                Row(Modifier.height(ROW_HEIGHT.dp)) {
                    Box {
                        Column(Modifier.width(CHANNEL_WIDTH.dp).fillMaxHeight().combinedClickable(onLongClick = { menu = true }) { LiveLauncher.watch(context, ch) },
                            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                            ChannelLogo(ch, 36)
                            Text(ch.number, color = Cinema.muted, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                        }
                        ChannelMenu(ch, menu, { menu = false }, onNewCollection)
                    }
                    Box(Modifier.weight(1f).fillMaxHeight().horizontalScroll(h)) {
                        Box(Modifier.width(width.dp).fillMaxHeight()) {
                            (store.airings[ch.id] ?: emptyList()).forEach { a -> GuideCell(a, start, end, now, select) }
                            if (nowX in 0f..width) Box(Modifier.offset(x = (nowX - 1).dp).width(2.dp).fillMaxHeight().background(Cinema.accent))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TimeRuler(start: Long, end: Long, width: Float, h: ScrollState) {
    Box(Modifier.fillMaxHeight().horizontalScroll(h)) {
        Box(Modifier.width(width.dp).fillMaxHeight()) {
            val slots = ((end - start) / 1800).toInt().coerceAtLeast(0)
            for (i in 0 until slots) {
                val t = start + i * 1800L
                Text(LiveFmt.ruler(t, i == 0), color = Cinema.muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.offset(x = (i * 30 * PER_MINUTE + 6).dp, y = 6.dp))
            }
        }
    }
}

@Composable
private fun GuideCell(a: LiveAiring, start: Long, end: Long, now: Long, select: (LiveAiring) -> Unit) {
    val from = maxOf(a.beginsAt, start); val to = minOf(a.endsAt, end)
    if (to <= from) return
    val x = ((from - start) / 60f) * PER_MINUTE
    val w = ((to - from) / 60f) * PER_MINUTE
    val onAir = a.isOnAir(now)
    val dim = LiveTVStore.category?.let { !it.matches(a) } ?: false
    val state = LiveTVStore.recordState(a)
    Box(Modifier.offset(x = x.dp, y = 2.dp).width((w - 3).coerceAtLeast(0f).dp).height((ROW_HEIGHT - 4).dp).alpha(if (dim) 0.35f else 1f)
        .clip(RoundedCornerShape(8.dp)).background(Color.White.copy(alpha = if (onAir) 0.13f else 0.06f)).clickable { select(a) }) {
        if (a.isPremiere) Box(Modifier.padding(vertical = 10.dp).width(3.dp).fillMaxHeight().background(Cinema.accent, CircleShape))
        Column(Modifier.fillMaxSize().padding(horizontal = 8.dp), verticalArrangement = Arrangement.Center) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (a.beginsAt < start) Text("‹ ", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Text(a.showTitle, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false))
                if (state != LiveTVStore.RecordState.NONE) { Spacer(Modifier.width(4.dp)); RecordBadge(state) }
            }
            Text(a.episodeLine ?: a.timeRange, color = Cinema.muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

// MARK: - Program sheet

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProgramSheet(airing: LiveAiring, onDismiss: () -> Unit, watch: (LiveChannel) -> Unit) {
    val store = LiveTVStore
    val scope = rememberCoroutineScope()
    var options by remember { mutableStateOf<List<RecordingOption>>(emptyList()) }
    var others by remember { mutableStateOf<List<LiveAiring>>(emptyList()) }
    var working by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var seriesOption by remember { mutableStateOf<RecordingOption?>(null) }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(airing.id) {
        val api = AppState.api ?: return@LaunchedEffect
        airing.guid?.let { g -> options = runCatching { api.recordingOptions(g) }.getOrDefault(emptyList()) }
        loaded = true
        airing.key?.let { k -> others = runCatching { api.liveProgram(k) }.getOrDefault(emptyList()) }
    }
    fun run(action: suspend () -> Unit) {
        scope.launch {
            working = true
            try { action(); error = null } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
            working = false
        }
    }
    fun askForAlerts() { if (Build.VERSION.SDK_INT >= 33 && !Notifier.canPost()) notifications.launch(Manifest.permission.POST_NOTIFICATIONS) }

    val state = store.recordState(airing)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = Cinema.background) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState()).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
                PlexImage(airing.backdrop, 960, 540, Modifier.fillMaxSize(), icon = Icons.Default.Tv)
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.5f to Color.Transparent, 1f to Cinema.background)))
            }
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(airing.showTitle.uppercase(), color = Color.White, fontSize = 30.sp, lineHeight = 32.sp, fontWeight = FontWeight.Bold, maxLines = 2,
                    overflow = TextOverflow.Ellipsis)
                airing.episodeLine?.let { Text(it, color = Color.White.copy(alpha = 0.85f), fontWeight = FontWeight.SemiBold) }
                Text("${airing.timeRange} · ${airing.channelNumber ?: ""} ${store.channel(airing.channelID)?.title ?: ""}", color = Cinema.muted, fontSize = 14.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (airing.isPremiere) Chip("NEW", highlight = true)
                    airing.contentRating?.let { Chip(it) }
                    if ((airing.resolution?.toIntOrNull() ?: 0) >= 720) Chip("HD")
                    airing.genres.take(2).forEach { Chip(it) }
                    RecordBadge(state, compact = false)
                }
            }
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                store.conflictMessage(airing)?.let { warning ->
                    Row { Icon(Icons.Default.Warning, null, tint = Color(0xFFFF9F0A), modifier = Modifier.size(16.dp)); Spacer(Modifier.width(6.dp))
                        Text(warning, color = Color(0xFFFF9F0A), fontSize = 12.sp) }
                }
                val ch = store.channel(airing.channelID)
                if (airing.isOnAir() && ch != null) PlayButton("Watch Live", { watch(ch) }, Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    val oneShot = store.oneShotRule(airing)
                    if (oneShot != null && state != LiveTVStore.RecordState.NONE) {
                        SheetButton("Don't Record", Icons.Default.RadioButtonChecked, destructive = true, enabled = !working, modifier = Modifier.weight(1f)) {
                            run { AppState.api?.let { store.cancel(oneShot, it) } }
                        }
                    } else if (state == LiveTVStore.RecordState.NONE || state == LiveTVStore.RecordState.SERIES) {
                        options.firstOrNull { !it.isSeries }?.let { single ->
                            SheetButton(if (airing.isEpisode) "Record Episode" else "Record", Icons.Default.RadioButtonChecked,
                                enabled = !working && state != LiveTVStore.RecordState.SERIES, modifier = Modifier.weight(1f)) {
                                askForAlerts()
                                run { AppState.api?.let { store.record(single, emptyMap(), airing, null, it) } }
                            }
                        }
                    }
                    val seriesRule = store.seriesRule(airing)
                    if (seriesRule != null) {
                        SheetButton("Stop Series", Icons.Default.StopCircle, destructive = true, enabled = !working, modifier = Modifier.weight(1f)) {
                            run { AppState.api?.let { store.cancel(seriesRule, it) } }
                        }
                    } else options.firstOrNull { it.isSeries }?.let { series ->
                        SheetButton("Record Series…", Icons.Default.ViewModule, enabled = !working, modifier = Modifier.weight(1f)) { askForAlerts(); seriesOption = series }
                    }
                }
                if (options.isEmpty() && !working) {
                    Text(if (airing.endsAt < nowSeconds()) "This airing has ended." else if (loaded) "This program can't be recorded." else "Loading recording options…",
                        color = Cinema.muted, fontSize = 12.sp)
                }
            }
            error?.let { Text(it, color = Color(0xFFFF6B6B), fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp)) }
            airing.summary?.takeIf { it.isNotEmpty() }?.let {
                Text(it, color = Color.White.copy(alpha = 0.8f), fontSize = 15.sp, modifier = Modifier.padding(horizontal = 16.dp))
            }
            val upcoming = others.filter { it.id != airing.id && it.endsAt > nowSeconds() }
            if (upcoming.isNotEmpty()) Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Other Airings", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                upcoming.take(6).forEach { other ->
                    Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(other.timeRange, color = Color.White, fontSize = 14.sp, modifier = Modifier.weight(1f))
                        Text("${other.channelNumber ?: ""} ${store.channel(other.channelID)?.title ?: ""}", color = Cinema.muted, fontSize = 12.sp)
                        Spacer(Modifier.width(6.dp))
                        RecordBadge(store.recordState(other))
                    }
                }
            }
        }
    }
    seriesOption?.let { option -> RecordSeriesSheet(airing, option, onDismiss = { seriesOption = null }) { seriesOption = null; onDismiss() } }
}

@Composable
private fun Chip(text: String, highlight: Boolean = false) {
    Text(text, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = if (highlight) Color.Black else Color.White,
        modifier = Modifier.background(if (highlight) Cinema.accent else Color.White.copy(alpha = 0.1f), RoundedCornerShape(5.dp))
            .padding(horizontal = 7.dp, vertical = 3.dp))
}

@Composable
private fun SheetButton(title: String, icon: ImageVector, modifier: Modifier = Modifier, destructive: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val color = if (destructive) Color(0xFFFF6B6B) else Color.White
    Row(modifier.clip(RoundedCornerShape(12.dp)).background(Cinema.glass).clickable(enabled = enabled, onClick = onClick).padding(vertical = 12.dp)
        .alpha(if (enabled) 1f else 0.5f), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = color, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text(title, color = color, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

// MARK: - Series options

private val DOWNLOAD_KEEP_CHOICES = listOf(1, 3, 5, 10)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RecordSeriesSheet(airing: LiveAiring, option: RecordingOption, onDismiss: () -> Unit, onDone: () -> Unit) {
    val store = LiveTVStore
    val scope = rememberCoroutineScope()
    var newOnly by remember { mutableStateOf(option.setting("onlyNewAirings")?.value != "0") }
    var keep by remember { mutableStateOf(option.setting("autoDeletionItemPolicyUnwatchedLibrary")?.value ?: "0") }
    var channel by remember { mutableStateOf(option.setting("lineupChannel")?.value ?: "") }
    var download by remember { mutableStateOf(false) }
    var downloadKeep by remember { mutableStateOf(3) }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Cinema.background) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            SheetTitleBar(airing.showTitle, "Record", !working, onDismiss) {
                scope.launch {
                    val api = AppState.api ?: return@launch
                    working = true
                    val prefs = mutableMapOf("onlyNewAirings" to if (newOnly) "1" else "0", "autoDeletionItemPolicyUnwatchedLibrary" to keep)
                    if (option.setting("lineupChannel") != null) prefs["lineupChannel"] = channel
                    try { store.record(option, prefs, airing, if (download) downloadKeep else null, api); onDone() }
                    catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
                    working = false
                }
            }
            store.conflictMessage(airing)?.let { Text(it, color = Color(0xFFFF9F0A), fontSize = 13.sp, modifier = Modifier.padding(16.dp)) }
            SwitchRow("New Episodes Only", newOnly) { newOnly = it }
            option.setting("autoDeletionItemPolicyUnwatchedLibrary")?.takeIf { it.choices.isNotEmpty() }?.let { s ->
                FormPicker("Keep", s.choices.firstOrNull { it.first == keep } ?: s.choices.first(), s.choices, { it.second }) { keep = it.first }
            }
            option.setting("lineupChannel")?.takeIf { it.choices.size > 1 }?.let { s ->
                FormPicker("Channel", s.choices.firstOrNull { it.first == channel } ?: s.choices.first(), s.choices, { it.second }) { channel = it.first }
            }
            HorizontalDivider(color = Cinema.border, modifier = Modifier.padding(vertical = 8.dp))
            SwitchRow("Download to This Device", download) { download = it }
            if (download) FormPicker("Keep on Device", downloadKeep, DOWNLOAD_KEEP_CHOICES, { "$it episode${if (it == 1) "" else "s"}" }) { downloadKeep = it }
            error?.let { Text(it, color = Color(0xFFFF6B6B), fontSize = 13.sp, modifier = Modifier.padding(16.dp)) }
        }
    }
}

@Composable
private fun SheetTitleBar(title: String, action: String, enabled: Boolean, cancel: () -> Unit, confirm: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = cancel) { Text("Cancel", color = Cinema.accent) }
        Text(title, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        TextButton(onClick = confirm, enabled = enabled) { Text(action, color = if (enabled) Cinema.accent else Cinema.muted, fontWeight = FontWeight.SemiBold) }
    }
}

@Composable
private fun SwitchRow(title: String, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!on) }.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = Color.White, modifier = Modifier.weight(1f))
        Switch(on, onChange, colors = SwitchDefaults.colors(checkedTrackColor = Cinema.accent, checkedThumbColor = Color.Black))
    }
}

// MARK: - Recordings

@Composable
private fun RecordingsList(select: (LiveAiring) -> Unit) {
    val store = LiveTVStore
    val nav = LocalNavigator.current
    var editing by remember { mutableStateOf<LiveSubscription?>(null) }
    /** Finished recordings, found in the library from each recording rule. */
    var recorded by remember { mutableStateOf<List<PlexMetadata>>(emptyList()) }
    val guids = store.rules.mapNotNull { it.guid }
    LaunchedEffect(guids) {
        val api = AppState.api ?: return@LaunchedEffect
        val found = mutableListOf<PlexMetadata>()
        for (guid in guids) {
            val item = runCatching { api.container("/library/all", listOf("guid" to guid)).metadata.firstOrNull() }.getOrNull() ?: continue
            if (found.none { it.ratingKey == item.ratingKey }) found += item
        }
        recorded = found
    }
    val now = store.scheduled.filter { it.isRecording }
    val upcoming = store.scheduled.filter { !it.isRecording }
    val series = store.rules.filter { it.isSeries }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        if (now.isEmpty() && upcoming.isEmpty() && series.isEmpty() && recorded.isEmpty()) {
            item { EmptyState("Nothing Scheduled", Icons.Default.RadioButtonChecked, "Tap a program in the guide to record it, or record every new episode of a series.") }
        }
        if (now.isNotEmpty()) { item { ListHeader("Recording Now") }; items(now, key = { "n" + it.id }) { GrabRow(it, select) } }
        if (upcoming.isNotEmpty()) { item { ListHeader("Upcoming") }; items(upcoming, key = { "u" + it.id }) { GrabRow(it, select) } }
        if (series.isNotEmpty()) {
            item { ListHeader("Series") }
            items(series, key = { "s" + it.id }) { rule ->
                Row(Modifier.fillMaxWidth().clickable { editing = rule }.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    PlexImage(rule.itemThumb, 120, 180, Modifier.size(40.dp, 60.dp).clip(RoundedCornerShape(6.dp)), icon = Icons.Default.Tv)
                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                        Text(rule.itemTitle, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Text(seriesSummary(rule), color = Cinema.muted, fontSize = 12.sp)
                    }
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Cinema.muted)
                }
            }
        }
        if (recorded.isNotEmpty()) {
            item { ListHeader("Recorded") }
            items(recorded, key = { "r" + it.ratingKey }) { item ->
                Row(Modifier.fillMaxWidth().clickable { nav.push(item.route()) }.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    PlexImage(item.thumb, 120, 180, Modifier.size(40.dp, 60.dp).clip(RoundedCornerShape(6.dp)))
                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                        Text(item.title, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1)
                        val n = item.leafCount
                        val line = if (n != null) "$n episode${if (n == 1) "" else "s"}" else item.year?.toString()
                        line?.let { Text(it, color = Cinema.muted, fontSize = 12.sp) }
                    }
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Cinema.muted)
                }
            }
        }
    }
    editing?.let { rule -> SeriesRuleSheet(rule) { editing = null } }
}

@Composable
private fun ListHeader(title: String) {
    Text(title.uppercase(), color = Cinema.muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp))
}

@Composable
private fun GrabRow(grab: ScheduledRecording, select: (LiveAiring) -> Unit) {
    val a = grab.airing ?: return
    val store = LiveTVStore
    val scope = rememberCoroutineScope()
    Row(Modifier.fillMaxWidth().clickable { select(a) }.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        PlexImage(a.backdrop, 240, 136, Modifier.size(96.dp, 54.dp).clip(RoundedCornerShape(6.dp)), icon = Icons.Default.Tv)
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(a.showTitle, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false))
                if (grab.isRecording) { Spacer(Modifier.width(6.dp)); RecordBadge(LiveTVStore.RecordState.RECORDING) }
            }
            a.episodeLine?.let { Text(it, color = Color.White, fontSize = 12.sp, maxLines = 1) }
            Text("${a.timeRange} · ${a.channelNumber ?: ""}", color = if (grab.status == "error") Color(0xFFFF6B6B) else Cinema.muted, fontSize = 12.sp)
        }
        store.rules.firstOrNull { it.id == grab.subscriptionID && !it.isSeries }?.let { rule ->
            IconButton(onClick = { scope.launch { AppState.api?.let { runCatching { store.cancel(rule, it) } } } }) {
                Icon(Icons.Default.Delete, "Don't Record", tint = Color(0xFFFF6B6B))
            }
        }
    }
}

private fun seriesSummary(rule: LiveSubscription): String {
    val parts = mutableListOf(if (rule.settings["onlyNewAirings"] == "0") "All airings" else "New episodes")
    rule.settings["autoDeletionItemPolicyUnwatchedLibrary"]?.toIntOrNull()?.takeIf { it != 0 }?.let { n ->
        parts += if (n > 0) "keep $n" else "keep ${-n} days"
    }
    if (LiveTVStore.autoDownloadKeep(rule.guid) != null) parts += "downloads to this device"
    if (rule.upcoming.isNotEmpty()) parts += "${rule.upcoming.size} upcoming"
    return parts.joinToString(" · ")
}

private val SERIES_KEEP_CHOICES = listOf("0" to "All episodes", "5" to "5 latest episodes", "3" to "3 latest episodes",
    "1" to "Latest episode", "-7" to "Past 7 days", "-30" to "Past 30 days")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SeriesRuleSheet(rule: LiveSubscription, onDismiss: () -> Unit) {
    val store = LiveTVStore
    val scope = rememberCoroutineScope()
    var newOnly by remember { mutableStateOf(rule.settings["onlyNewAirings"] != "0") }
    var keep by remember { mutableStateOf(rule.settings["autoDeletionItemPolicyUnwatchedLibrary"] ?: "0") }
    var confirmDelete by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Cinema.background) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            SheetTitleBar(rule.itemTitle, "Save", true, onDismiss) {
                scope.launch {
                    val api = AppState.api ?: return@launch
                    try { store.update(rule, mapOf("onlyNewAirings" to if (newOnly) "1" else "0", "autoDeletionItemPolicyUnwatchedLibrary" to keep), api); onDismiss() }
                    catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
                }
            }
            SwitchRow("New Episodes Only", newOnly) { newOnly = it }
            FormPicker("Keep", SERIES_KEEP_CHOICES.firstOrNull { it.first == keep } ?: SERIES_KEEP_CHOICES.first(), SERIES_KEEP_CHOICES, { it.second }) { keep = it.first }
            if (rule.upcoming.isNotEmpty()) {
                ListHeader("Upcoming")
                rule.upcoming.sortedBy { it.airing?.beginsAt ?: Long.MAX_VALUE }.forEach { grab ->
                    val a = grab.airing ?: return@forEach
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                        Text(a.episodeLine ?: a.title, color = Color.White, fontSize = 14.sp)
                        Text("${a.timeRange} · ${a.channelNumber ?: ""}", color = Cinema.muted, fontSize = 12.sp)
                    }
                }
            }
            HorizontalDivider(color = Cinema.border, modifier = Modifier.padding(vertical = 8.dp))
            TextButton(onClick = { confirmDelete = true }, modifier = Modifier.padding(horizontal = 8.dp)) {
                Text("Stop Recording Series", color = Color(0xFFFF6B6B))
            }
            error?.let { Text(it, color = Color(0xFFFF6B6B), fontSize = 13.sp, modifier = Modifier.padding(16.dp)) }
        }
    }
    if (confirmDelete) {
        ConfirmDialog("Stop recording ${rule.itemTitle}?", "Episodes already recorded stay in your library.", "Stop Recording", destructive = true,
            onDismiss = { confirmDelete = false }) {
            confirmDelete = false
            scope.launch {
                val api = AppState.api ?: return@launch
                try { store.cancel(rule, api); onDismiss() } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
            }
        }
    }
}
