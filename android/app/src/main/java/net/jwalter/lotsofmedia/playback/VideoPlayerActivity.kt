package net.jwalter.lotsofmedia.playback

import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.plex.Http
import net.jwalter.lotsofmedia.plex.Kind
import net.jwalter.lotsofmedia.plex.PlexClient
import net.jwalter.lotsofmedia.plex.PlexMetadata
import net.jwalter.lotsofmedia.plex.PlexServerApi
import net.jwalter.lotsofmedia.ui.Cinema
import net.jwalter.lotsofmedia.ui.PlaybackOptionsSheet
import net.jwalter.lotsofmedia.ui.VideoPlaybackControls
import net.jwalter.lotsofmedia.plex.PlexChapter
import net.jwalter.lotsofmedia.plex.PlexStream
import net.jwalter.lotsofmedia.plex.addSubtitle
import net.jwalter.lotsofmedia.plex.searchSubtitles
import net.jwalter.lotsofmedia.support.MediaPreferences
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.material.icons.filled.Tune
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.SubtitleView
import androidx.media3.ui.TimeBar
import java.util.UUID

/** Starts the full-screen video player. */
object VideoLauncher {
    class Request(val item: PlexMetadata, val api: PlexServerApi, val fromStart: Boolean, val queue: List<PlexMetadata>, val localFile: java.io.File?) {
        val owner = net.jwalter.lotsofmedia.downloads.viewerKey(api.serverID)
    }
    var pending: Request? = null

    fun play(context: Context, item: PlexMetadata, api: PlexServerApi, fromStart: Boolean, queue: List<PlexMetadata>, localFile: java.io.File? = null) {
        AudioPlayer.pause()
        pending = Request(item, api, fromStart, queue, localFile)
        context.startActivity(Intent(context, VideoPlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

/**
 * Video playback: direct play when the file suits this device, else the server's HLS conversion.
 * Reports progress to the server, offers Skip Intro / Skip Credits, and rolls into the next episode.
 */
@SuppressLint("UnsafeOptInUsageError")
class VideoPlayerActivity : ComponentActivity(), VideoPlaybackControls {
    private lateinit var player: ExoPlayer
    private var api: PlexServerApi? = null
    private var item by mutableStateOf<PlexMetadata?>(null)
    private var queue by mutableStateOf<List<PlexMetadata>>(emptyList())
    private var progressOwner = "local"
    private var sessionID = UUID.randomUUID().toString()
    private var isTranscoding = false
    private var quality = StreamingQuality.ORIGINAL
    private var scrobbled = false
    private var position by mutableLongStateOf(0L)
    private var errorText by mutableStateOf<String?>(null)
    private var speedValue by mutableFloatStateOf(1f)
    private var fill by mutableStateOf(false)
    private var switching by mutableStateOf(false)
    private var triedTranscode = false
    private var playerView: PlayerView? = null
    private var previews by mutableStateOf<ScrubPreviews?>(null)
    private var stalls = 0
    private var wasReady = false
    /** Tracks are matched to the server's selection once per loaded item. */
    private var tracksSynced = false
    /** Ignores answers for a stream choice that a newer one replaced. */
    private var choice = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val request = VideoLauncher.pending ?: run { finish(); return }
        VideoLauncher.pending = null
        api = request.api
        progressOwner = request.owner
        queue = request.queue
        quality = AppState.effectiveVideoQuality
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        val dataSource = OkHttpDataSource.Factory(Http.client).setDefaultRequestProperties(PlexClient.headers(request.api.token) - "Accept")
        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(this).setDataSourceFactory(dataSource))
            .setSeekForwardIncrementMs(10_000).setSeekBackIncrementMs(10_000)
            .setHandleAudioBecomingNoisy(true)
            .build()
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) finishedItem()
                if (state == Player.STATE_BUFFERING && wasReady) stalls++
                if (state == Player.STATE_READY) wasReady = true
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) { report(if (isPlaying) "playing" else "paused") }
            override fun onTracksChanged(tracks: Tracks) {
                if (!tracksSynced && tracks.groups.isNotEmpty()) { tracksSynced = true; syncTracks() }
            }
            override fun onPlayerError(error: PlaybackException) {
                // A file this device couldn't decode after all: ask the server to convert it.
                val current = item
                if (!isTranscoding && !triedTranscode && current != null && localFile == null) {
                    triedTranscode = true
                    start(current, player.currentPosition, forceTranscode = true)
                } else errorText = error.localizedMessage ?: "This video couldn't be played."
            }
        })
        start(request.item, if (request.fromStart) 0 else (request.item.viewOffset ?: 0).toLong(), localFile = request.localFile)

        lifecycleScope.launch {
            var tick = 0
            while (isActive) {
                delay(1000)
                position = player.currentPosition
                tick++
                if (tick % 10 == 0 && player.isPlaying) report("playing")
                checkScrobble()
            }
        }

        setContent { PlayerScreen() }
    }

    private var localFile: java.io.File? = null

    private fun start(target: PlexMetadata, offsetMs: Long, forceTranscode: Boolean = false, localFile: java.io.File? = null) {
        val api = api ?: return
        // A downloaded next episode plays from the device too.
        val local = localFile ?: net.jwalter.lotsofmedia.downloads.DownloadManager.record(target.playbackServerID ?: api.serverID, target.ratingKey)
            ?.let { net.jwalter.lotsofmedia.downloads.DownloadManager.localFile(it) }
        this.localFile = local
        lifecycleScope.launch {
            // Details carry markers, chapters and every stream.
            var full = (if (local != null && !AppState.isOnline) null else runCatching { api.metadata(target.ratingKey) }.getOrNull())?.copy(
                playbackServerID = target.playbackServerID, playbackMediaID = target.playbackMediaID,
            ) ?: target
            // Remembered audio and subtitle languages, set on the server before the stream is chosen.
            if (local == null) full = LanguagePreference.apply(api, full)
            if (item?.ratingKey != full.ratingKey) previews = null
            item = full
            scrobbled = false
            errorText = null
            tracksSynced = false
            stalls = 0
            wasReady = false
            sessionID = UUID.randomUUID().toString()
            val direct = local != null || (!forceTranscode && PlaybackDecider.shouldDirectPlay(full, quality))
            isTranscoding = !direct
            val url = if (local != null) Uri.fromFile(local).toString() else if (direct) PlaybackDecider.directUrl(api, full) else null
            val uri = url ?: PlaybackDecider.transcodeUrl(api, full, quality, sessionID, AppState.isLocalConnection,
                isCellular = AppState.isCellular, burnSubtitleID = full.primaryPart?.selectedSubtitle?.takeIf { !it.isSidecarText }?.id)
            val subtitles = full.primaryPart?.subtitleStreams.orEmpty().filter { local == null && it.isSidecarText && it.key != null }.map { s ->
                MediaItem.SubtitleConfiguration.Builder(Uri.parse(if (api.isJellyfin) api.url(s.key!!, includeToken = true)
                    else api.url("/library/streams/${s.id}", listOf("format" to "srt") + PlexClient.queryItems(api.token))))
                    .setId("sidecar-${s.id}")
                    .setMimeType(MimeTypes.APPLICATION_SUBRIP)
                    .setLanguage(s.languageCode ?: s.language)
                    .setLabel(s.label)
                    .setSelectionFlags(if (s.selected == true) C.SELECTION_FLAG_DEFAULT else 0)
                    .build()
            }
            val media = MediaItem.Builder().setUri(uri)
                .setMimeType(if (url == null) MimeTypes.APPLICATION_M3U8 else null)
                .setSubtitleConfigurations(subtitles)
                .setMediaMetadata(MediaMetadata.Builder().setTitle(full.displayTitle).setSubtitle(full.subtitleLine).build())
                .build()
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().clearOverrides()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
            player.setMediaItem(media, if (url != null) offsetMs else 0)
            player.prepare()
            if (url == null && offsetMs > 0) player.seekTo(offsetMs)
            player.playWhenReady = true
            player.setPlaybackSpeed(speedValue)
            // Scrubbing thumbnails, when the server made them.
            if (previews == null && AppState.isOnline) {
                val forItem = full.ratingKey
                val loaded = ScrubPreviews.load(api, full)
                if (item?.ratingKey == forItem) previews = loaded
            }
        }
    }

    // MARK: Audio and subtitle tracks

    /** The player's track group for a server stream: sidecar subtitles by id, others by order (then language) within their type. */
    private fun group(stream: PlexStream): Tracks.Group? {
        val part = item?.primaryPart ?: return null
        val type = if (stream.streamType == 2) C.TRACK_TYPE_AUDIO else C.TRACK_TYPE_TEXT
        val groups = player.currentTracks.groups.filter { it.type == type }
        if (type == C.TRACK_TYPE_TEXT) {
            groups.firstOrNull { it.getTrackFormat(0).id == "sidecar-${stream.id}" }?.let { return it }
            if (stream.isSidecarText) return null
        }
        val embeddedGroups = groups.filter { g -> g.getTrackFormat(0).id?.startsWith("sidecar-") != true }
        val embeddedStreams = (if (type == C.TRACK_TYPE_AUDIO) part.audioStreams else part.subtitleStreams).filter { !it.isSidecarText }
        val i = embeddedStreams.indexOfFirst { it.id == stream.id }
        if (embeddedGroups.size == embeddedStreams.size) return embeddedGroups.getOrNull(i)
        val code = stream.languageCode ?: return null
        return embeddedGroups.firstOrNull { g -> g.getTrackFormat(0).language?.let { iso3(it) } == code }
    }

    private fun iso3(tag: String): String? = runCatching { java.util.Locale.forLanguageTag(tag).isO3Language }.getOrNull()

    private fun override(group: Tracks.Group) {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(group.type, false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, 0)).build()
    }

    private fun subtitlesOff() {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
    }

    /** Matches what plays to the server's (or the remembered) selection once the file's tracks are known. */
    private fun syncTracks() {
        val part = item?.primaryPart ?: return
        if (!isTranscoding) part.selectedAudio?.let { a -> group(a)?.let(::override) }
        val sub = part.selectedSubtitle
        when {
            sub == null -> subtitlesOff()
            sub.isSidecarText || !isTranscoding -> group(sub)?.let(::override)
        }
    }

    private fun persist(audio: Int?, subtitle: Int?, then: suspend () -> Unit) {
        val api = api ?: return
        val partID = item?.primaryPart?.id ?: return
        val mine = ++choice
        switching = true
        lifecycleScope.launch {
            if (localFile == null) runCatching { api.selectStreams(partID, audio, subtitle) }
            if (mine == choice) { then(); switching = false }
        }
    }

    override fun chooseAudio(stream: PlexStream) {
        val current = item ?: return
        item = LanguagePreference.applying(LanguagePreference.Change(audioStreamID = stream.id), current)
        if (localFile == null) MediaPreferences.rememberAudio(stream.languageCode)
        val g = if (isTranscoding) null else group(stream)
        if (g != null) {
            override(g)
            persist(stream.id, null) {}
        } else persist(stream.id, null) { restart() }
    }

    override fun chooseSubtitle(stream: PlexStream?) {
        val current = item ?: return
        val wasBurning = isTranscoding && current.primaryPart?.selectedSubtitle?.let { !it.isSidecarText } == true
        item = LanguagePreference.applying(LanguagePreference.Change(subtitleStreamID = stream?.id ?: 0), current)
        if (localFile == null) MediaPreferences.rememberSubtitle(stream?.languageCode)
        if (stream == null) {
            subtitlesOff()
            persist(null, 0) { if (wasBurning) restart() }
            return
        }
        val g = if (isTranscoding && !stream.isSidecarText) null else group(stream)
        if (g != null) {
            override(g)
            persist(null, stream.id) { if (wasBurning) restart() }
        } else {
            // Image subtitles while converting (or a track this device can't show): the server draws it into the picture.
            persist(null, stream.id) { restart(forceTranscode = !stream.isSidecarText) }
        }
    }

    /** Reloads the stream at the current position, keeping the chosen streams. */
    private fun restart(forceTranscode: Boolean = isTranscoding) {
        val current = item ?: return
        val pos = player.currentPosition
        val api = api
        if (isTranscoding && api != null) { val sid = sessionID; AppState.scope.launch { api.stopTranscode(sid) } }
        start(current, pos, forceTranscode = forceTranscode)
    }

    // MARK: Options sheet

    override val currentItem get() = item
    override val upNext get() = queue
    override val speed get() = speedValue
    override val fillScreen get() = fill
    override val switchingTracks get() = switching
    override val positionMs get() = position
    override val canSearchSubtitles get() = localFile == null && AppState.isOnline && api != null && item?.primaryPart != null

    override fun changeSpeed(value: Float) { speedValue = value; player.setPlaybackSpeed(value) }
    override fun changeFill(fill: Boolean) {
        this.fill = fill
        playerView?.resizeMode = if (fill) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
    }
    override fun changeSubtitleSize(size: MediaPreferences.SubtitleSize) {
        MediaPreferences.subtitleSize = size
        applySubtitleSize()
    }
    private fun applySubtitleSize() {
        playerView?.subtitleView?.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * MediaPreferences.subtitleSize.scale)
    }
    override fun jump(chapter: PlexChapter) { player.seekTo(chapter.startTimeOffset.toLong()); position = chapter.startTimeOffset.toLong() }
    override fun playUpNext(index: Int) {
        val next = queue.getOrNull(index) ?: return
        report("stopped")
        queue = queue.drop(index + 1)
        start(next, 0)
    }

    override suspend fun searchSubtitles(language: String): List<PlexStream> {
        val api = api ?: return emptyList()
        val current = item ?: return emptyList()
        // Plex takes ISO 639-2 codes for its providers.
        val code = runCatching { java.util.Locale(language).isO3Language }.getOrDefault(language)
        return api.searchSubtitles(current.ratingKey, if (api.isJellyfin) language else code)
    }

    /** Downloads a search result to the server, waits for it to appear on the item, then switches to it. */
    override suspend fun addSubtitle(result: PlexStream) {
        val api = api ?: return
        val current = item ?: return
        val before = current.primaryPart?.subtitleStreams.orEmpty().map { it.id }.toSet()
        api.addSubtitle(current.ratingKey, result)
        repeat(10) {
            delay(1500)
            val fresh = runCatching { api.metadata(current.ratingKey) }.getOrNull() ?: return@repeat
            val added = fresh.primaryPart?.subtitleStreams?.firstOrNull { it.id !in before } ?: return@repeat
            // Reload so the new external subtitle is offered to the player, then select it.
            persist(null, added.id) { restart() }
            return
        }
        throw IllegalStateException("The server didn't finish downloading the subtitle. Try again in a moment.")
    }

    override suspend fun diagnostics(): PlaybackDiagnostics {
        val current = item ?: return PlaybackDiagnostics()
        return PlaybackDiagnostics.build(current, api, player, isDownloaded = localFile != null, isConverting = isTranscoding,
            transcodeSessionID = if (isTranscoding) sessionID else null, qualityLabel = quality.label,
            qualityIsOriginal = quality == StreamingQuality.ORIGINAL, stalls = stalls, error = errorText)
    }

    private fun report(state: String) {
        val api = api ?: return
        val current = item ?: return
        val time = player.currentPosition
        if (localFile != null) {
            val dur = player.duration.takeIf { it > 0 } ?: current.duration?.toLong() ?: 0
            net.jwalter.lotsofmedia.downloads.DownloadManager.saveProgress(current.playbackServerID ?: api.serverID, current.ratingKey,
                time.toInt(), dur > 0 && time >= dur * 0.9, progressOwner)
            if (!AppState.isOnline) return
        }
        val duration = player.duration.takeIf { it > 0 } ?: current.duration?.toLong()
        val sid = sessionID
        AppState.scope.launch {
            runCatching { api.timeline(current.ratingKey, current.key, state, time, duration, sid, isTranscoding) }
        }
    }

    private fun checkScrobble() {
        val current = item ?: return
        val duration = player.duration.takeIf { it > 0 } ?: return
        if (!scrobbled && player.currentPosition >= duration * 0.9) {
            scrobbled = true
            val api = api ?: return
            AppState.scope.launch { runCatching { api.scrobble(current.ratingKey) } }
        }
    }

    private fun finishedItem() {
        report("stopped")
        // Sleep timer set to the end of this item: stop here instead of going on.
        if (net.jwalter.lotsofmedia.support.SleepTimer.consumeEnd(net.jwalter.lotsofmedia.support.SleepTimer.Target.VIDEO)) { finish(); return }
        val next = queue.firstOrNull()
        if (next != null) { queue = queue.drop(1); start(next, 0) } else finish()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && player.isPlaying) {
            runCatching { enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build()) }
        }
    }

    private var inPip by mutableStateOf(false)
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
    }

    override fun onStop() {
        super.onStop()
        if (!isInPictureInPictureModeCompat()) player.pause()
    }

    private fun isInPictureInPictureModeCompat() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode

    override fun onDestroy() {
        // Timers belong to the player where they were set.
        if (net.jwalter.lotsofmedia.support.SleepTimer.target == net.jwalter.lotsofmedia.support.SleepTimer.Target.VIDEO) net.jwalter.lotsofmedia.support.SleepTimer.cancel()
        if (::player.isInitialized) {
            report("stopped")
            val api = api
            val sid = sessionID
            if (isTranscoding && api != null) AppState.scope.launch { api.stopTranscode(sid) }
            player.release()
        }
        AppState.playbackEnded()
        super.onDestroy()
    }

    @Composable
    private fun PlayerScreen() {
        var showControls by remember { mutableStateOf(true) }
        var options by remember { mutableStateOf(false) }
        var handoff by remember { mutableStateOf(false) }
        var scrubMs by remember { mutableStateOf<Long?>(null) }
        var dismissedMarker by remember { mutableStateOf<Int?>(null) }
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        player = this@VideoPlayerActivity.player
                        setShowSubtitleButton(true)
                        setShowNextButton(false)
                        setShowPreviousButton(false)
                        setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v -> showControls = v == android.view.View.VISIBLE })
                        resizeMode = if (fill) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
                        playerView = this
                        applySubtitleSize()
                        findViewById<DefaultTimeBar>(androidx.media3.ui.R.id.exo_progress)?.addListener(object : TimeBar.OnScrubListener {
                            override fun onScrubStart(timeBar: TimeBar, position: Long) { scrubMs = position }
                            override fun onScrubMove(timeBar: TimeBar, position: Long) { scrubMs = position }
                            override fun onScrubStop(timeBar: TimeBar, position: Long, canceled: Boolean) { scrubMs = null }
                        })
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
            val current = item
            // Scrubbing: the frame at the scrub point, above the time bar.
            val preview = previews
            val at = scrubMs
            if (at != null && preview != null && !inPip) {
                var frame by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
                LaunchedEffect(at / 2000) { preview.image(at)?.let { frame = it } }
                frame?.let { bmp ->
                    Column(Modifier.align(Alignment.BottomCenter).padding(bottom = 110.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Image(bmp.asImageBitmap(), null, contentScale = ContentScale.Crop,
                            modifier = Modifier.width(192.dp).height((192f * bmp.height / bmp.width.coerceAtLeast(1)).dp).clip(RoundedCornerShape(8.dp)))
                        Text(net.jwalter.lotsofmedia.plex.Fmt.clock(at), color = Color.White, modifier = Modifier.padding(top = 4.dp))
                    }
                }
            }
            if (!inPip && current != null) {
                val marker = current.markers.firstOrNull { position in it.startTimeOffset.toLong() until it.endTimeOffset.toLong() }
                if (marker != null && (marker.isIntro || marker.isCredits) && dismissedMarker != marker.startTimeOffset) {
                    val nextUp = marker.isCredits && queue.isNotEmpty() && (marker.final == true || current.markers.lastOrNull() == marker)
                    Row(Modifier.align(Alignment.BottomEnd).padding(end = 24.dp, bottom = 96.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (nextUp) TextButton(onClick = { dismissedMarker = marker.startTimeOffset }) { Text("Watch Credits", color = Color.White) }
                        Button(
                            onClick = { if (nextUp) finishedItem() else player.seekTo(marker.endTimeOffset.toLong()) },
                            colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black),
                        ) { Text(if (marker.isIntro) "Skip Intro" else if (nextUp) "Next Episode" else "Skip Credits") }
                    }
                }
                if (showControls) {
                    Row(Modifier.align(Alignment.TopStart).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { finish() }) { Icon(Icons.Default.Close, "Close", tint = Color.White) }
                        Column(Modifier.padding(start = 4.dp)) {
                            Text(current.displayTitle, color = Color.White, style = androidx.compose.material3.MaterialTheme.typography.titleMedium)
                            current.subtitleLine?.takeIf { current.kind == Kind.EPISODE }?.let {
                                Text(it, color = Color.White.copy(alpha = 0.7f), style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    Row(Modifier.align(Alignment.TopEnd).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        net.jwalter.lotsofmedia.ui.SleepTimerButton(net.jwalter.lotsofmedia.support.SleepTimer.Target.VIDEO, "End of Current Item") { player.pause() }
                        if (api?.isJellyfin == false && localFile == null) IconButton(onClick = { handoff = true }) {
                            Icon(Icons.Default.Cast, "Play on Another Device", tint = Color.White)
                        }
                        if (speedValue != 1f) Text("${if (speedValue % 1f == 0f) speedValue.toInt().toString() else speedValue.toString()}×",
                            color = Color.White, modifier = Modifier.padding(horizontal = 4.dp))
                        IconButton(onClick = { options = true }) { Icon(Icons.Default.Tune, "Playback Options", tint = Color.White) }
                    }
                }
            }
            if (options) PlaybackOptionsSheet(this@VideoPlayerActivity, VIDEO_SPEEDS) { options = false }
            val api = api
            if (handoff && current != null && api != null) {
                net.jwalter.lotsofmedia.ui.HandoffDialog(current, api.serverID, { player.currentPosition }, { player.pause() }) { handoff = false }
            }
            errorText?.let { msg ->
                AlertDialog(
                    onDismissRequest = { finish() },
                    confirmButton = { TextButton(onClick = { finish() }) { Text("OK", color = Cinema.accent) } },
                    title = { Text("Couldn't Play") },
                    text = { Text(msg) },
                )
            }
        }
    }
}
