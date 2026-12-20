package net.jwalter.lotsofmedia.livetv

import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.app.MediaMode
import net.jwalter.lotsofmedia.playback.AudioPlayer
import net.jwalter.lotsofmedia.playback.StreamingQuality
import net.jwalter.lotsofmedia.plex.Http
import net.jwalter.lotsofmedia.plex.PlexClient
import net.jwalter.lotsofmedia.plex.PlexServerApi
import net.jwalter.lotsofmedia.plex.ServerDirectory
import net.jwalter.lotsofmedia.support.MediaPreferences
import net.jwalter.lotsofmedia.support.SleepTimer
import net.jwalter.lotsofmedia.ui.Cinema
import net.jwalter.lotsofmedia.ui.SleepTimerButton

/** Opens the live player on a channel. */
object LiveLauncher {
    var pending: LiveChannel? = null

    fun watch(context: Context, channel: LiveChannel) {
        if (AppState.api == null || LiveTVStore.dvr == null) return
        AudioPlayer.pause()
        pending = channel
        context.startActivity(Intent(context, LivePlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** The previous stream being stopped on the server; the next tune waits for it. */
    internal var ending: Job? = null
}

/**
 * Plays a live channel: tunes it on the server, streams the converted broadcast,
 * keeps the server session alive and follows the guide.
 */
@SuppressLint("UnsafeOptInUsageError")
class LivePlayerActivity : ComponentActivity() {
    private lateinit var player: ExoPlayer
    private lateinit var api: PlexServerApi
    private lateinit var dvrKey: String
    private var selectedQuality = StreamingQuality.ORIGINAL
    private var quality = StreamingQuality.ORIGINAL
    private var isLocal = true
    private var recoveryAttempts = 0
    private var session: LiveSession? = null
    private val sessionID get() = PlexClient.identifier
    private var tuneJob: Job? = null
    private var stopped = false
    private var lastReport = 0L
    private var lastGuideCheck = 0L
    private var wentToBackground: Long? = null

    private var channel by mutableStateOf<LiveChannel?>(null)
    private var previousChannel by mutableStateOf<LiveChannel?>(null)
    private var airing by mutableStateOf<LiveAiring?>(null)
    private var upNext by mutableStateOf<LiveAiring?>(null)
    private var isTuning by mutableStateOf(true)
    private var isBehindLive by mutableStateOf(false)
    private var errorMessage by mutableStateOf<String?>(null)
    private var chromeVisible by mutableStateOf(true)
    private var inPip by mutableStateOf(false)
    private var showChannels by mutableStateOf(false)
    private var lastInteraction = System.currentTimeMillis()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val first = LiveLauncher.pending
        val a = AppState.api
        val d = LiveTVStore.dvr
        if (first == null || a == null || d == null) { finish(); return }
        LiveLauncher.pending = null
        api = a; dvrKey = d.key
        selectedQuality = AppState.effectiveVideoQuality; quality = selectedQuality
        isLocal = AppState.isLocalConnection
        channel = first
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        val dataSource = OkHttpDataSource.Factory(Http.client).setDefaultRequestProperties(PlexClient.headers(api.token) - "Accept")
        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(this).setDataSourceFactory(dataSource))
            .setHandleAudioBecomingNoisy(true)
            .build()
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) isTuning = false
            }
            override fun onPlayerError(error: PlaybackException) { recoverLive() }
        })
        refreshGuideInfo()
        tune(first)
        lifecycleScope.launch {
            while (isActive) {
                delay(1000)
                tick()
            }
        }
        setContent { net.jwalter.lotsofmedia.ui.CinemaTheme { LiveScreen() } }
    }

    // MARK: Tuning

    /** Changes channel without leaving the player. */
    fun switchTo(new: LiveChannel) {
        if (new.id == channel?.id && errorMessage == null) return
        endSession()
        recoveryAttempts = 0
        quality = selectedQuality
        if (new.id != channel?.id) previousChannel = channel
        channel = new
        refreshGuideInfo()
        tune(new)
    }

    private fun tune(ch: LiveChannel) {
        isTuning = true
        errorMessage = null
        tuneJob?.cancel()
        if (!MediaPreferences.streamAllowed(MediaMode.WATCH)) {
            isTuning = false
            errorMessage = "Watch streaming over cellular is disabled in Playback Preferences."
            return
        }
        val previousEnd = LiveLauncher.ending
        tuneJob = lifecycleScope.launch {
            // The stream uses this device's identifier, so the old one must be fully stopped
            // first: a late stop would end the new stream (the server then answers 400).
            previousEnd?.join()
            try {
                if (!ServerDirectory.authorizes(api) && ServerDirectory.server(api.serverID) != null) throw IllegalStateException("Sign in again to watch Live TV.")
                // A tuner can take a few seconds to free up after the last stream; retry briefly.
                var tuned: LiveSession? = null
                for (attempt in 0 until 3) {
                    try { tuned = api.tune(dvrKey, ch.id); break } catch (e: CancellationException) { throw e } catch (e: Exception) {
                        if (attempt == 2) throw e
                        delay(4000)
                    }
                }
                val s = tuned ?: return@launch
                if (stopped || ch.id != channel?.id) return@launch
                session = s
                LiveTVStore.rememberChannel(ch.id, api.serverID)
                refreshGuideInfo()
                val url = api.liveStreamUrl(s, sessionID, quality, isLocal)
                // Plex sets up the conversion during the decision request; asking for the stream first fails with 400.
                api.liveDecision(url)
                waitForLiveSegments(url)
                if (stopped || ch.id != channel?.id) return@launch
                load(url)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (ch.id != channel?.id) return@launch
                isTuning = false
                errorMessage = friendly(e)
            }
        }
    }

    private fun friendly(e: Exception): String {
        val text = e.message ?: "Couldn't tune this channel."
        if (text.contains("tune", ignoreCase = true) || text.contains("tuner", ignoreCase = true)) {
            return "Couldn't tune this channel. Both tuners may be busy recording, or the signal is too weak right now."
        }
        return text
    }

    private fun load(url: String) {
        val ch = channel ?: return
        val meta = MediaMetadata.Builder().setTitle(airing?.showTitle ?: ch.title).setSubtitle("${ch.number} ${ch.title}").build()
        player.setMediaItem(MediaItem.Builder().setUri(url).setMimeType(MimeTypes.APPLICATION_M3U8).setMediaMetadata(meta).build())
        player.prepare()
        player.playWhenReady = true
    }

    private fun recoverLive() {
        if (stopped) return
        if (recoveryAttempts >= 3) {
            endSession()
            isTuning = false
            errorMessage = "The live stream stopped. Try again when the connection improves."
            return
        }
        recoveryAttempts++
        quality = quality.lowerForStall
        endSession()
        channel?.let(::tune)
    }

    fun retry() { channel?.let { errorMessage = "retry"; switchTo(it) } }

    /** Channel up (+1) or down (−1) through the guide's channel order. */
    fun step(delta: Int) {
        val list = LiveTVStore.channels
        val i = list.indexOfFirst { it.id == channel?.id }
        if (list.isEmpty() || i < 0) return
        switchTo(list[(i + delta + list.size) % list.size])
    }

    private fun tick() {
        // Behind live = paused or rewound by more than a few seconds.
        val offset = if (player.isCurrentMediaItemLive) player.currentLiveOffset else androidx.media3.common.C.TIME_UNSET
        val behind = offset != androidx.media3.common.C.TIME_UNSET && offset > 30_000 || (!player.isPlaying && !isTuning && errorMessage == null && session != null)
        if (behind != isBehindLive) isBehindLive = behind
        val now = System.currentTimeMillis()
        if (now - lastGuideCheck >= 15_000 || airing?.isOnAir() == false) refreshGuideInfo()
        if (now - lastReport >= 10_000) report(if (player.isPlaying) "playing" else "paused")
        if (chromeVisible && now - lastInteraction > 4000 && !showChannels) chromeVisible = false
    }

    private fun refreshGuideInfo() {
        val ch = channel ?: return
        lastGuideCheck = System.currentTimeMillis()
        val fallback = session?.airing
        airing = LiveTVStore.current(ch.id) ?: fallback?.takeIf { it.isOnAir() }
        upNext = LiveTVStore.next(ch.id)
    }

    /** Keeps the server's live session alive (and shows it in Plex's dashboard). */
    private fun report(state: String) {
        val s = session ?: return
        lastReport = System.currentTimeMillis()
        val ms = player.currentPosition
        val api = api; val sid = sessionID
        AppState.scope.launch { runCatching { api.timeline(s.ratingKey, s.path, state, ms, null, sid) } }
    }

    private fun endSession() {
        tuneJob?.cancel()
        val position = player.currentPosition
        player.stop()
        player.clearMediaItems()
        val s = session ?: return
        val api = api; val sid = sessionID
        LiveLauncher.ending = AppState.scope.launch {
            runCatching { api.timeline(s.ratingKey, s.path, "stopped", position, null, sid) }
            api.stopTranscode(sid)
        }
        session = null
    }

    fun noteInteraction() {
        chromeVisible = true
        lastInteraction = System.currentTimeMillis()
    }

    fun jumpToLive() {
        player.seekToDefaultPosition()
        player.play()
    }

    // MARK: Lifecycle

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> { step(1); true }
        KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> { step(-1); true }
        KeyEvent.KEYCODE_LAST_CHANNEL -> { previousChannel?.let(::switchTo); true }
        else -> super.onKeyDown(keyCode, event)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && session != null && errorMessage == null) {
            runCatching { enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build()) }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
    }

    override fun onStop() {
        super.onStop()
        if (!inPip) wentToBackground = System.currentTimeMillis()
    }

    override fun onStart() {
        super.onStart()
        val away = wentToBackground?.let { System.currentTimeMillis() - it } ?: return
        wentToBackground = null
        // Away from the app, the server ends the live session. Coming back after a while, or to a
        // stream that stopped, closes the player and shows the guide, brought up to date.
        if (errorMessage != null || (away > 15_000 && !player.isPlaying)) {
            AppState.api?.let { a -> AppState.scope.launch { LiveTVStore.refresh(a) } }
            finish()
        }
    }

    override fun onDestroy() {
        if (::player.isInitialized) {
            stopped = true
            if (SleepTimer.target == SleepTimer.Target.VIDEO) SleepTimer.cancel()
            endSession()
            player.release()
            AppState.playbackEnded()
        }
        super.onDestroy()
    }

    // MARK: UI

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun LiveScreen() {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        player = this@LivePlayerActivity.player
                        setShowNextButton(false); setShowPreviousButton(false)
                        setShowFastForwardButton(false); setShowRewindButton(true)
                        setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v ->
                            if (v == android.view.View.VISIBLE) noteInteraction()
                        })
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
            if (!inPip) Overlay()
        }
        if (showChannels) {
            ModalBottomSheet(onDismissRequest = { showChannels = false }, sheetState = rememberModalBottomSheetState(),
                containerColor = Cinema.background) {
                ChannelSwitcher(channel?.id ?: "") { ch -> showChannels = false; switchTo(ch) }
            }
        }
    }

    @Composable
    private fun Overlay() {
        val ch = channel ?: return
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (chromeVisible || isBehindLive || errorMessage != null || isTuning) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { finish() }) { Icon(Icons.Default.Close, "Close", tint = Color.White) }
                    Column(Modifier.weight(1f).padding(start = 4.dp)) {
                        Text(airing?.showTitle ?: ch.title, color = Color.White, style = MaterialTheme.typography.titleMedium, maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                        val sub = "${ch.number} ${ch.title}" + (airing?.let { " · until ${LiveFmt.time(it.endsAt)}" } ?: "")
                        Text(sub, color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.bodySmall, maxLines = 1)
                    }
                }
            }
            if (isTuning && errorMessage == null) {
                Row(Modifier.background(Cinema.glass, CircleShape).padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(color = Color.White, strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.size(8.dp))
                    Text("Tuning ${ch.number} ${ch.title}…", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                }
            }
            errorMessage?.let { msg ->
                Column(Modifier.widthIn(max = 360.dp).background(Cinema.glass, RoundedCornerShape(14.dp)).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(msg, color = Color.White, fontSize = 14.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { retry() }, colors = ButtonDefaults.buttonColors(containerColor = Cinema.accent, contentColor = Color.Black)) { Text("Try Again") }
                        OutlinedButton(onClick = { showChannels = true }) { Text("Other Channels", color = Color.White) }
                    }
                }
            }
            if (chromeVisible || isBehindLive) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    SleepTimerButton(SleepTimer.Target.VIDEO, null) { player.pause() }
                    Circle(Icons.AutoMirrored.Filled.List, "Channels") { showChannels = true }
                    Circle(Icons.Default.KeyboardArrowDown, "Channel Down", enabled = !isTuning) { step(-1) }
                    Circle(Icons.Default.KeyboardArrowUp, "Channel Up", enabled = !isTuning) { step(1) }
                    previousChannel?.let { prev -> Circle(Icons.AutoMirrored.Filled.Undo, "Return to ${prev.title}", enabled = !isTuning) { switchTo(prev) } }
                    if (isBehindLive) {
                        Row(Modifier.background(Cinema.glass, CircleShape).clickable { jumpToLive() }.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(8.dp).background(Color.Red, CircleShape))
                            Spacer(Modifier.size(5.dp))
                            Text("JUMP TO LIVE", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Black)
                        }
                    }
                    upNext?.let { next ->
                        Text("Next ${LiveFmt.time(next.beginsAt)} · ${next.showTitle}", color = Color.White, fontSize = 12.sp, maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false).background(Cinema.glass, CircleShape).padding(horizontal = 10.dp, vertical = 6.dp))
                    }
                }
            }
        }
    }

    @Composable
    private fun Circle(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, enabled: Boolean = true, onClick: () -> Unit) {
        Box(Modifier.size(40.dp).background(Cinema.glass, CircleShape).clickable(enabled = enabled) { noteInteraction(); onClick() },
            contentAlignment = Alignment.Center) {
            Icon(icon, label, tint = if (enabled) Color.White else Color.White.copy(alpha = 0.4f))
        }
    }
}

/** Channel list with what's on now, for switching channels. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChannelSwitcher(current: String, select: (LiveChannel) -> Unit) {
    var filter by remember { mutableStateOf("All") }
    var query by remember { mutableStateOf("") }
    val store = LiveTVStore
    val base = if (filter == "Recent") store.recentChannelIDs.mapNotNull { id -> store.channels.firstOrNull { it.id == id } } else store.channels
    val channels = base.filter {
        (filter != "Favorites" || it.id in store.favoriteIDs) && (query.isBlank() || "${it.title} ${it.number}".contains(query.trim(), ignoreCase = true))
    }
    val listState = rememberLazyListState()
    LaunchedEffect(Unit) { channels.indexOfFirst { it.id == current }.takeIf { it > 2 }?.let { listState.scrollToItem(it - 2) } }
    Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp)) {
        Text("Channels", color = Color.White, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            modifier = Modifier.align(Alignment.CenterHorizontally))
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(query, { query = it }, placeholder = { Text("Channel name or number") }, singleLine = true,
            modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(8.dp))
        val options = listOf("All", "Favorites", "Recent")
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            options.forEachIndexed { i, o ->
                SegmentedButton(selected = filter == o, onClick = { filter = o }, shape = SegmentedButtonDefaults.itemShape(i, options.size),
                    colors = SegmentedButtonDefaults.colors(activeContainerColor = Cinema.accent, activeContentColor = Color.Black,
                        inactiveContainerColor = Color.Transparent, inactiveContentColor = Color.White, activeBorderColor = Cinema.border,
                        inactiveBorderColor = Cinema.border)) { Text(o) }
            }
        }
        LazyColumn(state = listState, modifier = Modifier.fillMaxWidth().height(460.dp)) {
            items(channels, key = { it.id }) { ch ->
                Row(Modifier.fillMaxWidth().clickable { select(ch) }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    net.jwalter.lotsofmedia.ui.ChannelLogo(ch, 40)
                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                        Text(store.current(ch.id)?.showTitle ?: ch.title, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                        Text("${ch.number} ${ch.title}", color = Cinema.muted, fontSize = 12.sp)
                        store.next(ch.id)?.let { Text("${LiveFmt.time(it.beginsAt)}: ${it.showTitle}", color = Cinema.muted, fontSize = 12.sp, maxLines = 1) }
                    }
                    if (ch.id == current) Icon(Icons.AutoMirrored.Filled.VolumeUp, null, tint = Cinema.accent)
                    IconButton(onClick = { store.toggleFavorite(ch) }) {
                        Icon(if (ch.id in store.favoriteIDs) Icons.Default.Star else Icons.Default.StarBorder, "Favorite", tint = Color(0xFFFFCC00))
                    }
                }
            }
        }
    }
}
