package net.jwalter.lotsofmedia.plex

import android.net.Uri
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** Requests against one Plex Media Server at one resolved address. */
data class PlexServerApi(val baseUrl: String, val token: String?, val serverID: String) {

    companion object {
        private val _unauthorized = MutableSharedFlow<String?>(extraBufferCapacity = 4)
        /** A server answered 401 with this token, so the app can check whether the sign-in expired. */
        val unauthorized = _unauthorized.asSharedFlow()
        fun reportUnauthorized(token: String?) { _unauthorized.tryEmit(token) }

        /** Parses a response body. An empty body is an empty container. */
        fun decodeContainer(text: String): PlexContainer =
            if (text.isBlank()) PlexContainer() else PlexContainer.from(parseObject(text) ?: throw PlexError.InvalidResponse)
    }

    /** A Jellyfin server: requests are answered through `JellyfinBridge`. */
    val isJellyfin: Boolean get() = serverID.startsWith(PlexServer.JELLYFIN_PREFIX)

    // MARK: URL building

    fun url(path: String, query: List<Pair<String, String>> = emptyList(), includeToken: Boolean = false): String {
        val parts = path.split("?", limit = 2)
        val base = baseUrl.trimEnd('/')
        val p = if (parts[0].startsWith("/")) parts[0] else "/" + parts[0]
        val items = mutableListOf<Pair<String, String>>()
        if (parts.size > 1) {
            parts[1].split("&").filter { it.isNotEmpty() }.forEach {
                val kv = it.split("=", limit = 2)
                items += Uri.decode(kv[0]) to Uri.decode(kv.getOrElse(1) { "" })
            }
        }
        items += query
        if (isJellyfin) {
            // Jellyfin takes its token as `ApiKey`, and has no use for Plex's client details.
            val signed = includeToken || items.any { it.first == "X-Plex-Token" }
            items.removeAll { it.first.startsWith("X-Plex-") }
            if (signed && token != null) items += "ApiKey" to token
        } else if (includeToken && token != null) items += "X-Plex-Token" to token
        val q = items.joinToString("&") { (k, v) -> Uri.encode(k) + "=" + Uri.encode(v) }
        return base + p + if (q.isEmpty()) "" else "?$q"
    }

    /** Resized artwork via the server's photo transcoder. */
    fun imageUrl(path: String?, width: Int, height: Int): String? {
        if (path.isNullOrEmpty()) return null
        if (isJellyfin) {
            if (path.startsWith("http")) return path
            return url(path, listOf("maxWidth" to "$width", "maxHeight" to "$height", "quality" to "90"), includeToken = true)
        }
        if (path.startsWith("http") && !path.startsWith(baseUrl)) {
            // Absolute artwork (plex.tv avatars, metadata agents) still goes through the transcoder.
        }
        return url("/photo/:/transcode", listOf(
            "width" to "$width", "height" to "$height", "minSize" to "1", "upscale" to "1", "url" to path,
        ), includeToken = true)
    }

    // MARK: Requests

    suspend fun data(
        path: String, query: List<Pair<String, String>> = emptyList(), method: String = "GET",
        headers: Map<String, String> = emptyMap(), timeoutSeconds: Long = 20,
    ): Http.Result {
        if (isJellyfin) return Http.Result(200, JellyfinBridge(this).respond(path, query, method, headers), okhttp3.Headers.headersOf())
        val r = Http.send(url(path, query), method, PlexClient.headers(token) + headers, timeoutSeconds = timeoutSeconds)
        if (r.code !in 200..299) {
            if (r.code == 401) _unauthorized.tryEmit(token)
            throw PlexError.Http(r.code, r.body)
        }
        return r
    }

    suspend fun container(path: String, query: List<Pair<String, String>> = emptyList(), method: String = "GET",
                          headers: Map<String, String> = emptyMap()): PlexContainer {
        val cacheable = method == "GET" && LibraryCache.isCacheable(path)
        val cacheKey = if (cacheable) LibraryCache.key(serverID, token, path, query) else null
        if (cacheKey != null && LibraryCache.isOffline) LibraryCache.read(cacheKey)?.let { return decodeContainer(it) }
        val text = try {
            data(path, query, method, headers).body
        } catch (e: Exception) {
            if (cacheKey != null && e !is PlexError) LibraryCache.read(cacheKey)?.let { return decodeContainer(it) }
            throw e
        }
        val decoded = decodeContainer(text)
        if (cacheKey != null && text.isNotEmpty()) LibraryCache.write(cacheKey, text)
        return decoded
    }

    suspend fun page(path: String, start: Int, size: Int, query: List<Pair<String, String>> = emptyList()): PlexContainer =
        container(path, query + listOf("X-Plex-Container-Start" to "$start", "X-Plex-Container-Size" to "$size"))

    // MARK: Library

    suspend fun sections(): List<PlexDirectory> = container("/library/sections").directories

    suspend fun homeHubs(): List<PlexHub> =
        container("/hubs", listOf("count" to "20", "includeLibraryPlaylists" to "1")).hubs

    suspend fun continueWatching(): List<PlexMetadata> {
        // Newer servers expose a combined Continue Watching hub; fall back to On Deck.
        runCatching { container("/hubs/continueWatching", listOf("count" to "20")).hubs.firstOrNull() }.getOrNull()
            ?.takeIf { it.metadata.isNotEmpty() }?.let { return it.metadata }
        return container("/library/onDeck").metadata
    }

    suspend fun sectionHubs(sectionKey: String): List<PlexHub> =
        container("/hubs/sections/$sectionKey", listOf("count" to "20")).hubs

    suspend fun metadata(ratingKey: String): PlexMetadata? = container("/library/metadata/$ratingKey", listOf(
        "includeExtras" to "0", "includeOnDeck" to "1", "includeMarkers" to "1", "includeChapters" to "1",
    )).metadata.firstOrNull()

    suspend fun children(ratingKey: String): List<PlexMetadata> = container("/library/metadata/$ratingKey/children").metadata

    suspend fun allLeaves(ratingKey: String): List<PlexMetadata> {
        val leaves = container("/library/metadata/$ratingKey/allLeaves").metadata
        return leaves.ifEmpty { leavesFromChildren(ratingKey) }
    }

    /** Up to `limit` episodes after `episode`: the rest of its season, then later seasons. */
    suspend fun episodesAfter(episode: PlexMetadata, limit: Int): List<PlexMetadata> {
        val found = mutableListOf<PlexMetadata>()
        episode.parentRatingKey?.let { season ->
            found += children(season).filter { it.isPlayableVideo && (it.index ?: 0) > (episode.index ?: 0) }.sortedBy { it.index ?: 0 }
        }
        val show = episode.grandparentRatingKey
        if (found.size >= limit || show == null) return found.take(limit)
        val later = children(show).filter { it.kind == Kind.SEASON && (it.index ?: 0) > (episode.parentIndex ?: 0) }.sortedBy { it.index ?: 0 }
        for (season in later) {
            if (found.size >= limit) break
            found += children(season.ratingKey).filter { it.isPlayableVideo }.sortedBy { it.index ?: 0 }
        }
        return found.take(limit)
    }

    /** Some servers return nothing from allLeaves; walk one level of albums or seasons instead. */
    suspend fun leavesFromChildren(ratingKey: String): List<PlexMetadata> {
        val found = mutableListOf<PlexMetadata>()
        for (child in children(ratingKey)) {
            if (child.kind == Kind.TRACK || child.isPlayableVideo) found += child
            else if (child.kind == Kind.ALBUM || child.kind == Kind.SEASON) {
                found += children(child.ratingKey).filter { it.kind == Kind.TRACK || it.isPlayableVideo }
            }
        }
        return found
    }

    suspend fun related(ratingKey: String): List<PlexHub> =
        runCatching { container("/library/metadata/$ratingKey/related").hubs }.getOrDefault(emptyList())

    /** Trailers, featurettes, deleted scenes and other extras that can be played. */
    suspend fun extras(ratingKey: String): List<PlexMetadata> =
        runCatching { container("/library/metadata/$ratingKey/extras").metadata.filter { it.isPlayableVideo } }.getOrDefault(emptyList())

    /** Everything a person (a cast member's `filter`, e.g. "actor=123") is in, newest first. */
    suspend fun titles(withFilter: String, sections: List<PlexDirectory>): List<PlexMetadata> {
        val eq = withFilter.indexOf('=')
        if (eq < 0) return emptyList()
        val name = withFilter.substring(0, eq)
        val value = withFilter.substring(eq + 1)
        val found = mutableListOf<PlexMetadata>()
        for (s in sections.filter { it.type == "movie" || it.type == "show" }) {
            found += runCatching {
                container("/library/sections/${s.key}/all", listOf(name to value, "sort" to "originallyAvailableAt:desc")).metadata
            }.getOrDefault(emptyList())
        }
        return found
    }

    suspend fun search(query: String): List<PlexHub> = container("/hubs/search", listOf(
        "query" to query, "limit" to "20", "includeCollections" to "1",
    )).hubs.filter { it.metadata.isNotEmpty() }

    /** Watch history, newest first; on your own server narrowed to the owner (account 1). */
    suspend fun history(ownServer: Boolean, start: Int = 0, size: Int = 60): List<PlexMetadata> {
        val q = mutableListOf("sort" to "viewedAt:desc")
        if (ownServer) q += "accountID" to "1"
        return page("/status/sessions/history/all", start, size, q).metadata
    }

    suspend fun playlists(): List<PlexMetadata> = container("/playlists").metadata

    suspend fun playlistItems(ratingKey: String): List<PlexMetadata> {
        val items = mutableListOf<PlexMetadata>()
        var start = 0
        while (true) {
            val page = page("/playlists/$ratingKey/items", start, 200)
            if (!page.hasCompleteMetadata) throw PlexError.InvalidResponse
            items += page.metadata
            val total = page.totalSize
            if (page.metadata.isEmpty() || (total != null && items.size >= total) || (total == null && page.metadata.size < 200)) break
            start += page.metadata.size
        }
        return items
    }

    suspend fun machineIdentifier(): String =
        container("/identity").machineIdentifier?.takeIf { it.isNotEmpty() } ?: throw PlexError.InvalidResponse

    suspend fun createPlaylist(title: String, type: String, items: List<PlexMetadata>): PlexMetadata {
        val machine = machineIdentifier()
        val keys = items.joinToString(",") { it.ratingKey }
        val uri = "server://$machine/com.plexapp.plugins.library/library/metadata/$keys"
        return container("/playlists", listOf("type" to type, "title" to title, "smart" to "0", "uri" to uri), "POST")
            .metadata.firstOrNull() ?: throw PlexError.InvalidResponse
    }

    suspend fun addToPlaylist(ratingKey: String, items: List<PlexMetadata>) {
        val machine = machineIdentifier()
        val keys = items.joinToString(",") { it.ratingKey }
        data("/playlists/$ratingKey/items", listOf("uri" to "server://$machine/com.plexapp.plugins.library/library/metadata/$keys"), "PUT")
    }

    /** One page of a library, sorted and filtered. */
    suspend fun sectionItems(sectionKey: String, start: Int, size: Int, sort: String, type: Int? = null,
                             filters: List<Pair<String, String>> = emptyList()): PlexContainer {
        val q = mutableListOf("sort" to sort, "includeCollections" to "1")
        if (type != null) q += "type" to "$type"
        q += filters
        return page("/library/sections/$sectionKey/all", start, size, q)
    }

    suspend fun genres(sectionKey: String): List<PlexDirectory> =
        runCatching { container("/library/sections/$sectionKey/genre").directories }.getOrDefault(emptyList())

    suspend fun collections(sectionKey: String): List<PlexMetadata> =
        runCatching { container("/library/sections/$sectionKey/collections").metadata }.getOrDefault(emptyList())

    // MARK: Play state

    suspend fun timeline(ratingKey: String, key: String?, state: String, timeMs: Long, durationMs: Long?, sessionID: String,
                         isTranscoding: Boolean = false) {
        val q = mutableListOf(
            "ratingKey" to ratingKey, "key" to (key ?: "/library/metadata/$ratingKey"), "state" to state,
            "time" to "$timeMs", "identifier" to "com.plexapp.plugins.library",
        )
        if (durationMs != null) q += "duration" to "$durationMs"
        if (isJellyfin) q += "playMethod" to if (isTranscoding) "Transcode" else "DirectPlay"
        data("/:/timeline", q, headers = mapOf("X-Plex-Session-Identifier" to sessionID), timeoutSeconds = 10)
    }

    suspend fun scrobble(ratingKey: String) {
        data("/:/scrobble", listOf("key" to ratingKey, "identifier" to "com.plexapp.plugins.library"))
    }

    suspend fun unscrobble(ratingKey: String) {
        data("/:/unscrobble", listOf("key" to ratingKey, "identifier" to "com.plexapp.plugins.library"))
    }

    /** Your rating, 0–10 (two per star); null clears it. */
    suspend fun rate(ratingKey: String, rating: Double?) {
        data("/:/rate", listOf("key" to ratingKey, "identifier" to "com.plexapp.plugins.library",
            "rating" to (rating?.let { if (it % 1.0 == 0.0) it.toInt().toString() else it.toString() } ?: "-1")), "PUT")
    }

    suspend fun removeFromContinueWatching(ratingKey: String) {
        data("/actions/removeFromContinueWatching", listOf("ratingKey" to ratingKey), "PUT")
    }

    /** Persist audio/subtitle choice on the server. 0 turns subtitles off. */
    suspend fun selectStreams(partID: Int, audioStreamID: Int?, subtitleStreamID: Int?) {
        val q = mutableListOf("allParts" to "1")
        audioStreamID?.let { q += "audioStreamID" to "$it" }
        subtitleStreamID?.let { q += "subtitleStreamID" to "$it" }
        data("/library/parts/$partID", q, "PUT")
    }

    suspend fun stopTranscode(sessionID: String) {
        runCatching { data("/video/:/transcode/universal/stop", listOf("session" to sessionID), timeoutSeconds = 5) }
    }

    suspend fun homeAndDeck(): Triple<List<PlexMetadata>?, List<PlexHub>, List<PlexMetadata>> = coroutineScope {
        val cw = async { runCatching { continueWatching() }.getOrNull() }
        val hubs = async { homeHubs() }
        val deck = async { runCatching { container("/library/onDeck").metadata }.getOrDefault(emptyList()) }
        Triple(cw.await(), hubs.await(), deck.await())
    }
}
