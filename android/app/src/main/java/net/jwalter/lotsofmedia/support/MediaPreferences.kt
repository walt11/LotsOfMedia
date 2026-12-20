package net.jwalter.lotsofmedia.support

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.app.MediaMode
import net.jwalter.lotsofmedia.downloads.DownloadManager
import net.jwalter.lotsofmedia.downloads.DownloadRecord
import net.jwalter.lotsofmedia.playback.StreamingQuality
import net.jwalter.lotsofmedia.plex.Http
import net.jwalter.lotsofmedia.plex.Kind
import net.jwalter.lotsofmedia.plex.PlexClient
import net.jwalter.lotsofmedia.plex.PlexError
import net.jwalter.lotsofmedia.plex.PlexMetadata
import net.jwalter.lotsofmedia.plex.PlexServerApi
import net.jwalter.lotsofmedia.plex.parseElement

/** Favorites, Watch Later, Home layout and playback choices, kept on this device per profile and server. */
object MediaPreferences {
    /** Bumped on every change, so Compose re-reads. */
    var revision by mutableIntStateOf(0); private set
    private val cache = mutableMapOf<String, List<PlexMetadata>>()

    fun scope(user: String?, server: String?): String = listOf(user ?: "local", server ?: "none").joinToString("") { "${it.length}:$it" }
    val currentScope: String get() = scope(AppState.currentUserID, AppState.selectedServerID)

    private fun readItems(key: String): List<PlexMetadata> {
        cache[key]?.let { return it }
        val list = (Storage.string(key)?.let { parseElement(it) } as? JsonArray)?.mapNotNull { (it as? JsonObject)?.let(PlexMetadata::from) }.orEmpty()
        cache[key] = list
        return list
    }

    private fun writeItems(key: String, items: List<PlexMetadata>) {
        Storage.setString(key, JsonArray(items.mapNotNull { it.raw }).toString())
        cache[key] = items
        revision++
    }

    // MARK: Remembered languages (per profile)

    /** ISO 639-2 code ("eng"), or null when there's no preference yet. */
    fun preferredAudioLanguage(scope: String = currentScope): String? { revision; return Storage.string("lang.audio.$scope") }
    /** ISO 639-2 code, "off", or null when there's no preference yet. */
    fun preferredSubtitleLanguage(scope: String = currentScope): String? { revision; return Storage.string("lang.subtitle.$scope") }
    fun rememberAudio(code: String?, scope: String = currentScope) {
        if (code.isNullOrEmpty()) return
        Storage.setString("lang.audio.$scope", code); revision++
    }
    /** `null` means subtitles were turned off. */
    fun rememberSubtitle(code: String?, scope: String = currentScope) {
        if (code != null && code.isEmpty()) return
        Storage.setString("lang.subtitle.$scope", code ?: "off"); revision++
    }
    fun clearLanguagePreferences(scope: String = currentScope) {
        Storage.setString("lang.audio.$scope", null); Storage.setString("lang.subtitle.$scope", null); revision++
    }

    /** Subtitle text size in the video player. */
    enum class SubtitleSize(val label: String, val scale: Float) { SMALL("Small", 0.8f), MEDIUM("Medium", 1f), LARGE("Large", 1.25f), EXTRA_LARGE("Extra Large", 1.6f) }
    var subtitleSize: SubtitleSize
        get() { revision; return runCatching { SubtitleSize.valueOf(Storage.string("subtitleSize") ?: "") }.getOrDefault(SubtitleSize.MEDIUM) }
        set(v) { Storage.setString("subtitleSize", v.name); revision++ }

    // MARK: Favorites

    fun favorites(scope: String = currentScope, mode: MediaMode): List<PlexMetadata> { revision; return readItems("favorites.$scope").filter(mode::includes) }
    fun isFavorite(item: PlexMetadata, scope: String = currentScope): Boolean { revision; return readItems("favorites.$scope").any { it.ratingKey == item.ratingKey } }
    fun toggleFavorite(item: PlexMetadata, scope: String = currentScope) {
        val list = readItems("favorites.$scope")
        writeItems("favorites.$scope", if (list.any { it.ratingKey == item.ratingKey }) list.filter { it.ratingKey != item.ratingKey } else listOf(item) + list)
    }

    // MARK: Watch Later (per profile and server, separate from Favorites)

    fun watchLater(scope: String = currentScope): List<PlexMetadata> { revision; return readItems("watchLater.$scope") }
    fun isInWatchLater(item: PlexMetadata, scope: String = currentScope) = watchLater(scope).any { it.ratingKey == item.ratingKey }
    fun toggleWatchLater(item: PlexMetadata, scope: String = currentScope) {
        val list = readItems("watchLater.$scope")
        writeItems("watchLater.$scope", if (list.any { it.ratingKey == item.ratingKey }) list.filter { it.ratingKey != item.ratingKey } else list + item)
    }
    fun setWatchLater(items: List<PlexMetadata>, scope: String = currentScope) = writeItems("watchLater.$scope", items)
    var watchLaterRemovesWatched: Boolean
        get() { revision; return Storage.bool("watchLater.autoRemove", true) }
        set(v) { Storage.setBool("watchLater.autoRemove", v); revision++ }

    /** Keeps Watch Later's metadata current and drops watched items when that's turned on. */
    suspend fun refreshWatchLater() {
        val scope = currentScope
        val saved = watchLater(scope)
        val api = AppState.browseAPI ?: return
        if (saved.isEmpty()) return
        val fresh = mutableMapOf<String, PlexMetadata>()
        saved.chunked(50).forEach { chunk ->
            runCatching { api.container("/library/metadata/" + chunk.joinToString(",") { it.ratingKey }).metadata }.getOrNull()?.forEach { fresh[it.ratingKey] = it }
        }
        // Only trust removals from a live answer; cached data can be out of date.
        val removeWatched = watchLaterRemovesWatched && AppState.isOnline
        if (scope != currentScope) return
        val updated = watchLater(scope).mapNotNull { item -> val cur = fresh[item.ratingKey] ?: item; if (removeWatched && cur.isWatched) null else cur }
        if (updated.map { it.ratingKey } != saved.map { it.ratingKey } || fresh.isNotEmpty()) setWatchLater(updated, scope)
    }

    // MARK: Home layout

    data class HomeLayout(val order: List<String>, val hidden: Set<String>)

    fun homeSections(mode: MediaMode) = if (mode == MediaMode.MUSIC)
        listOf("shortcuts", "recent", "playlists", "mixes", "albums", "favorites", "recommendations")
        else listOf("resume", "holiday", "watchLater", "recent", "next", "favorites", "recommendations", "featured")

    /** A calm Home to start with; the rest can be turned on in Customize Home. */
    fun hiddenByDefault(mode: MediaMode) = if (mode == MediaMode.MUSIC) setOf("shortcuts", "favorites", "recommendations") else setOf("featured")

    fun sectionTitle(id: String, mode: MediaMode) = when (id) {
        "shortcuts" -> "Library Shortcuts"
        "recent" -> if (mode == MediaMode.MUSIC) "Recently Played" else "Recently Added"
        "resume" -> "Continue Watching"
        "albums" -> "New Albums"
        "next" -> "Next Episodes"
        "favorites" -> "Favorites"
        "watchLater" -> "Watch Later"
        "mixes" -> "Mixes"
        "playlists" -> "Playlists"
        "featured" -> "Featured Artwork"
        "holiday" -> "Holiday Picks"
        else -> "Recommendations"
    }

    fun layout(mode: MediaMode, scope: String = currentScope): HomeLayout {
        revision
        val defaults = homeSections(mode)
        val saved = Storage.string("home.$scope.${mode.name}")
        if (saved == null) return HomeLayout(defaults, hiddenByDefault(mode))
        val parts = saved.split("|", limit = 2)
        val order = parts[0].split(",").filter { it.isNotEmpty() }
        val hidden = parts.getOrNull(1)?.split(",")?.filter { it.isNotEmpty() }?.toSet().orEmpty()
        // Sections added in an update go right after the section they follow by default.
        val seen = mutableSetOf<String>()
        val result = order.filter { it in defaults && seen.add(it) }.toMutableList()
        defaults.forEachIndexed { i, id ->
            if (id in seen) return@forEachIndexed
            val anchor = defaults.take(i).lastOrNull { it in result }
            val at = anchor?.let { result.indexOf(it) + 1 } ?: result.size
            result.add(at, id); seen += id
        }
        return HomeLayout(result, hidden.intersect(defaults.toSet()))
    }

    fun setLayout(layout: HomeLayout, mode: MediaMode, scope: String = currentScope) {
        Storage.setString("home.$scope.${mode.name}", layout.order.joinToString(",") + "|" + layout.hidden.joinToString(","))
        revision++
    }

    fun resetLayout(mode: MediaMode, scope: String = currentScope) = setLayout(HomeLayout(homeSections(mode), emptySet()), mode, scope)

    // MARK: Playback

    var musicBitrate: Int
        get() { revision; return Storage.string("playback.music.bitrate")?.toIntOrNull() ?: 0 }
        set(v) { Storage.setString("playback.music.bitrate", "$v"); revision++ }
    var musicSoundCheck: Boolean
        get() { revision; return Storage.bool("playback.music.soundCheck", true) }
        set(v) { Storage.setBool("playback.music.soundCheck", v); revision++ }
    var musicCrossfadeSeconds: Int
        get() { revision; return Storage.string("playback.music.crossfade")?.toIntOrNull() ?: 0 }
        set(v) { Storage.setString("playback.music.crossfade", "$v"); revision++ }
    /** Seconds of fade-in/out between songs (0 = off; songs still change without a gap). */
    var musicFadeSeconds: Int
        get() { revision; return Storage.string("playback.music.fade")?.toIntOrNull() ?: 0 }
        set(v) { Storage.setString("playback.music.fade", "$v"); revision++ }
    val crossfadeChoices = listOf(0, 4, 8, 12)
    val fadeChoices = listOf(0, 2, 4, 6)
    fun allowsCellular(mode: MediaMode): Boolean { revision; return Storage.bool("playback.${mode.name}.cellular", true) }
    fun setCellular(allowed: Boolean, mode: MediaMode) { Storage.setBool("playback.${mode.name}.cellular", allowed); revision++ }
    fun streamAllowed(mode: MediaMode) = !AppState.isCellular || allowsCellular(mode)
    val videoQuality: StreamingQuality get() = AppState.streamingQuality
}

/** Stops playback after a while, or at the end of the current item. */
object SleepTimer {
    enum class Target { VIDEO, MUSIC }
    var deadline by mutableStateOf<Long?>(null); private set
    var atEnd by mutableStateOf(false); private set
    var target by mutableStateOf<Target?>(null); private set
    private var job: Job? = null
    /** What the timer pauses; set by the player that owns it. */
    var onFire: (() -> Unit)? = null

    fun isSet(t: Target) = target == t && (deadline != null || atEnd)

    fun set(minutes: Int, t: Target, pause: () -> Unit) {
        cancel()
        target = t; onFire = pause
        val at = System.currentTimeMillis() + minutes * 60_000L
        deadline = at
        job = AppState.scope.launch {
            delay(minutes * 60_000L)
            if (deadline == at) { onFire?.invoke(); cancel() }
        }
    }

    fun finishItem(t: Target, pause: () -> Unit) { cancel(); target = t; onFire = pause; atEnd = true }

    /** At the end of an item: true when the timer stopped playback. */
    fun consumeEnd(t: Target): Boolean {
        if (target != t || !atEnd) return false
        onFire?.invoke(); cancel(); return true
    }

    fun cancel() { job?.cancel(); job = null; deadline = null; atEnd = false; target = null; onFire = null }
}

/** The plex.tv Watchlist: one list per Plex account, shared by every Plex app. */
object PlexWatchlist {
    private const val BASE = "https://discover.provider.plex.tv/"
    var items by mutableStateOf<List<PlexMetadata>>(emptyList()); private set
    var keys by mutableStateOf<Set<String>>(emptySet()); private set
    var isLoading by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set
    private var token: String? = null

    /** The Watchlist's own key: the last part of the item's Plex guid (episodes and seasons use their show's). */
    fun discoverKey(item: PlexMetadata): String? {
        val guid = when (item.kind) {
            Kind.MOVIE, Kind.SHOW -> item.guid
            Kind.SEASON -> item.parentGuid
            Kind.EPISODE -> item.grandparentGuid
            else -> null
        } ?: return null
        if (!guid.startsWith("plex://")) return null
        return guid.substringAfterLast("/").takeIf { it.isNotEmpty() }
    }

    fun canAdd(item: PlexMetadata) = discoverKey(item) != null
    fun contains(item: PlexMetadata) = discoverKey(item)?.let { it in keys } ?: false

    private suspend fun request(path: String, query: List<Pair<String, String>>, method: String, token: String): Http.Result {
        val q = query.joinToString("&") { (k, v) -> android.net.Uri.encode(k) + "=" + android.net.Uri.encode(v) }
        val r = Http.send(BASE + path + (if (q.isEmpty()) "" else "?$q"), method, PlexClient.headers(token))
        if (r.code !in 200..299) throw PlexError.Http(r.code, r.body)
        return r
    }

    suspend fun refresh(token: String?) {
        if (token != this.token) { this.token = token; items = emptyList(); keys = emptySet(); error = null }
        if (token == null) return
        isLoading = true
        try {
            val all = mutableListOf<PlexMetadata>()
            var start = 0
            while (true) {
                val page = PlexServerApi.decodeContainer(request("library/sections/watchlist/all", listOf("sort" to "watchlistedAt:desc",
                    "X-Plex-Container-Start" to "$start", "X-Plex-Container-Size" to "100"), "GET", token).body)
                all += page.metadata
                start += page.metadata.size
                if (page.metadata.isEmpty() || start >= (page.totalSize ?: 0)) break
            }
            items = all; keys = all.mapNotNull(::discoverKey).toSet(); error = null
        } catch (e: Exception) { error = e.message }
        isLoading = false
    }

    suspend fun toggle(item: PlexMetadata, token: String?) {
        val key = discoverKey(item)
        if (token == null || key == null) throw PlexError.NotSignedIn
        val adding = key !in keys
        request(if (adding) "actions/addToWatchlist" else "actions/removeFromWatchlist", listOf("ratingKey" to key), "PUT", token)
        if (adding) { keys = keys + key; refresh(token) } else { keys = keys - key; items = items.filter { discoverKey(it) != key } }
    }

    /** The same movie or show in a server's library, if it has it. */
    suspend fun localMatch(entry: PlexMetadata, api: PlexServerApi): PlexMetadata? {
        val guid = entry.guid ?: return null
        return runCatching { api.container("/library/all", listOf("guid" to guid)).metadata }.getOrNull()
            ?.firstOrNull { it.kind == Kind.MOVIE || it.kind == Kind.SHOW }
    }
}

/** Rule-based song collections built from the library and this device. */
enum class MusicMix(val title: String, val subtitle: String) {
    FAVORITES_NOT_RECENT("Favorites to Revisit", "Favorites you haven't played in a month"),
    RECENTLY_ADDED("Recently Added", "The newest songs in your library"),
    DOWNLOADED("Downloaded Songs", "Only songs saved on this device"),
    MOST_PLAYED("Most Played", "Your most-played songs"),
    REDISCOVER("Rediscover", "Played often, but not for three months");

    val isOffline get() = this == DOWNLOADED

    companion object {
        const val LIMIT = 100
        private const val DAY = 86_400L
        fun notPlayedSince(tracks: List<PlexMetadata>, days: Long, now: Long = System.currentTimeMillis() / 1000) =
            tracks.filter { t -> t.lastViewedAt?.let { it < now - days * DAY } ?: true }
        fun mostPlayed(tracks: List<PlexMetadata>) = tracks.filter { (it.viewCount ?: 0) > 0 }.sortedByDescending { it.viewCount ?: 0 }
        fun unique(tracks: List<PlexMetadata>): List<PlexMetadata> { val seen = mutableSetOf<String>(); return tracks.filter { it.kind == Kind.TRACK && seen.add(it.ratingKey) } }

        suspend fun load(mix: MusicMix): List<PlexMetadata> {
            val sid = AppState.selectedServerID ?: ""
            if (mix == DOWNLOADED) return DownloadManager.records.filter { it.serverID == sid && it.isAudio && it.state == DownloadRecord.State.COMPLETED }
                .sortedByDescending { it.addedAt }.map { it.metadata }
            val api = AppState.browseAPI ?: throw PlexError.NoServer
            if (mix == FAVORITES_NOT_RECENT) {
                val tracks = mutableListOf<PlexMetadata>()
                for (fav in MediaPreferences.favorites(mode = MediaMode.MUSIC)) {
                    if (fav.kind == Kind.TRACK) tracks += fav
                    else if (fav.kind == Kind.ALBUM || fav.kind == Kind.ARTIST) tracks += runCatching { api.allLeaves(fav.ratingKey) }.getOrDefault(emptyList())
                    if (tracks.size > 1000) break
                }
                // Saved favorites carry old play counts; use the server's current ones.
                val fresh = mutableMapOf<String, PlexMetadata>()
                unique(tracks).chunked(50).forEach { c ->
                    runCatching { api.container("/library/metadata/" + c.joinToString(",") { it.ratingKey }).metadata }.getOrNull()?.forEach { fresh[it.ratingKey] = it }
                }
                return notPlayedSince(unique(tracks).map { fresh[it.ratingKey] ?: it }, 30).shuffled().take(LIMIT)
            }
            var songs = mutableListOf<PlexMetadata>()
            for (section in api.sections().filter { it.type == "artist" }) {
                songs += api.page("/library/sections/${section.key}/all", 0, if (mix == RECENTLY_ADDED) LIMIT else 500,
                    listOf("type" to "10", "sort" to if (mix == RECENTLY_ADDED) "addedAt:desc" else "viewCount:desc")).metadata
            }
            songs = unique(songs).toMutableList()
            return when (mix) {
                RECENTLY_ADDED -> songs.sortedByDescending { it.addedAt ?: 0 }.take(LIMIT)
                MOST_PLAYED -> mostPlayed(songs).take(LIMIT)
                REDISCOVER -> notPlayedSince(mostPlayed(songs), 90).take(LIMIT)
                else -> emptyList()
            }
        }
    }
}

/** "Start Radio": a long queue of music like one song. */
object MusicRadio {
    private const val LENGTH = 60

    suspend fun tracks(seed: PlexMetadata, api: PlexServerApi): List<PlexMetadata> {
        val sonic = runCatching { api.container("/library/metadata/${seed.ratingKey}/nearest", listOf("limit" to "$LENGTH", "maxDistance" to "0.25")).metadata }
            .getOrDefault(emptyList())
        if (sonic.count { it.kind == Kind.TRACK } >= 10) return assemble(seed, sonic.shuffled())
        val section = seed.librarySectionID?.toString() ?: runCatching { api.sections().firstOrNull { it.type == "artist" }?.key }.getOrNull()
        var sameArtist = emptyList<PlexMetadata>()
        val similarArtists = mutableListOf<PlexMetadata>()
        val sameGenre = mutableListOf<PlexMetadata>()
        seed.grandparentRatingKey?.let { artistKey ->
            sameArtist = runCatching { api.allLeaves(artistKey) }.getOrDefault(emptyList()).shuffled().take(LENGTH / 4)
            val similar = runCatching { api.container("/library/metadata/$artistKey/similar").metadata }.getOrDefault(emptyList())
                .filter { it.kind == Kind.ARTIST }.shuffled().take(6)
            for (a in similar) similarArtists += runCatching { api.allLeaves(a.ratingKey) }.getOrDefault(emptyList()).shuffled().take(8)
            val artist = runCatching { api.metadata(artistKey) }.getOrNull()
            if (section != null && artist != null) for (filter in artist.genres.mapNotNull { it.filter }.take(2)) {
                val parts = filter.split("=", limit = 2)
                if (parts.size != 2) continue
                sameGenre += runCatching { api.page("/library/sections/$section/all", 0, LENGTH,
                    listOf("type" to "10", "sort" to "random", "artist.${parts[0]}" to parts[1])).metadata }.getOrDefault(emptyList())
            }
        }
        val others = interleave(similarArtists.shuffled(), sameGenre).toMutableList()
        if (others.size + sameArtist.size < LENGTH / 2 && section != null) {
            others += runCatching { api.page("/library/sections/$section/all", 0, LENGTH, listOf("type" to "10", "sort" to "random")).metadata }.getOrDefault(emptyList())
        }
        return assemble(seed, interleave(sameArtist, others))
    }

    private fun assemble(seed: PlexMetadata, similar: List<PlexMetadata>): List<PlexMetadata> {
        val seen = mutableSetOf(seed.ratingKey)
        return (listOf(seed) + similar.filter { it.kind == Kind.TRACK && seen.add(it.ratingKey) }).take(LENGTH)
    }

    private fun interleave(first: List<PlexMetadata>, others: List<PlexMetadata>): List<PlexMetadata> {
        val out = mutableListOf<PlexMetadata>()
        val a = first.iterator(); val b = others.iterator()
        while (a.hasNext() || b.hasNext()) {
            if (a.hasNext()) out += a.next()
            if (b.hasNext()) out += b.next()
            if (b.hasNext()) out += b.next()
        }
        return out
    }
}
