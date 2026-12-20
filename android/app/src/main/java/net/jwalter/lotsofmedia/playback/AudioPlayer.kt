package net.jwalter.lotsofmedia.playback

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.plex.Http
import net.jwalter.lotsofmedia.plex.PlexClient
import net.jwalter.lotsofmedia.plex.PlexMetadata
import net.jwalter.lotsofmedia.plex.PlexServerApi
import net.jwalter.lotsofmedia.plex.ServerDirectory
import java.util.UUID

/** Music playback with a queue, shuffle and repeat, kept running in the background by [PlaybackService]. */
@SuppressLint("UnsafeOptInUsageError")
object AudioPlayer {
    data class Entry(val item: PlexMetadata, val serverID: String, val uid: String = UUID.randomUUID().toString())
    enum class Repeat { OFF, ALL, ONE }

    private var appContext: Context? = null
    private var _player: ExoPlayer? = null
    val player: ExoPlayer? get() = _player

    var queue by mutableStateOf<List<Entry>>(emptyList()); private set
    var index by mutableIntStateOf(0); private set
    var isPlaying by mutableStateOf(false); private set
    var position by mutableLongStateOf(0L); private set
    var duration by mutableLongStateOf(0L); private set
    var shuffle by mutableStateOf(false); private set
    var repeat by mutableStateOf(Repeat.OFF); private set
    val current: Entry? get() = queue.getOrNull(index)
    private var ticker: Job? = null
    private val scrobbled = mutableSetOf<String>()
    private var sessionID = UUID.randomUUID().toString()

    fun init(context: Context) { appContext = context.applicationContext }

    private fun ensurePlayer(): ExoPlayer {
        _player?.let { return it }
        val ctx = appContext!!
        val dataSource = OkHttpDataSource.Factory(Http.client)
        dataSourceFactory = dataSource
        val p = ExoPlayer.Builder(ctx)
            .setMediaSourceFactory(DefaultMediaSourceFactory(ctx).setDataSourceFactory(dataSource))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        p.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                if (!playing && p.playbackState != Player.STATE_ENDED) cancelCrossfade()
                report(if (playing) "playing" else "paused")
            }
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                // Sleep timer set to the end of the song: stop as the next one starts.
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && net.jwalter.lotsofmedia.support.SleepTimer.consumeEnd(
                        net.jwalter.lotsofmedia.support.SleepTimer.Target.MUSIC)) p.pause()
                index = p.currentMediaItemIndex
                duration = 0
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) handOffCrossfade(p) else cancelCrossfade()
                applySoundCheck()
                report("playing")
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) duration = p.duration.coerceAtLeast(0)
                if (state == Player.STATE_ENDED) report("stopped")
            }
        })
        _player = p
        return p
    }

    /** Sound Check: songs play at a consistent volume using the server's loudness analysis (quieter only). */
    private fun soundCheckVolume(entry: Entry?): Float {
        val gain = if (net.jwalter.lotsofmedia.support.MediaPreferences.musicSoundCheck)
            entry?.item?.primaryPart?.audioStreams?.firstOrNull()?.gain else null
        return gain?.let { Math.pow(10.0, it / 20).toFloat().coerceIn(0.05f, 1f) } ?: 1f
    }

    fun applySoundCheck() {
        val p = _player ?: return
        if (crossfade != null) return
        p.volume = soundCheckVolume(queue.getOrNull(p.currentMediaItemIndex)) * fadeFactor(p)
    }

    // MARK: Fades and crossfade

    /** The next song playing early on a helper player while the volumes cross. */
    private class Crossfade(val player: ExoPlayer, val uid: String, val seconds: Int, val incoming: Float, val outgoing: Float) {
        var startedAt = 0L
        var waitedTicks = 0
    }
    private var crossfade: Crossfade? = null
    private var dataSourceFactory: OkHttpDataSource.Factory? = null

    /** Volume multiplier for "Fade Between Songs" (off while crossfade is on). */
    private fun fadeFactor(p: ExoPlayer): Float {
        val prefs = net.jwalter.lotsofmedia.support.MediaPreferences
        val fade = prefs.musicFadeSeconds
        if (fade <= 0 || prefs.musicCrossfadeSeconds > 0) return 1f
        val dur = p.duration
        if (dur <= 0 || dur < fade * 3000L) return 1f
        val pos = p.currentPosition
        val fadeIn = (pos / (fade * 1000f)).coerceIn(0f, 1f)
        val fadeOut = ((dur - pos) / (fade * 1000f)).coerceIn(0f, 1f)
        return minOf(fadeIn, fadeOut)
    }

    /** When the overlap starts, or null: crossfade off, a song too short for one, or a playhead already past it. */
    fun crossfadeStart(lengthMs: Long, fadeSeconds: Int, playheadMs: Long, nowWindowMs: Long = 400): Long? {
        if (fadeSeconds <= 0 || lengthMs <= 0 || lengthMs <= fadeSeconds * 3000L) return null
        val start = lengthMs - fadeSeconds * 1000L
        return if (playheadMs in start..(start + nowWindowMs)) start else null
    }

    private fun updateFades(p: ExoPlayer) {
        val fade = crossfade
        if (fade == null) {
            val seconds = net.jwalter.lotsofmedia.support.MediaPreferences.musicCrossfadeSeconds
            if (p.isPlaying && crossfadeStart(p.duration, seconds, p.currentPosition) != null) startCrossfade(p, seconds)
            else if (p.isPlaying) p.volume = soundCheckVolume(queue.getOrNull(p.currentMediaItemIndex)) * fadeFactor(p)
            return
        }
        // The old song keeps its volume until the new one is actually playing. If it isn't within
        // half the fade (slow network) or it fails, the overlap is dropped and the usual gapless
        // change happens instead of a fade into silence.
        if (!p.isPlaying) return cancelCrossfade()
        if (fade.player.playerError != null) return cancelCrossfade()
        if (fade.startedAt == 0L) {
            if (fade.player.isPlaying) fade.startedAt = System.currentTimeMillis()
            else if (++fade.waitedTicks * 100 > fade.seconds * 500) return cancelCrossfade()
            return
        }
        // Restore the first song if the second starts rebuffering during the fade.
        if (fade.player.playbackState == Player.STATE_BUFFERING) return cancelCrossfade()
        val total = (fade.seconds * 1000L - fade.waitedTicks * 100L).coerceAtLeast(100)
        val f = ((System.currentTimeMillis() - fade.startedAt).toFloat() / total).coerceIn(0f, 1f)
        // Equal-power curves keep the loudness steady through the middle.
        p.volume = fade.outgoing * kotlin.math.cos(f * Math.PI / 2).toFloat()
        fade.player.volume = fade.incoming * kotlin.math.sin(f * Math.PI / 2).toFloat()
    }

    /**
     * Starts the next song on a helper player. Only for a next song that is a file (direct or
     * downloaded): conversions can't be joined mid-song. Not over cellular.
     */
    private fun startCrossfade(p: ExoPlayer, seconds: Int) {
        if (crossfade != null || repeat == Repeat.ONE || AppState.isCellular) return
        if (net.jwalter.lotsofmedia.support.SleepTimer.isSet(net.jwalter.lotsofmedia.support.SleepTimer.Target.MUSIC)) return
        val nextIndex = p.nextMediaItemIndex
        if (nextIndex == C.INDEX_UNSET) return
        val nextItem = p.getMediaItemAt(nextIndex)
        if (nextItem.localConfiguration?.mimeType == MimeTypes.APPLICATION_M3U8) return
        val entry = queue.firstOrNull { it.uid == nextItem.mediaId } ?: return
        val ctx = appContext ?: return
        val helper = ExoPlayer.Builder(ctx)
            .setMediaSourceFactory(DefaultMediaSourceFactory(ctx).setDataSourceFactory(dataSourceFactory ?: OkHttpDataSource.Factory(Http.client)))
            .build()
        helper.volume = 0f
        helper.setMediaItem(nextItem)
        helper.prepare()
        helper.play()
        crossfade = Crossfade(helper, entry.uid, seconds, soundCheckVolume(entry), p.volume)
    }

    /** The old song ended and the main player moved to the next one: line it up with the helper, then let the helper go. */
    private fun handOffCrossfade(p: ExoPlayer) {
        val fade = crossfade ?: return
        if (p.currentMediaItem?.mediaId != fade.uid) return cancelCrossfade()
        val at = fade.player.currentPosition
        crossfade = null
        p.seekTo(at)
        p.volume = fade.incoming
        fade.player.release()
    }

    /** Skipping, pausing or stopping during an overlap: the helper stops and volume returns. */
    private fun cancelCrossfade() {
        val fade = crossfade ?: return
        crossfade = null
        fade.player.release()
        applySoundCheck()
    }

    private fun api(serverID: String): PlexServerApi? =
        if (serverID == AppState.selectedServerID) AppState.api ?: AppState.browseAPI else ServerDirectory.api(serverID)

    private fun mediaItem(entry: Entry): MediaItem? {
        val item = entry.item
        val local = net.jwalter.lotsofmedia.downloads.DownloadManager.record(entry.serverID, item.ratingKey)
            ?.let { net.jwalter.lotsofmedia.downloads.DownloadManager.localFile(it) }
        if (local != null) {
            return MediaItem.Builder().setUri(Uri.fromFile(local)).setMediaId(entry.uid)
                .setMediaMetadata(MediaMetadata.Builder().setTitle(item.title).setArtist(item.grandparentTitle ?: item.originalTitle)
                    .setAlbumTitle(item.parentTitle).build()).build()
        }
        val api = api(entry.serverID) ?: return null
        val media = item.primaryMedia
        val bitrate = net.jwalter.lotsofmedia.support.MediaPreferences.musicBitrate
        val direct = bitrate == 0 && media != null && PlaybackDecider.canPlayOnDevice(media, item.kind)
        val url = if (direct) PlaybackDecider.directUrl(api, item) else null
        val uri = url ?: PlaybackDecider.transcodeUrl(api, item, StreamingQuality.ORIGINAL, sessionID, AppState.isLocalConnection,
            music = true, musicBitrate = if (bitrate > 0) bitrate else 320)
        val art = api.imageUrl(item.posterThumb, 600, 600)
        return MediaItem.Builder().setUri(uri).setMediaId(entry.uid)
            .setMimeType(if (url == null) MimeTypes.APPLICATION_M3U8 else null)
            .setMediaMetadata(MediaMetadata.Builder()
                .setTitle(item.title).setArtist(item.grandparentTitle ?: item.originalTitle).setAlbumTitle(item.parentTitle)
                .setArtworkUri(art?.let(Uri::parse)).build())
            .build()
    }

    fun play(items: List<PlexMetadata>, startIndex: Int, serverID: String) {
        val entries = items.map { Entry(it, serverID) }
        if (entries.isEmpty()) return
        queue = entries
        index = startIndex.coerceIn(0, entries.lastIndex)
        val p = ensurePlayer()
        p.setMediaItems(entries.mapNotNull(::mediaItem), index, 0)
        p.shuffleModeEnabled = shuffle
        p.prepare()
        p.play()
        startService()
        startTicker()
    }

    /** The player the media session wraps; created up front so Android Auto can connect before anything plays. */
    fun sessionPlayer(): ExoPlayer = ensurePlayer()

    /**
     * A queue chosen from Android Auto: the queue state is set here and the session hands the returned items
     * to the player itself.
     */
    fun adopt(items: List<PlexMetadata>, startIndex: Int, serverIDs: List<String>): List<MediaItem> {
        val entries = items.mapIndexed { i, it -> Entry(it, serverIDs.getOrElse(i) { serverIDs.first() }) }
        val playable = entries.mapNotNull { e -> mediaItem(e)?.let { e to it } }
        if (playable.isEmpty()) return emptyList()
        cancelCrossfade()
        queue = playable.map { it.first }
        val start = entries.getOrNull(startIndex)
        index = playable.indexOfFirst { it.first === start }.coerceAtLeast(0)
        ensurePlayer().shuffleModeEnabled = shuffle
        startService()
        startTicker()
        return playable.map { it.second }
    }

    /** Playback Info for the current song. */
    suspend fun diagnostics(): PlaybackDiagnostics {
        val entry = current ?: return PlaybackDiagnostics()
        val p = _player ?: return PlaybackDiagnostics()
        val config = p.currentMediaItem?.localConfiguration
        val bitrate = net.jwalter.lotsofmedia.support.MediaPreferences.musicBitrate
        return PlaybackDiagnostics.build(entry.item, api(entry.serverID), p, isDownloaded = config?.uri?.scheme == "file",
            isConverting = config?.mimeType == MimeTypes.APPLICATION_M3U8, transcodeSessionID = sessionID,
            qualityLabel = if (bitrate == 0) "Original" else "$bitrate kbps", qualityIsOriginal = bitrate == 0, stalls = 0, error = null)
    }

    fun playShuffled(items: List<PlexMetadata>, serverID: String) {
        shuffle = false
        play(items.shuffled(), 0, serverID)
    }

    fun playNext(item: PlexMetadata, serverID: String) {
        if (queue.isEmpty()) { play(listOf(item), 0, serverID); return }
        val e = Entry(item, serverID)
        val at = (index + 1).coerceAtMost(queue.size)
        queue = queue.toMutableList().apply { add(at, e) }
        mediaItem(e)?.let { _player?.addMediaItem(at, it) }
    }

    fun enqueue(items: List<PlexMetadata>, serverID: String) {
        if (queue.isEmpty()) { play(items, 0, serverID); return }
        val entries = items.map { Entry(it, serverID) }
        queue = queue + entries
        _player?.addMediaItems(entries.mapNotNull(::mediaItem))
    }

    fun remove(at: Int) {
        if (at == index || at !in queue.indices) return
        queue = queue.toMutableList().apply { removeAt(at) }
        _player?.removeMediaItem(at)
        if (at < index) index--
    }

    /** Reorders upcoming songs; the current song and those already played stay put. */
    fun move(from: Int, to: Int) {
        if (from <= index || to <= index || from !in queue.indices || to !in queue.indices || from == to) return
        queue = queue.toMutableList().apply { add(to, removeAt(from)) }
        _player?.moveMediaItem(from, to)
    }

    fun jump(to: Int) { _player?.seekTo(to, 0); _player?.play() }
    fun toggle() { _player?.let { if (it.isPlaying) it.pause() else it.play() } }
    fun pause() { _player?.pause() }
    fun next() { _player?.seekToNextMediaItem() }
    fun previous() {
        val p = _player ?: return
        if (p.currentPosition > 3000 || !p.hasPreviousMediaItem()) p.seekTo(0) else p.seekToPreviousMediaItem()
    }
    fun seek(ms: Long) { cancelCrossfade(); _player?.seekTo(ms); position = ms }

    fun toggleShuffle() {
        shuffle = !shuffle
        _player?.shuffleModeEnabled = shuffle
    }

    fun cycleRepeat() {
        repeat = when (repeat) { Repeat.OFF -> Repeat.ALL; Repeat.ALL -> Repeat.ONE; Repeat.ONE -> Repeat.OFF }
        _player?.repeatMode = when (repeat) { Repeat.OFF -> Player.REPEAT_MODE_OFF; Repeat.ALL -> Player.REPEAT_MODE_ALL; Repeat.ONE -> Player.REPEAT_MODE_ONE }
    }

    fun stop() {
        cancelCrossfade()
        report("stopped")
        _player?.stop()
        _player?.clearMediaItems()
        queue = emptyList()
        index = 0
        isPlaying = false
        ticker?.cancel()
        appContext?.let { it.stopService(Intent(it, PlaybackService::class.java)) }
    }

    private fun startService() {
        val ctx = appContext ?: return
        runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, PlaybackService::class.java)) }
            .onFailure { runCatching { ctx.startService(Intent(ctx, PlaybackService::class.java)) } }
    }

    private fun startTicker() {
        if (ticker?.isActive == true) return
        ticker = AppState.scope.launch {
            var tick = 0
            while (isActive) {
                delay(100)
                val p = _player ?: continue
                updateFades(p)
                tick++
                if (tick % 5 != 0) continue
                position = p.currentPosition
                if (p.duration > 0) duration = p.duration
                if (tick % 100 == 0 && p.isPlaying) report("playing")
                val entry = current
                if (entry != null && duration > 0 && position >= duration * 0.9 && scrobbled.add(entry.uid)) {
                    api(entry.serverID)?.let { api -> launch { runCatching { api.scrobble(entry.item.ratingKey) } } }
                }
            }
        }
    }

    private fun report(state: String) {
        val entry = current ?: return
        val api = api(entry.serverID) ?: return
        val time = _player?.currentPosition ?: 0
        val dur = _player?.duration?.takeIf { it > 0 } ?: entry.item.duration?.toLong()
        val sid = sessionID
        AppState.scope.launch { runCatching { api.timeline(entry.item.ratingKey, entry.item.key, state, time, dur, sid) } }
    }
}
