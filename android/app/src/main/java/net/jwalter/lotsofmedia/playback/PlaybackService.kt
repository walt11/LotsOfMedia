package net.jwalter.lotsofmedia.playback

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.app.MediaMode
import net.jwalter.lotsofmedia.downloads.DownloadManager
import net.jwalter.lotsofmedia.downloads.DownloadRecord
import net.jwalter.lotsofmedia.plex.Kind
import net.jwalter.lotsofmedia.plex.PlexMetadata
import net.jwalter.lotsofmedia.plex.PlexServerApi

/**
 * Keeps music playing in the background, with lock-screen, notification and Bluetooth controls, and serves
 * the Android Auto browse tree (the counterpart of CarPlay): Home, Library, Playlists and Downloads.
 */
@SuppressLint("UnsafeOptInUsageError")
class PlaybackService : MediaLibraryService() {
    private var session: MediaLibrarySession? = null

    override fun onCreate() {
        super.onCreate()
        session = MediaLibrarySession.Builder(this, AudioPlayer.sessionPlayer(), AutoLibrary).build()
        // Android Auto can start the service before the app has ever opened.
        AppState.bootstrapIfNeeded()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = session?.player
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        session?.release()
        session = null
        super.onDestroy()
    }
}

/** The browse tree. Ids: folders are "home", "hub:i", "section:key", "artists:key"…; songs are "t|context|index". */
@SuppressLint("UnsafeOptInUsageError")
object AutoLibrary : MediaLibraryService.MediaLibrarySession.Callback {
    private const val ROOT = "root"
    private const val LIMIT = 500

    /** Song lists already shown, so choosing one plays the rest of its list after it. */
    private val owner get() = Triple(AppState.sessionGeneration, AppState.currentUserID, AppState.selectedServerID)
    private data class Snapshot(val owner: Triple<java.util.UUID, String?, String?>, val tracks: List<Pair<PlexMetadata, String>>)
    private val contexts = LinkedHashMap<String, Snapshot>()
    private val searches = LinkedHashMap<Pair<MediaSession.ControllerInfo, String>, String>()
    private fun remember(context: String, tracks: List<Pair<PlexMetadata, String>>): String {
        val id = "$context:${java.util.UUID.randomUUID()}"
        contexts[id] = Snapshot(owner, tracks.toList())
        while (contexts.size > 64) contexts.remove(contexts.keys.first())
        return id
    }
    private fun tracks(id: String) = contexts[id]?.takeIf { it.owner == owner }?.tracks.orEmpty()
    private var hubs: List<net.jwalter.lotsofmedia.plex.PlexHub> = emptyList()

    private fun <T> future(block: suspend () -> T): ListenableFuture<T> {
        val f = SettableFuture.create<T>()
        AppState.scope.launch {
            runCatching { block() }.onSuccess { f.set(it) }.onFailure { f.setException(it) }
        }
        return f
    }

    /** The server connection, waiting briefly while a cold start connects. */
    private suspend fun api(): PlexServerApi? = AppState.api ?: withTimeoutOrNull(12_000) {
        while (AppState.api == null) delay(250)
        AppState.api
    } ?: AppState.browseAPI

    private val serverID get() = AppState.selectedServerID ?: ""

    override fun onGetLibraryRoot(session: MediaLibraryService.MediaLibrarySession, browser: MediaSession.ControllerInfo,
                                  params: MediaLibraryService.LibraryParams?): ListenableFuture<LibraryResult<MediaItem>> {
        val extras = Bundle().apply {
            putInt("android.media.browse.CONTENT_STYLE_BROWSABLE_HINT", 2)
            putInt("android.media.browse.CONTENT_STYLE_PLAYABLE_HINT", 1)
            putBoolean("android.media.browse.SEARCH_SUPPORTED", true)
        }
        val root = folder(ROOT, "LotsOfMedia")
        return Futures.immediateFuture(LibraryResult.ofItem(root, MediaLibraryService.LibraryParams.Builder().setExtras(extras).build()))
    }

    override fun onGetItem(session: MediaLibraryService.MediaLibrarySession, browser: MediaSession.ControllerInfo,
                           mediaId: String): ListenableFuture<LibraryResult<MediaItem>> {
        val song = song(mediaId)
        val item = song?.let { (m, sid, i) -> track(m, sid, mediaId.removePrefix("t|").substringBeforeLast('|'), i) } ?: folder(mediaId, mediaId)
        return Futures.immediateFuture(LibraryResult.ofItem(item, null))
    }

    override fun onGetChildren(session: MediaLibraryService.MediaLibrarySession, browser: MediaSession.ControllerInfo,
                               parentId: String, page: Int, pageSize: Int,
                               params: MediaLibraryService.LibraryParams?): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = future {
        val before = owner
        val all = runCatching { children(parentId) }.getOrDefault(emptyList()).takeIf { before == owner }.orEmpty()
        val from = (page * pageSize).coerceAtMost(all.size)
        val to = (from + pageSize).coerceAtMost(all.size)
        LibraryResult.ofItemList(ImmutableList.copyOf(if (pageSize in 1 until Int.MAX_VALUE) all.subList(from, to) else all), params)
    }

    private suspend fun children(id: String): List<MediaItem> {
        if (id == ROOT) return listOf(
            folder("home", "Home"), folder("library", "Library"), folder("playlists", "Playlists"), folder("downloads", "Downloads"))
        if (id == "downloads") return songs("downloads", downloads())
        val api = api() ?: return listOf(message("Open LotsOfMedia on your phone to sign in."))
        val kind = id.substringBefore(':')
        val arg = id.substringAfter(':', "")
        return when (kind) {
            "home" -> {
                hubs = MediaMode.MUSIC.filter(api.homeHubs()).filter { it.metadata.isNotEmpty() }
                val recent = runCatching { api.history(true, 0, 40) }.getOrDefault(emptyList())
                    .filter { it.kind == Kind.TRACK }.distinctBy { it.ratingKey }
                (if (recent.isEmpty()) emptyList() else listOf(folder("recent", "Recently Played"))) +
                    hubs.mapIndexed { i, h -> folder("hub:$i", h.title) }
            }
            "recent" -> songs("recent", api.history(true, 0, 60).filter { it.kind == Kind.TRACK }
                .distinctBy { it.ratingKey }.map { it to serverID })
            "hub" -> {
                val hub = hubs.getOrNull(arg.toIntOrNull() ?: -1) ?: return emptyList()
                val tracks = hub.metadata.filter { it.kind == Kind.TRACK }
                if (tracks.size == hub.metadata.size) songs(id, tracks.map { it to serverID })
                else hub.metadata.filter { it.kind != Kind.TRACK }.map(::browsable)
            }
            "library" -> api.sections().filter { MediaMode.MUSIC.includes(it) }.let { sections ->
                if (sections.size == 1) sectionFolders(sections[0].key)
                else sections.map { folder("section:${it.key}", it.title) }
            }
            "section" -> sectionFolders(arg)
            "artists" -> api.sectionItems(arg, 0, LIMIT, "titleSort", 8).metadata.map(::browsable)
            "albums" -> api.sectionItems(arg, 0, LIMIT, "titleSort", 9).metadata.map(::browsable)
            "added" -> api.sectionItems(arg, 0, 60, "addedAt:desc", 9).metadata.map(::browsable)
            "songs" -> songs(id, api.sectionItems(arg, 0, LIMIT, "titleSort", 10).metadata.map { it to serverID })
            "playlists" -> api.playlists().filter { it.playlistType == "audio" }.map { folder("playlist:${it.ratingKey}", it.title, it.leafCount?.let { n -> "$n songs" }, art(it)) }
            "playlist" -> songs(id, api.playlistItems(arg).filter { it.kind == Kind.TRACK }.map { it to serverID })
            "item" -> {
                val kids = api.children(arg)
                if (kids.isNotEmpty() && kids.all { it.kind == Kind.TRACK }) songs(id, kids.map { it to serverID })
                else listOf(folder("all:$arg", "All Songs")) + kids.map(::browsable)
            }
            "all" -> songs(id, api.allLeaves(arg).filter { it.kind == Kind.TRACK }.map { it to serverID })
            else -> emptyList()
        }
    }

    private fun sectionFolders(key: String) = listOf(
        folder("added:$key", "Recently Added"), folder("artists:$key", "Artists"),
        folder("albums:$key", "Albums"), folder("songs:$key", "Songs"))

    private fun downloads(): List<Pair<PlexMetadata, String>> = DownloadManager.records
        .filter { it.isAudio && it.state == DownloadRecord.State.COMPLETED }
        .map { it.metadata to it.serverID }

    private fun songs(context: String, list: List<Pair<PlexMetadata, String>>): List<MediaItem> {
        val key = remember(context, list)
        return list.mapIndexed { i, (m, sid) -> track(m, sid, key, i) }
    }

    private fun song(mediaId: String): Triple<PlexMetadata, String, Int>? {
        if (!mediaId.startsWith("t|")) return null
        val context = mediaId.removePrefix("t|").substringBeforeLast('|')
        val i = mediaId.substringAfterLast('|').toIntOrNull() ?: return null
        val (m, sid) = tracks(context).getOrNull(i) ?: return null
        return Triple(m, sid, i)
    }

    // MARK: Playing

    override fun onSetMediaItems(mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: List<MediaItem>,
                                 startIndex: Int, startPositionMs: Long): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = future {
        val first = mediaItems.getOrNull(startIndex.coerceAtLeast(0)) ?: mediaItems.firstOrNull()
        val id = first?.mediaId.orEmpty()
        val context = id.removePrefix("t|").substringBeforeLast('|')
        val list = if (id.startsWith("t|")) tracks(context) else emptyList()
        val start = song(id)?.third ?: if (id.startsWith("t|")) {
            return@future MediaSession.MediaItemsWithStartPosition(emptyList(), 0, 0)
        } else 0
        if (list.isEmpty()) {
            // Not ours (a resumption request, say): play what was asked for as is.
            MediaSession.MediaItemsWithStartPosition(mediaItems.filter { it.localConfiguration != null }, startIndex, startPositionMs)
        } else {
            val items = AudioPlayer.adopt(list.map { it.first }, start, list.map { it.second })
            MediaSession.MediaItemsWithStartPosition(items, AudioPlayer.index, 0)
        }
    }

    override fun onAddMediaItems(mediaSession: MediaSession, controller: MediaSession.ControllerInfo,
                                 mediaItems: List<MediaItem>): ListenableFuture<List<MediaItem>> {
        // Queued from the car: added through AudioPlayer so its queue stays in step with the player.
        val picks = mediaItems.mapNotNull { song(it.mediaId) }
        picks.groupBy { it.second }.forEach { (sid, group) -> AudioPlayer.enqueue(group.map { it.first }, sid) }
        return Futures.immediateFuture(emptyList())
    }

    // MARK: Search



    override fun onSearch(session: MediaLibraryService.MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String,
                          params: MediaLibraryService.LibraryParams?): ListenableFuture<LibraryResult<Void>> = future {
        val api = api()
        val before = owner
        val key = browser to query
        val request = java.util.UUID.randomUUID().toString()
        searches[key] = request
        while (searches.size > 32) searches.remove(searches.keys.first())
        val results = api?.let {
            runCatching { it.search(query) }.getOrDefault(emptyList()).flatMap { h -> h.metadata }
                .filter { m -> m.kind == Kind.TRACK }.distinctBy { m -> m.ratingKey }.take(60).map { m -> m to serverID }
        } ?: emptyList()
        if (before == owner && searches[key] == request) {
            searches[key] = remember("search", results)
            session.notifySearchResultChanged(browser, query, results.size, params)
        }
        LibraryResult.ofVoid()
    }

    override fun onGetSearchResult(session: MediaLibraryService.MediaLibrarySession, browser: MediaSession.ControllerInfo,
                                   query: String, page: Int, pageSize: Int,
                                   params: MediaLibraryService.LibraryParams?): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        val key = searches[browser to query].orEmpty()
        val all = tracks(key).mapIndexed { i, (m, sid) -> track(m, sid, key, i) }
        val from = (page * pageSize).coerceAtMost(all.size)
        val to = (from + pageSize).coerceAtMost(all.size)
        return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(all.subList(from, to)), params))
    }

    // MARK: Items

    private fun art(m: PlexMetadata): Uri? = AppState.browseAPI?.imageUrl(m.posterThumb, 400, 400)?.let(Uri::parse)

    private fun folder(id: String, title: String, subtitle: String? = null, art: Uri? = null): MediaItem =
        MediaItem.Builder().setMediaId(id).setMediaMetadata(MediaMetadata.Builder()
            .setTitle(title).setSubtitle(subtitle).setArtworkUri(art)
            .setIsBrowsable(true).setIsPlayable(false)
            .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED).build()).build()

    private fun message(text: String): MediaItem = MediaItem.Builder().setMediaId("message")
        .setMediaMetadata(MediaMetadata.Builder().setTitle(text).setIsBrowsable(false).setIsPlayable(false).build()).build()

    private fun browsable(m: PlexMetadata): MediaItem {
        val subtitle = when (m.kind) {
            Kind.ALBUM -> m.parentTitle
            Kind.ARTIST -> null
            else -> m.parentTitle ?: m.grandparentTitle
        }
        val type = when (m.kind) {
            Kind.ALBUM -> MediaMetadata.MEDIA_TYPE_ALBUM
            Kind.ARTIST -> MediaMetadata.MEDIA_TYPE_ARTIST
            Kind.PLAYLIST -> MediaMetadata.MEDIA_TYPE_PLAYLIST
            else -> MediaMetadata.MEDIA_TYPE_FOLDER_MIXED
        }
        val id = if (m.kind == Kind.PLAYLIST) "playlist:${m.ratingKey}" else "item:${m.ratingKey}"
        return MediaItem.Builder().setMediaId(id).setMediaMetadata(MediaMetadata.Builder()
            .setTitle(m.title).setSubtitle(subtitle).setArtworkUri(art(m))
            .setIsBrowsable(true).setIsPlayable(false).setMediaType(type).build()).build()
    }

    private fun track(m: PlexMetadata, sid: String, context: String, i: Int): MediaItem =
        MediaItem.Builder().setMediaId("t|$context|$i").setMediaMetadata(MediaMetadata.Builder()
            .setTitle(m.title).setArtist(m.grandparentTitle ?: m.originalTitle).setAlbumTitle(m.parentTitle)
            .setSubtitle(listOfNotNull(m.grandparentTitle ?: m.originalTitle, m.parentTitle).joinToString(" · "))
            .setArtworkUri(art(m)).setIsBrowsable(false).setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC).build()).build()
}
