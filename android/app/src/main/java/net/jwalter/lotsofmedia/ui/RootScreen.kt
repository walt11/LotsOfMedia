package net.jwalter.lotsofmedia.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DownloadForOffline
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.app.MediaMode
import net.jwalter.lotsofmedia.app.Tab
import net.jwalter.lotsofmedia.playback.AudioPlayer

val LocalMediaMode = staticCompositionLocalOf { MediaMode.WATCH }

@Composable
fun RootScreen() {
    Box(Modifier.fillMaxSize().background(Cinema.background)) {
        if (AppState.needsOnboarding && !AppState.browsingDownloadsOnly) SignInScreen()
        else androidx.compose.runtime.key(AppState.selectedServerID, AppState.currentUserID) { MainShell() }

        AppState.actionError?.let { message ->
            AlertDialog(
                onDismissRequest = { AppState.actionError = null },
                confirmButton = { TextButton(onClick = { AppState.actionError = null }) { Text("OK", color = Cinema.accent) } },
                title = { Text("Couldn't Complete Action") },
                text = { Text(message) },
                containerColor = Cinema.surface,
            )
        }
        if (AppState.signInExpired) {
            AlertDialog(
                onDismissRequest = { AppState.signInExpired = false },
                confirmButton = { TextButton(onClick = { AppState.signInExpired = false; AppState.switchAccount() }) { Text("Sign In Again", color = Cinema.accent) } },
                dismissButton = { TextButton(onClick = { AppState.signInExpired = false }) { Text("Not Now", color = Cinema.accent) } },
                title = { Text("Plex Sign-In Expired") },
                text = { Text("Plex no longer accepts this device's sign-in, so your servers can't be reached. Your downloads stay on this device.") },
                containerColor = Cinema.surface,
            )
        }
    }
}

/** Retains each mode's and tab's back stack while another is showing. */
internal fun openLinkedItem(item: net.jwalter.lotsofmedia.plex.PlexMetadata) {
    val mode = AppState.mediaMode
    AppState.selectTab(Tab.HOME, mode)
    Stacks.of(mode, Tab.HOME).apply { popToRoot(); push(item.route()) }
}

private object Stacks {
    private val map = mutableMapOf<Pair<MediaMode, Tab>, Navigator>()
    fun of(mode: MediaMode, tab: Tab) = map.getOrPut(mode to tab) { Navigator() }
}

/** Live TV shows only in Watch mode, on a server with a DVR. */
private fun tabs(mode: MediaMode) = listOf(Tab.HOME, Tab.LIBRARY) +
    (if (mode == MediaMode.WATCH && net.jwalter.lotsofmedia.livetv.LiveTVStore.isAvailable) listOf(Tab.LIVE) else emptyList()) +
    listOf(Tab.SEARCH, Tab.DOWNLOADS)

private fun icon(tab: Tab, mode: MediaMode): ImageVector = when (tab) {
    Tab.HOME -> Icons.Default.Home
    Tab.LIBRARY -> if (mode == MediaMode.MUSIC) Icons.AutoMirrored.Filled.QueueMusic else Icons.Default.VideoLibrary
    Tab.LIVE -> Icons.Default.LiveTv
    Tab.SEARCH -> Icons.Default.Search
    Tab.DOWNLOADS -> Icons.Default.DownloadForOffline
}

@Composable
fun MainShell() {
    val mode = AppState.mediaMode
    val selected = AppState.tab(mode)
    val nav = Stacks.of(mode, selected)
    val wide = LocalConfiguration.current.screenWidthDp >= 840
    BackHandler(enabled = nav.stack.isNotEmpty()) { nav.pop() }
    BackHandler(enabled = nav.stack.isEmpty() && selected != Tab.HOME) { AppState.selectTab(Tab.HOME, mode) }
    val live = net.jwalter.lotsofmedia.livetv.LiveTVStore
    androidx.compose.runtime.LaunchedEffect(AppState.api?.baseUrl) {
        val api = AppState.api
        if (api != null) live.refresh(api) else live.clearSession()
    }
    androidx.compose.runtime.LaunchedEffect(live.isAvailable, mode) {
        if (selected == Tab.LIVE && (mode != MediaMode.WATCH || !live.isAvailable)) AppState.selectTab(Tab.HOME, mode)
    }

    val content: @Composable (Modifier) -> Unit = { modifier ->
        Column(modifier.fillMaxSize()) {
            OfflineBanner()
            Box(Modifier.weight(1f)) {
                CompositionLocalProvider(LocalNavigator provides nav, LocalMediaMode provides mode) {
                    val top = nav.stack.lastOrNull()
                    if (top == null) TabRoot(selected) else RoutePage(top)
                }
            }
            if (nav.stack.lastOrNull() != Route.NowPlaying) MiniPlayerBar { nav.push(Route.NowPlaying) }
        }
    }

    if (wide) {
        // Tablets and unfolded foldables: a side rail, as the iPad's sidebar.
        Row(Modifier.fillMaxSize()) {
            NavigationRail(containerColor = Cinema.surface, modifier = Modifier.statusBarsPadding()) {
                Spacer(Modifier.height(8.dp))
                ModeSwitch()
                Spacer(Modifier.height(8.dp))
                tabs(mode).forEach { tab ->
                    NavigationRailItem(
                        selected = tab == selected,
                        onClick = { if (tab == selected) nav.popToRoot() else AppState.selectTab(tab, mode) },
                        icon = { Icon(icon(tab, mode), null) }, label = { Text(tab.title) },
                        colors = NavigationRailItemDefaults.colors(selectedIconColor = Color.Black, indicatorColor = Cinema.accent,
                            selectedTextColor = Cinema.accent, unselectedIconColor = Cinema.muted, unselectedTextColor = Cinema.muted),
                    )
                }
            }
            content(Modifier.weight(1f))
        }
    } else {
        Scaffold(
            containerColor = Cinema.background,
            contentWindowInsets = WindowInsets(0),
            bottomBar = {
                NavigationBar(containerColor = Cinema.surface) {
                    tabs(mode).forEach { tab ->
                        NavigationBarItem(
                            selected = tab == selected,
                            onClick = { if (tab == selected) nav.popToRoot() else AppState.selectTab(tab, mode) },
                            icon = { Icon(icon(tab, mode), null) },
                            label = { Text(tab.title, fontSize = 11.sp) },
                            colors = NavigationBarItemDefaults.colors(selectedIconColor = Cinema.accent, selectedTextColor = Cinema.accent,
                                indicatorColor = Color.Transparent, unselectedIconColor = Cinema.muted, unselectedTextColor = Cinema.muted),
                        )
                    }
                }
            },
        ) { padding -> content(Modifier.padding(padding)) }
    }
}

@Composable
private fun ModeSwitch() {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        MediaMode.entries.forEach { m ->
            val on = m == AppState.mediaMode
            Text(m.title, color = if (on) Color.Black else Cinema.muted, fontWeight = FontWeight.SemiBold, fontSize = 13.sp,
                modifier = Modifier.padding(2.dp).clip(CircleShape).background(if (on) Cinema.accent else Color.Transparent)
                    .clickable { AppState.setMode(m) }.padding(horizontal = 12.dp, vertical = 5.dp))
        }
    }
}

@Composable
private fun TabRoot(tab: Tab) {
    when (tab) {
        Tab.HOME -> if (LocalMediaMode.current == MediaMode.MUSIC) MusicHomeScreen() else HomeScreen()
        Tab.LIBRARY -> LibrariesScreen()
        Tab.LIVE -> LiveTVScreen()
        Tab.SEARCH -> SearchScreen()
        Tab.DOWNLOADS -> DownloadsScreen()
    }
}

@Composable
private fun RoutePage(route: Route) {
    when (route) {
        is Route.Item -> ItemDetailScreen(route.ratingKey, route.title)
        is Route.Section -> LibrarySectionScreen(route.section, initialMode = route.initialMode)
        is Route.Hub -> HubGridScreen(route.key, route.title)
        is Route.Genre -> GenreScreen(route.section, route.genre)
        is Route.Person -> PersonScreen(route.name, route.filter, route.thumb)
        is Route.Playlist -> PlaylistDetailScreen(route.item)
        Route.Playlists -> PlaylistsScreen()
        Route.History -> HistoryScreen()
        Route.Settings -> SettingsScreen()
        Route.AddServer -> AddPlexServerScreen()
        Route.Servers -> ServersScreen()
        Route.NowPlaying -> NowPlayingScreen()
        Route.Acknowledgements -> AcknowledgementsScreen()
        Route.Favorites -> FavoritesScreen()
        Route.WatchLater -> WatchLaterScreen()
        Route.Watchlist -> WatchlistScreen()
        Route.Mixes -> MixesScreen()
        is Route.Mix -> MixScreen(route.mix)
        Route.HomeCustomize -> HomeCustomizeScreen()
        Route.PlaybackPreferences -> PlaybackPreferencesScreen()
        Route.StorageCleanup -> StorageCleanupScreen()
        Route.SmartDownloads -> SmartDownloadsScreen()
    }
}

/** A pushed page's bar: back, title, optional actions. */
@Composable
fun PageBar(title: String, onBack: (() -> Unit)? = null, actions: @Composable () -> Unit = {}) {
    val nav = LocalNavigator.current
    Row(Modifier.fillMaxWidth().statusBarsPadding().height(56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { onBack?.invoke() ?: nav.pop() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White) }
        Text(title, color = Color.White, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        actions()
    }
}

/** A tab's large title. */
@Composable
fun TabTitle(title: String, trailing: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().statusBarsPadding().padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = Color.White, style = MaterialTheme.typography.headlineLarge.copy(fontWeight = FontWeight.Bold), modifier = Modifier.weight(1f))
        trailing()
    }
}

/** Home's title: "Watch ▾" / "Listen ▾" switches mode; the profile picture opens the profile menu. */
@Composable
fun HomeTitle() {
    val mode = LocalMediaMode.current
    var modeMenu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().statusBarsPadding().padding(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            Row(Modifier.clickable { modeMenu = true }, verticalAlignment = Alignment.CenterVertically) {
                Text(mode.title, color = Color.White, style = MaterialTheme.typography.headlineLarge.copy(fontWeight = FontWeight.Bold))
                Spacer(Modifier.width(6.dp))
                Icon(Icons.Default.KeyboardArrowDown, "Switch between Listen and Watch", tint = Cinema.accent)
            }
            DropdownMenu(expanded = modeMenu, onDismissRequest = { modeMenu = false }) {
                MediaMode.entries.forEach { m ->
                    DropdownMenuItem(
                        text = { Text(m.title) },
                        leadingIcon = { Icon(if (m == mode) Icons.Default.Check else if (m == MediaMode.MUSIC) Icons.Default.MusicNote else Icons.Default.Movie, null) },
                        onClick = { modeMenu = false; AppState.setMode(m) },
                    )
                }
            }
        }
        ProfileButton()
    }
}

@Composable
private fun ProfileButton() {
    val nav = LocalNavigator.current
    val mode = LocalMediaMode.current
    var open by remember { mutableStateOf(false) }
    var picker by remember { mutableStateOf(false) }
    Box {
        Box(Modifier.size(34.dp).clip(CircleShape).clickable { open = true }) {
            PlexImage(AppState.profileThumb, 80, 80, Modifier.fillMaxSize(), icon = Icons.Default.Person)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            AppState.profileName?.let {
                Text(listOfNotNull(it, AppState.selectedServer?.name).joinToString(" · "), color = Cinema.muted,
                    style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            }
            DropdownMenuItem(text = { Text(if (mode == MediaMode.MUSIC) "Listening History" else "Watch History") },
                leadingIcon = { Icon(Icons.Default.History, null) }, onClick = { open = false; nav.push(Route.History) })
            DropdownMenuItem(text = { Text("Customize Home") }, leadingIcon = { Icon(Icons.Default.Tune, null) },
                onClick = { open = false; nav.push(Route.HomeCustomize) })
            HorizontalDivider()
            if (AppState.canSwitchUsers) {
                DropdownMenuItem(text = { Text("Switch User") }, leadingIcon = { Icon(Icons.Default.People, null) },
                    onClick = { open = false; picker = true })
            }
            DropdownMenuItem(text = { Text("Settings") }, leadingIcon = { Icon(Icons.Default.Settings, null) },
                onClick = { open = false; nav.push(Route.Settings) })
        }
    }
    if (picker) UserPickerDialog { picker = false }
}

@Composable
private fun OfflineBanner() {
    if (AppState.isNetworkConnected) return
    Text("Offline · showing saved library and downloads", color = Color.Black, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.fillMaxWidth().statusBarsPadding().background(Color(0xFFFFC857)).padding(vertical = 4.dp, horizontal = 16.dp))
}
