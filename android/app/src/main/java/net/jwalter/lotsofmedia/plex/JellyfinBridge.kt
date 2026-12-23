package net.jwalter.lotsofmedia.plex

import android.net.Uri
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import net.jwalter.lotsofmedia.playback.StreamingQuality
import java.time.OffsetDateTime
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private typealias J = JsonObject
private typealias Out = MutableMap<String, Any?>

/** Builds JSON from maps, lists, primitives and JsonElements (nulls are left out). */
fun toJson(v: Any?): JsonElement = when (v) {
    null -> JsonNull
    is JsonElement -> v
    is String -> JsonPrimitive(v)
    is Number -> JsonPrimitive(v)
    is Boolean -> JsonPrimitive(v)
    is Map<*, *> -> JsonObject(v.entries.filter { it.value != null && it.value !is JsonNull }.associate { it.key.toString() to toJson(it.value) })
    is Iterable<*> -> JsonArray(v.map { toJson(it) })
    else -> JsonPrimitive(v.toString())
}

/**
 * Jellyfin servers, seen through the same requests the rest of the app makes to Plex.
 *
 * Every library request (`/library/sections/…/all`, `/hubs`, `/:/timeline`…) is answered from
 * Jellyfin's API and returned as the JSON a Plex server would send, so browsing, playback,
 * downloads and the offline cache work unchanged. Keys and artwork paths in those answers are
 * Jellyfin paths (`/Videos/{id}/stream`, `/Items/{id}/Images/Primary`), which
 * `PlexServerApi.url` signs with the Jellyfin token.
 */
class JellyfinBridge(private val api: PlexServerApi) {
    private val token = api.token
    private val serverID = api.serverID
    private val userID: String = ServerDirectory.server(api.serverID)?.jellyfinUserID ?: ""

    companion object {
        const val ID_PREFIX = PlexServer.JELLYFIN_PREFIX

        const val LIST_FIELDS = "Overview,Genres,DateCreated,ChildCount,RecursiveItemCount,ProductionYear,PremiereDate,OfficialRating," +
            "CommunityRating,CriticRating,SortName,ParentId,MediaSources,MediaStreams,Studios,ProviderIds"
        const val DETAIL_FIELDS = "$LIST_FIELDS,People,Chapters,Taglines,Trickplay"

        private val libraryCache = ConcurrentHashMap<String, List<Library>>()
        private val selections = ConcurrentHashMap<Int, Pair<Int?, Int?>>()
        private val reportLocks = ConcurrentHashMap<String, Mutex>()
        private val started = ConcurrentHashMap.newKeySet<String>()
        private val stopped = java.util.Collections.synchronizedList(mutableListOf<String>())

        /** Stream IDs carry bit 30 as a tag and the stream's index in their low 20 bits. */
        fun streamIndex(id: Int): Int = if (id >= (1 shl 30)) id and 0xfffff else id % 1000

        fun setStreamSelection(partID: Int, audio: Int?, subtitle: Int?) {
            val s = selections[partID] ?: (null to null)
            selections[partID] = (audio?.let { streamIndex(it) } ?: s.first) to (subtitle?.let { if (it == 0) -1 else streamIndex(it) } ?: s.second)
        }

        /** The audio and subtitle stream indexes chosen for a file (`-1` subtitle: off). */
        fun selection(partID: Int): Pair<Int?, Int?> = selections[partID] ?: (null to null)

        /** Stable number for a Jellyfin ID (a media source's), so file IDs stay the same across requests. */
        fun number(id: String): Int {
            var hash = 1469598103934665603uL
            for (b in id.toByteArray()) hash = (hash xor b.toUByte().toULong()) * 1099511628211uL
            return (hash % 2_000_000uL).toInt() + 1
        }

        /** Item IDs from a Plex playlist URI (`server://…/library/metadata/a,b,c`). */
        fun itemIDs(uri: String?): List<String> {
            val i = uri?.indexOf("/library/metadata/") ?: return emptyList()
            if (i < 0) return emptyList()
            return uri.substring(i + "/library/metadata/".length).split(",").filter { it.isNotEmpty() }
        }

        private fun ms(ticks: JsonElement?): Long? = (ticks as? JsonPrimitive)?.content?.toDoubleOrNull()?.let { (it / 10_000).toLong() }

        private fun epoch(iso: String?): Long? = iso?.let { runCatching { OffsetDateTime.parse(it).toEpochSecond() }.getOrNull()
            ?: runCatching { OffsetDateTime.parse(it + "Z").toEpochSecond() }.getOrNull() }

        private fun plexType(jf: String?, extra: String?) = when (jf) {
            "Movie", "Video", "MusicVideo" -> "movie"
            "Series" -> "show"
            "Season" -> "season"
            "Episode" -> "episode"
            "MusicArtist" -> "artist"
            "MusicAlbum" -> "album"
            "Audio" -> "track"
            "Photo" -> "photo"
            "PhotoAlbum", "Folder", "CollectionFolder" -> "photoalbum"
            "BoxSet" -> "collection"
            "Playlist" -> "playlist"
            "Trailer", "Clip" -> "clip"
            else -> if (extra != null) "clip" else "movie"
        }

        private fun extraSubtype(extra: String?) = when (extra) {
            null -> null
            "Trailer" -> "trailer"
            "BehindTheScenes" -> "behindTheScenes"
            "DeletedScene" -> "deletedScene"
            "Featurette" -> "featurette"
            "Interview" -> "interview"
            "Scene", "Sample" -> "sceneOrSample"
            "Short" -> "short"
            else -> "featurette"
        }

        /** Jellyfin's codec names in the spelling the playback rules use. */
        private fun codec(c: String?): String? = when (val l = c?.lowercase()) {
            null -> null
            "subrip" -> "srt"
            "pgssub" -> "pgs"
            "dvd_subtitle", "dvdsub" -> "vobsub"
            "h265" -> "hevc"
            "dts" -> "dca"
            else -> l
        }

        /** Plex's `type` numbers (1 movie, 2 show, 4 episode, 8 artist, 9 album, 10 track, 18 collection). */
        private fun itemTypes(plexType: String?, collectionType: String?) = when (plexType) {
            "1" -> "Movie"; "2" -> "Series"; "3" -> "Season"; "4" -> "Episode"; "8" -> "MusicArtist"
            "9" -> "MusicAlbum"; "10" -> "Audio"; "13" -> "Photo"; "18" -> "BoxSet"
            else -> when (collectionType) {
                "tvshows" -> "Series"; "music" -> "MusicArtist"; "photos" -> "Photo,PhotoAlbum"
                "homevideos" -> "Video"; "musicvideos" -> "MusicVideo"; "movies" -> "Movie"
                else -> "Movie,Series,Video"
            }
        }

        private fun sort(plexSort: String?): List<Pair<String, String>> {
            val parts = (plexSort ?: "titleSort").split(":")
            val descending = parts.size > 1 && parts[1] == "desc"
            val field = when (parts[0]) {
                "addedAt" -> "DateCreated,SortName"
                "originallyAvailableAt", "year" -> "PremiereDate,ProductionYear,SortName"
                "rating" -> "CriticRating,SortName"
                "audienceRating" -> "CommunityRating,SortName"
                "lastViewedAt", "viewedAt" -> "DatePlayed,SortName"
                "viewCount" -> "PlayCount,SortName"
                "duration" -> "Runtime,SortName"
                "random" -> "Random"
                else -> "SortName"
            }
            return listOf("SortBy" to field, "SortOrder" to if (descending) "Descending" else "Ascending")
        }

        /** HLS from Jellyfin's transcoder: the chosen version, audio track and (burned-in) subtitle, at the requested quality. */
        fun transcodeUrl(api: PlexServerApi, item: PlexMetadata, quality: StreamingQuality, sessionID: String,
                         music: Boolean, musicBitrate: Int, burnSubtitleID: Int?): String {
            val part = item.primaryPart
            val sourceID = part?.key?.let { Uri.parse("http://x$it").getQueryParameter("mediaSourceId") } ?: item.ratingKey
            val q = mutableListOf("MediaSourceId" to sourceID, "PlaySessionId" to sessionID, "DeviceId" to PlexClient.identifier)
            if (music) {
                val kbps = if (musicBitrate > 0) musicBitrate else 320
                q += listOf("AudioCodec" to "aac", "SegmentContainer" to "ts", "AudioBitrate" to "${kbps * 1000}", "MaxStreamingBitrate" to "${kbps * 1000}")
                return api.url("/Audio/${item.ratingKey}/master.m3u8", q, includeToken = true)
            }
            q += listOf("VideoCodec" to "h264,hevc", "AudioCodec" to "aac,ac3,eac3", "SegmentContainer" to "ts",
                "TranscodingMaxAudioChannels" to "6", "BreakOnNonKeyFrames" to "false")
            part?.selectedAudio?.let { q += "AudioStreamIndex" to "${streamIndex(it.id)}" }
            burnSubtitleID?.let { q += listOf("SubtitleStreamIndex" to "${streamIndex(it)}", "SubtitleMethod" to "Encode") }
            val bitrate = quality.bitrate
            if (bitrate != null) {
                val size = quality.resolution.split("x").mapNotNull { it.toIntOrNull() }
                q += listOf("MaxStreamingBitrate" to "${bitrate * 1000}", "VideoBitrate" to "${bitrate * 1000}")
                if (size.size == 2) q += listOf("MaxWidth" to "${size[0]}", "MaxHeight" to "${size[1]}")
            } else q += "MaxStreamingBitrate" to "200000000"
            quality.lowVideoAudioBitrate?.let { a ->
                q.removeAll { it.first in setOf("AudioCodec", "TranscodingMaxAudioChannels") }
                q += listOf("AudioCodec" to "aac", "AudioBitrate" to "${a * 1000}", "TranscodingMaxAudioChannels" to "2")
            }
            return api.url("/Videos/${item.ratingKey}/master.m3u8", q, includeToken = true)
        }
    }

    // MARK: Requests

    fun url(path: String, query: List<Pair<String, String>> = emptyList()): String {
        val parts = path.split("?", limit = 2)
        val p = if (parts[0].startsWith("/")) parts[0] else "/" + parts[0]
        val items = mutableListOf<Pair<String, String>>()
        if (parts.size > 1) parts[1].split("&").filter { it.isNotEmpty() }.forEach {
            val kv = it.split("=", limit = 2); items += Uri.decode(kv[0]) to Uri.decode(kv.getOrElse(1) { "" })
        }
        items += query
        val q = items.joinToString("&") { (k, v) -> Uri.encode(k) + "=" + Uri.encode(v) }
        return api.baseUrl.trimEnd('/') + p + if (q.isEmpty()) "" else "?$q"
    }

    suspend fun raw(path: String, query: List<Pair<String, String>> = emptyList(), method: String = "GET", body: Any? = null,
                    timeout: Long = 20): String {
        val r = Http.send(url(path, query), method, JellyfinHeaders.headers(token), body?.let { toJson(it).toString() }, timeoutSeconds = timeout)
        if (r.code !in 200..299) {
            if (r.code == 401) PlexServerApi.reportUnauthorized(token)
            throw PlexError.Http(r.code, r.body)
        }
        return r.body
    }

    suspend fun call(path: String, query: List<Pair<String, String>> = emptyList(), method: String = "GET", body: Any? = null,
                     timeout: Long = 20): JsonElement? {
        val text = raw(path, query, method, body, timeout)
        return if (text.isBlank()) null else parseElement(text)
    }

    /** Jellyfin 10.9 moved per-user routes (`/Users/{id}/Items/…`) to `?userId=` forms; servers before it only have the old ones. */
    private suspend fun <T> compat(attempt: suspend (modern: Boolean) -> T): T = try { attempt(true) } catch (e: PlexError.Http) {
        if (e.code == 404) attempt(false) else throw e
    }

    private suspend fun item(id: String, fields: String = DETAIL_FIELDS): J = compat { modern ->
        if (modern) obj("/Items/$id", listOf("userId" to userID, "Fields" to fields)) else obj("/Users/$userID/Items/$id", listOf("Fields" to fields))
    }

    private suspend fun obj(path: String, query: List<Pair<String, String>> = emptyList()): J = call(path, query) as? J ?: J(emptyMap())

    private suspend fun items(path: String, query: List<Pair<String, String>> = emptyList()): Pair<List<J>, Int?> {
        val result = call(path, query)
        if (result is JsonArray) { val l = result.mapNotNull { it as? J }; return l to if (path.startsWith("/Playlists/")) null else l.size }
        val o = result as? J ?: throw PlexError.InvalidResponse
        val list = (o["Items"] as? JsonArray)?.mapNotNull { it as? J } ?: throw PlexError.InvalidResponse
        return list to o.int("TotalRecordCount")
    }

    // MARK: Routing

    /** Answers one Plex-style request with Plex-style JSON (or the raw body, for files). */
    suspend fun respond(fullPath: String, extra: List<Pair<String, String>>, method: String, headers: Map<String, String>): String {
        val split = fullPath.split("?", limit = 2)
        val path = split[0]
        val query = mutableListOf<Pair<String, String>>()
        if (split.size > 1) split[1].split("&").filter { it.isNotEmpty() }.forEach {
            val kv = it.split("=", limit = 2); query += Uri.decode(kv[0]) to Uri.decode(kv.getOrElse(1) { "" })
        }
        query += extra
        val q = { name: String -> query.firstOrNull { it.first == name }?.second }
        val seg = path.split("/").filter { it.isNotEmpty() }
        fun match(pattern: String): List<String>? {
            val want = pattern.split("/")
            if (want.size != seg.size) return null
            val captured = mutableListOf<String>()
            for ((w, s) in want.zip(seg)) { if (w == "*") captured += s else if (w != s) return null }
            return captured
        }
        val get = method == "GET"

        // Jellyfin's own paths (stream keys, subtitle files, artwork) pass straight through.
        if (seg.firstOrNull() in setOf("Videos", "Audio", "Items", "Users", "Shows", "System")) {
            return raw(path, query.filter { !it.first.startsWith("X-Plex") }, method)
        }
        var c: List<String>? = null
        return when {
            match("identity") != null -> {
                val info = obj("/System/Info/Public")
                container(mapOf("machineIdentifier" to ID_PREFIX + (info.str("Id") ?: ""), "friendlyName" to (info.str("ServerName") ?: "Jellyfin"),
                    "version" to (info.str("Version") ?: "")))
            }
            get && match("library/sections") != null -> container(mapOf("Directory" to libraries().map { it.directory }))
            get && match("library/sections/*/all").also { c = it } != null -> libraryItems(c!![0], q)
            get && match("library/sections/*/collections") != null -> {
                val (list, total) = items("/Items", common() + listOf("IncludeItemTypes" to "BoxSet", "Recursive" to "true", "SortBy" to "SortName") + paging(q))
                metadataContainer(list, total)
            }
            get && match("library/sections/*/folder").also { c = it } != null -> {
                val (list, total) = items("/Items", common() + listOf("ParentId" to c!![0], "SortBy" to "IsFolder,SortName") + paging(q))
                metadataContainer(list, total)
            }
            get && match("library/sections/*/genre").also { c = it } != null -> {
                val (list, _) = items("/Genres", listOf("ParentId" to c!![0], "userId" to userID, "SortBy" to "SortName"))
                container(mapOf("Directory" to list.map { mapOf("key" to (it.str("Id") ?: ""), "title" to (it.str("Name") ?: "")) }))
            }
            get && match("library/sections/*/decade").also { c = it } != null -> {
                val filters = obj("/Items/Filters", listOf("ParentId" to c!![0], "userId" to userID))
                val years = (filters["Years"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content?.toIntOrNull() }.orEmpty()
                val decades = years.map { it / 10 * 10 }.distinct().sortedDescending()
                container(mapOf("Directory" to decades.map { mapOf("key" to "$it", "title" to "${it}s") }))
            }
            get && match("library/sections/*/firstCharacter") != null -> container(mapOf("Directory" to emptyList<Any>()))
            match("library/sections/*") != null || match("library/sections/*/*") != null -> container(emptyMap())

            get && match("hubs") != null -> container(mapOf("Hub" to homeHubs()))
            get && match("hubs/continueWatching") != null ->
                container(mapOf("Hub" to listOf(hub("home.continue", "Continue Watching", resumeItems(null), "mixed"))))
            get && match("library/onDeck") != null -> metadataContainer(nextUp(null))
            get && match("hubs/sections/*").also { c = it } != null -> container(mapOf("Hub" to sectionHubs(c!![0])))
            get && match("hubs/search") != null -> container(mapOf("Hub" to search(q("query") ?: "", q("limit")?.toIntOrNull() ?: 20)))

            get && match("library/metadata/*").also { c = it } != null -> metadata(c!![0])
            get && (match("library/metadata/*/children") ?: match("library/collections/*/children")).also { c = it } != null ->
                metadataContainer(children(c!![0]))
            get && match("library/metadata/*/allLeaves").also { c = it } != null -> metadataContainer(leaves(c!![0]))
            get && match("library/metadata/*/related").also { c = it } != null -> {
                val similar = items("/Items/${c!![0]}/Similar", listOf("userId" to userID, "Limit" to "20", "Fields" to LIST_FIELDS)).first
                container(mapOf("Hub" to if (similar.isEmpty()) emptyList() else listOf(hub("related.similar", "More Like This", similar, "mixed"))))
            }
            get && match("library/metadata/*/similar").also { c = it } != null ->
                metadataContainer(items("/Items/${c!![0]}/Similar", listOf("userId" to userID, "Limit" to "30", "Fields" to LIST_FIELDS)).first)
            get && match("library/metadata/*/extras").also { c = it } != null -> metadataContainer(extras(c!![0]))
            get && match("library/metadata/*/nearest") != null -> container(emptyMap())
            get && match("library/metadata/*/subtitles").also { c = it } != null -> searchSubtitles(c!![0], q("language") ?: "en")
            method == "PUT" && match("library/metadata/*/subtitles").also { c = it } != null -> {
                val key = q("key") ?: throw PlexError.InvalidResponse
                call("/Items/${c!![0]}/RemoteSearch/Subtitles/$key", method = "POST", timeout = 30)
                container(emptyMap())
            }

            method == "PUT" && match("library/parts/*").also { c = it } != null -> {
                setStreamSelection(c!![0].toIntOrNull() ?: 0, q("audioStreamID")?.toIntOrNull(), q("subtitleStreamID")?.toIntOrNull())
                container(emptyMap())
            }
            match("jellyfin/lyrics/*").also { c = it } != null -> lyrics(c!![0])

            get && match("playlists") != null -> {
                val (list, total) = items("/Items", listOf("userId" to userID, "IncludeItemTypes" to "Playlist", "Recursive" to "true",
                    "SortBy" to "SortName", "Fields" to "$LIST_FIELDS,ChildCount"))
                metadataContainer(list, total)
            }
            method == "POST" && match("playlists") != null -> {
                val made = call("/Playlists", method = "POST", body = mapOf("Name" to (q("title") ?: "Playlist"), "Ids" to itemIDs(q("uri")),
                    "UserId" to userID, "MediaType" to if (q("type") == "audio") "Audio" else "Video")) as? J
                val newID = made?.str("Id") ?: throw PlexError.InvalidResponse
                container(mapOf("Metadata" to listOf(mapOf("ratingKey" to newID, "key" to "/playlists/$newID/items", "type" to "playlist",
                    "title" to (q("title") ?: "Playlist"), "playlistType" to (q("type") ?: "video")))))
            }
            get && match("playlists/*").also { c = it } != null -> metadataContainer(listOf(item(c!![0])))
            method == "DELETE" && match("playlists/*").also { c = it } != null -> { call("/Items/${c!![0]}", method = "DELETE"); container(emptyMap()) }
            method == "PUT" && match("playlists/*") != null -> throw PlexError.Unsupported("Change the playlist name in Jellyfin.")
            get && match("playlists/*/items").also { c = it } != null -> {
                val (list, total) = items("/Playlists/${c!![0]}/Items", listOf("userId" to userID, "Fields" to LIST_FIELDS) + paging(q))
                metadataContainer(list, total)
            }
            method == "PUT" && match("playlists/*/items").also { c = it } != null -> {
                call("/Playlists/${c!![0]}/Items", listOf("ids" to itemIDs(q("uri")).joinToString(","), "userId" to userID), "POST")
                container(emptyMap())
            }
            method == "DELETE" && match("playlists/*/items/*").also { c = it } != null -> {
                call("/Playlists/${c!![0]}/Items", listOf("entryIds" to c!![1]), "DELETE"); container(emptyMap())
            }
            method == "PUT" && match("playlists/*/items/*/move").also { c = it } != null -> {
                movePlaylistEntry(c!![0], c!![1], q("after")); container(emptyMap())
            }

            match(":/timeline") != null -> { reportTimeline(q, headers["X-Plex-Session-Identifier"] ?: UUID.randomUUID().toString()); container(emptyMap()) }
            match(":/progress") != null -> {
                reportStopped(q("key") ?: throw PlexError.InvalidResponse, q("time")?.toLongOrNull() ?: 0, UUID.randomUUID().toString())
                container(emptyMap())
            }
            match(":/scrobble") != null -> { setPlayed(q("key") ?: throw PlexError.InvalidResponse, true); container(emptyMap()) }
            match(":/unscrobble") != null -> { setPlayed(q("key") ?: throw PlexError.InvalidResponse, false); container(emptyMap()) }
            match(":/rate") != null -> {
                val id = q("key") ?: throw PlexError.InvalidResponse
                val rating = q("rating")?.toDoubleOrNull() ?: -1.0
                val likes = if (rating < 0) emptyList() else listOf("likes" to if (rating >= 6) "true" else "false")
                val m = if (rating < 0) "DELETE" else "POST"
                compat { modern ->
                    if (modern) call("/UserItems/$id/Rating", likes + ("userId" to userID), m) else call("/Users/$userID/Items/$id/Rating", likes, m)
                }
                container(emptyMap())
            }
            match("actions/removeFromContinueWatching") != null -> {
                reportStopped(q("ratingKey") ?: throw PlexError.InvalidResponse, 0, UUID.randomUUID().toString()); container(emptyMap())
            }
            match("video/:/transcode/universal/stop") != null -> {
                runCatching { call("/Videos/ActiveEncodings", listOfNotNull("deviceId" to PlexClient.identifier, q("session")?.let { "playSessionId" to it }), "DELETE", timeout = 5) }
                container(emptyMap())
            }
            get && match("status/sessions/history/all") != null -> {
                val (list, total) = items("/Items", listOf("userId" to userID, "Recursive" to "true", "IsPlayed" to "true",
                    "IncludeItemTypes" to "Movie,Episode", "SortBy" to "DatePlayed", "SortOrder" to "Descending", "Fields" to LIST_FIELDS) + paging(q))
                metadataContainer(list, total, viewedAt = true)
            }
            get && (match("library/all") != null || match("transcode/sessions") != null) -> container(emptyMap())
            // Plex-only features (Live TV, the download queue, players on the network…).
            else -> throw PlexError.Http(501, "Not available on Jellyfin servers.")
        }
    }

    // MARK: Libraries

    data class Library(val id: String, val name: String, val collectionType: String?, val imageTag: String?) {
        /** The Plex section type the app's screens expect. */
        val plexType get() = when (collectionType) { "tvshows" -> "show"; "music" -> "artist"; "photos" -> "photo"; else -> "movie" }
        val directory: Map<String, Any?> get() = mapOf(
            "key" to id, "title" to name, "type" to plexType, "uuid" to id,
            "thumb" to imageTag?.let { "/Items/$id/Images/Primary" },
            // Home videos, marked the way Plex marks an Other Videos library.
            "agent" to if (collectionType == "homevideos") "com.plexapp.agents.none" else null,
        )
    }

    /** Libraries the app can show (not playlists, Live TV or channels), remembered per server. */
    suspend fun libraries(): List<Library> {
        val (list, _) = items("/UserViews", listOf("userId" to userID))
        val libs = list.mapNotNull { v ->
            val type = v.str("CollectionType")
            if (type in setOf("playlists", "livetv", "channels", "folders", "books")) null
            else Library(v.str("Id") ?: "", v.str("Name") ?: "Library", type, v.obj("ImageTags")?.str("Primary"))
        }
        libraryCache[serverID] = libs
        return libs
    }

    private suspend fun library(id: String): Library? =
        libraryCache[serverID]?.firstOrNull { it.id == id } ?: runCatching { libraries().firstOrNull { it.id == id } }.getOrNull()

    private suspend fun libraryItems(sectionID: String, q: (String) -> String?): String {
        val lib = library(sectionID)
        val types = itemTypes(q("type"), lib?.collectionType)
        val query = (common() + paging(q) + sort(q("sort"))).toMutableList()
        q("title")?.trim()?.takeIf { it.isNotEmpty() }?.let { query += "SearchTerm" to it }
        q("genre")?.let { query += "GenreIds" to it }
        // A cast or crew member's titles (their page).
        (q("actor") ?: q("director") ?: q("writer"))?.let { query += "PersonIds" to it }
        q("decade")?.toIntOrNull()?.let { d -> query += "Years" to (d until d + 10).joinToString(",") }
        if (q("unwatched") == "1") query += "IsPlayed" to "false"
        if (q("resolution") == "4k") query += "Is4K" to "true"
        // Artists come from their own endpoint (folders of albums aren't items in a music library).
        if (types == "MusicArtist") {
            val (list, total) = items("/Artists/AlbumArtists", query + ("ParentId" to sectionID))
            return metadataContainer(list, total)
        }
        val photos = lib?.collectionType == "photos" && q("type") == null
        query += "ParentId" to sectionID
        if (!photos) query += "IncludeItemTypes" to types
        query += "Recursive" to if (photos) "false" else "true"
        val (list, total) = items("/Items", query)
        return metadataContainer(list, total)
    }

    // MARK: Hubs

    private suspend fun homeHubs(): List<Out> = coroutineScope {
        val hubs = mutableListOf<Out>()
        val resume = runCatching { resumeItems(null) }.getOrDefault(emptyList())
        if (resume.isNotEmpty()) hubs += hub("home.continue", "Continue Watching", resume, "mixed")
        val next = runCatching { nextUp(null) }.getOrDefault(emptyList())
        if (next.isNotEmpty()) hubs += hub("home.ondeck", "Next Up", next, "episode", "/library/onDeck")
        // Each library's Recently Added, asked for all at once (kept in library order).
        val libs = libraries().filter { it.collectionType in setOf("movies", "tvshows", "music", "homevideos", null) }
        val latest = libs.map { lib -> async { lib to runCatching { latest(lib.id) }.getOrDefault(emptyList()) } }.awaitAll()
        for ((lib, list) in latest) {
            if (list.isEmpty()) continue
            val type = if (lib.collectionType == "music") "album" else lib.plexType
            hubs += hub("home.recentlyadded.${lib.id}", "Recently Added in ${lib.name}", list, type,
                "/library/sections/${lib.id}/all?sort=addedAt:desc" + if (lib.collectionType == "music") "&type=9" else "")
        }
        hubs
    }

    private suspend fun sectionHubs(id: String): List<Out> {
        val lib = library(id)
        val hubs = mutableListOf<Out>()
        val resume = runCatching { resumeItems(id) }.getOrDefault(emptyList())
        if (resume.isNotEmpty()) hubs += hub("section.continue", "Continue Watching", resume, "mixed")
        if (lib?.collectionType == "tvshows") {
            val next = runCatching { nextUp(id) }.getOrDefault(emptyList())
            if (next.isNotEmpty()) hubs += hub("section.ondeck", "Next Up", next, "episode")
        }
        val music = lib?.collectionType == "music"
        val latest = runCatching { latest(id) }.getOrDefault(emptyList())
        if (latest.isNotEmpty()) hubs += hub("section.recentlyadded", "Recently Added", latest, lib?.plexType ?: "movie",
            "/library/sections/$id/all?sort=addedAt:desc" + if (music) "&type=9" else "")
        val types = itemTypes(if (music) "9" else null, lib?.collectionType)
        val top = runCatching { items("/Items", listOf("userId" to userID, "ParentId" to id, "Recursive" to "true", "IncludeItemTypes" to types,
            "SortBy" to "CommunityRating,SortName", "SortOrder" to "Descending", "Limit" to "20", "Fields" to LIST_FIELDS)).first }.getOrDefault(emptyList())
        if (top.isNotEmpty()) hubs += hub("section.toprated", "Top Rated", top, lib?.plexType ?: "movie")
        if (music) {
            val played = runCatching { items("/Items", listOf("userId" to userID, "ParentId" to id, "Recursive" to "true", "IncludeItemTypes" to "Audio",
                "SortBy" to "DatePlayed", "SortOrder" to "Descending", "IsPlayed" to "true", "Limit" to "20", "Fields" to LIST_FIELDS)).first }.getOrDefault(emptyList())
            if (played.isNotEmpty()) hubs += hub("music.recentlyplayed", "Recently Played", played, "track")
        }
        return hubs
    }

    private suspend fun resumeItems(parent: String?): List<J> {
        val query = listOfNotNull("Limit" to "20", "MediaTypes" to "Video", "Fields" to LIST_FIELDS, parent?.let { "ParentId" to it })
        return compat { modern ->
            if (modern) items("/UserItems/Resume", query + ("userId" to userID)).first else items("/Users/$userID/Items/Resume", query).first
        }
    }

    private suspend fun nextUp(parent: String?): List<J> =
        items("/Shows/NextUp", listOfNotNull("userId" to userID, "Limit" to "20", "Fields" to LIST_FIELDS, parent?.let { "ParentId" to it })).first

    private suspend fun latest(parent: String): List<J> {
        val query = listOf("ParentId" to parent, "Limit" to "20", "Fields" to LIST_FIELDS)
        return compat { modern ->
            if (modern) items("/Items/Latest", query + ("userId" to userID)).first else items("/Users/$userID/Items/Latest", query).first
        }
    }

    private fun hub(id: String, title: String, list: List<J>, type: String, key: String? = null): Out {
        val h: Out = mutableMapOf("hubIdentifier" to id, "title" to title, "type" to type, "size" to list.size, "Metadata" to list.map(::map))
        if (key != null) { h["key"] = key; h["more"] = list.size >= 20 }
        return h
    }

    private suspend fun search(term: String, limit: Int): List<Out> {
        if (term.isEmpty()) return emptyList()
        val (list, _) = items("/Items", listOf("userId" to userID, "searchTerm" to term, "Recursive" to "true", "Limit" to "${limit * 4}",
            "Fields" to LIST_FIELDS, "IncludeItemTypes" to "Movie,Series,Episode,MusicArtist,MusicAlbum,Audio,BoxSet,Playlist,Video"))
        val groups = listOf(
            Triple("Movie", "movie", "Movies"), Triple("Video", "movie", "Videos"), Triple("Series", "show", "Shows"),
            Triple("Episode", "episode", "Episodes"), Triple("MusicArtist", "artist", "Artists"), Triple("MusicAlbum", "album", "Albums"),
            Triple("Audio", "track", "Tracks"), Triple("BoxSet", "collection", "Collections"), Triple("Playlist", "playlist", "Playlists"),
        )
        return groups.mapNotNull { (jf, plex, title) ->
            val found = list.filter { it.str("Type") == jf }.take(limit)
            // Home videos get their own hub id, so holiday picks can leave them out.
            if (found.isEmpty()) null else hub(if (jf == "Video") "search.video" else "search.$plex", title, found, plex)
        }
    }

    // MARK: Items

    private suspend fun metadata(ids: String): String {
        if (ids.contains(",")) {
            val (found, _) = items("/Items", listOf("userId" to userID, "Ids" to ids, "Fields" to DETAIL_FIELDS))
            return metadataContainer(found)
        }
        val detail = item(ids)
        val mapped = map(detail)
        // Intro and credits (Jellyfin 10.10's media segments; older servers just have none).
        if (detail.str("Type") in setOf("Episode", "Movie", "Video")) {
            val markers = segments(ids)
            if (markers.isNotEmpty()) mapped["Marker"] = markers
        }
        return container(mapOf("Metadata" to listOf(mapped)))
    }

    private suspend fun segments(itemID: String): List<Out> {
        val o = runCatching { obj("/MediaSegments/$itemID", listOf("includeSegmentTypes" to "Intro", "includeSegmentTypes" to "Outro")) }.getOrNull()
            ?: return emptyList()
        val list = o.objects("Items")
        val lastOutro = list.filter { it.str("Type") == "Outro" }.mapNotNull { it.dbl("StartTicks") }.maxOrNull()
        return list.mapNotNull { s ->
            val type = s.str("Type") ?: return@mapNotNull null
            val start = s.dbl("StartTicks") ?: return@mapNotNull null
            val end = s.dbl("EndTicks") ?: return@mapNotNull null
            val m: Out = mutableMapOf("type" to if (type == "Intro") "intro" else "credits",
                "startTimeOffset" to (start / 10_000).toLong(), "endTimeOffset" to (end / 10_000).toLong())
            if (type == "Outro" && start == lastOutro) m["final"] = true
            m
        }
    }

    private suspend fun children(id: String): List<J> {
        val parent = item(id, "ParentId")
        val base = listOf("userId" to userID, "Fields" to LIST_FIELDS)
        return when (parent.str("Type")) {
            "Series" -> items("/Shows/$id/Seasons", base).first
            "Season" -> items("/Shows/${parent.str("SeriesId") ?: parent.str("ParentId") ?: ""}/Episodes", base + ("seasonId" to id)).first
            "MusicArtist" -> items("/Items", base + listOf("AlbumArtistIds" to id, "IncludeItemTypes" to "MusicAlbum", "Recursive" to "true",
                "SortBy" to "ProductionYear,SortName", "SortOrder" to "Descending")).first
            "MusicAlbum" -> items("/Items", base + listOf("ParentId" to id, "SortBy" to "ParentIndexNumber,IndexNumber,SortName")).first
            "Playlist" -> items("/Playlists/$id/Items", base).first
            else -> items("/Items", base + listOf("ParentId" to id, "SortBy" to "SortName")).first
        }
    }

    private suspend fun leaves(id: String): List<J> {
        val parent = item(id, "ParentId")
        val base = listOf("userId" to userID, "Fields" to LIST_FIELDS)
        return when (parent.str("Type")) {
            "Series" -> items("/Shows/$id/Episodes", base).first
            "MusicArtist" -> items("/Items", base + listOf("ArtistIds" to id, "IncludeItemTypes" to "Audio", "Recursive" to "true",
                "SortBy" to "Album,ParentIndexNumber,IndexNumber,SortName")).first
            "Season", "MusicAlbum", "Playlist" -> children(id)
            else -> items("/Items", base + listOf("ParentId" to id, "Recursive" to "true", "IsFolder" to "false", "SortBy" to "SortName")).first
        }
    }

    private suspend fun extras(id: String): List<J> = coroutineScope {
        val base = listOf("userId" to userID)
        val special = async { runCatching { items("/Items/$id/SpecialFeatures", base).first }.getOrDefault(emptyList()) }
        val trailers = async { runCatching { items("/Items/$id/LocalTrailers", base).first }.getOrDefault(emptyList()) }
        val all = trailers.await().map { J(it + ("ExtraType" to JsonPrimitive("Trailer"))) } + special.await()
        all.map { J(it + ("Type" to JsonPrimitive("Clip"))) }
    }

    private suspend fun setPlayed(id: String, played: Boolean) {
        val m = if (played) "POST" else "DELETE"
        compat { modern -> if (modern) call("/UserPlayedItems/$id", listOf("userId" to userID), m) else call("/Users/$userID/PlayedItems/$id", method = m) }
    }

    suspend fun movePlaylistEntry(playlistID: String, entry: String, after: String?) {
        val ids = items("/Playlists/$playlistID/Items", listOf("userId" to userID)).first.mapNotNull { it.str("PlaylistItemId") }.filter { it != entry }
        val target = after?.let { a -> ids.indexOf(a).takeIf { it >= 0 }?.plus(1) } ?: 0
        call("/Playlists/$playlistID/Items/$entry/Move/$target", method = "POST")
    }

    // MARK: Playback reports

    /** Reports for one playback session go in order: a start, its progress, then one stop. */
    private suspend fun reportTimeline(q: (String) -> String?, sessionID: String) {
        val id = q("ratingKey") ?: throw PlexError.InvalidResponse
        val ms = q("time")?.toLongOrNull() ?: 0
        val state = q("state") ?: "playing"
        val method = if (q("playMethod") == "Transcode") "Transcode" else "DirectPlay"
        val key = "$serverID|$userID|$sessionID"
        reportLocks.getOrPut(key) { Mutex() }.withLock {
            if (stopped.contains(key)) return
            if (state == "stopped") {
                started.remove(key); stopped += key
                if (stopped.size > 256) stopped.removeAt(0)
                reportLocks.remove(key)
                reportStopped(id, ms, sessionID)
                return
            }
            val first = !started.contains(key)
            call(if (first) "/Sessions/Playing" else "/Sessions/Playing/Progress", method = "POST", body = mapOf(
                "ItemId" to id, "PositionTicks" to ms * 10_000, "IsPaused" to (state == "paused"), "PlaySessionId" to sessionID,
                "CanSeek" to true, "PlayMethod" to method), timeout = 10)
            started += key
        }
    }

    /** Ends a playback session at a position; Jellyfin saves it as the resume point (or marks it played near the end). */
    private suspend fun reportStopped(itemID: String, positionMs: Long, sessionID: String) {
        call("/Sessions/Playing/Stopped", method = "POST", body = mapOf("ItemId" to itemID, "PositionTicks" to positionMs * 10_000,
            "PlaySessionId" to sessionID), timeout = 10)
    }

    // MARK: Subtitles and lyrics

    private suspend fun searchSubtitles(itemID: String, language: String): String {
        val code = runCatching { Locale.forLanguageTag(language).isO3Language }.getOrNull()?.takeIf { it.isNotEmpty() } ?: language
        val list = (call("/Items/$itemID/RemoteSearch/Subtitles/$code", timeout = 30) as? JsonArray)?.mapNotNull { it as? J }.orEmpty()
        return container(mapOf("Stream" to list.map { r -> mapOf(
            "id" to 0, "streamType" to 3, "key" to (r.str("Id") ?: ""), "codec" to (r.str("Format")?.lowercase() ?: "srt"),
            "language" to (r.str("ThreeLetterISOLanguageName") ?: code), "languageCode" to code, "displayTitle" to (r.str("Name") ?: ""),
            "providerTitle" to (r.str("ProviderName") ?: ""), "score" to (r.dbl("CommunityRating") ?: 0.0),
            "hearingImpaired" to (r.bool("HearingImpaired") ?: false)) }))
    }

    /** Jellyfin's timed lyrics as LRC text, which the lyrics screen reads. */
    private suspend fun lyrics(itemID: String): String = obj("/Audio/$itemID/Lyrics").objects("Lyrics").joinToString("\n") { line ->
        val words = line.str("Text") ?: ""
        val ticks = line.dbl("Start") ?: return@joinToString words
        val seconds = ticks / 10_000_000
        String.format(Locale.US, "[%02d:%05.2f]", (seconds / 60).toInt(), seconds % 60) + words
    }

    // MARK: Mapping to Plex JSON

    private fun paging(q: (String) -> String?): List<Pair<String, String>> = listOfNotNull(
        q("X-Plex-Container-Start")?.let { "StartIndex" to it }, q("X-Plex-Container-Size")?.let { "Limit" to it })

    private fun common() = listOf("userId" to userID, "Fields" to LIST_FIELDS, "EnableTotalRecordCount" to "true")

    private fun container(fields: Map<String, Any?>): String = toJson(mapOf("MediaContainer" to fields)).toString()

    private fun metadataContainer(list: List<J>, total: Int? = null, viewedAt: Boolean = false): String {
        val mapped = list.map(::map)
        if (viewedAt) mapped.forEach { it["viewedAt"] = it["lastViewedAt"] }
        return container(mapOf("size" to mapped.size, "Metadata" to mapped, "totalSize" to total))
    }

    private fun image(itemID: String?, tag: String?, kind: String = "Primary"): String? =
        if (itemID.isNullOrEmpty() || tag == null) null else "/Items/$itemID/Images/$kind"

    /** One Jellyfin item (`BaseItemDto`) as a Plex `Metadata` entry. */
    fun map(j: J): Out {
        val id = j.str("Id") ?: ""
        val jfType = j.str("Type")
        val type = plexType(jfType, j.str("ExtraType"))
        val user = j.obj("UserData") ?: J(emptyMap())
        val tags = j.obj("ImageTags") ?: J(emptyMap())
        val m: Out = mutableMapOf("ratingKey" to id, "type" to type, "title" to (j.str("Name") ?: ""), "guid" to "jellyfin://$id")
        val isContainer = type in setOf("show", "season", "artist", "album", "collection", "playlist", "photoalbum")
        m["key"] = if (type == "playlist") "/playlists/$id/items" else "/library/metadata/$id" + if (isContainer) "/children" else ""
        extraSubtype(j.str("ExtraType"))?.let { m["subtype"] = it }
        m["titleSort"] = j["SortName"]
        m["originalTitle"] = j["OriginalTitle"]
        m["summary"] = j["Overview"]
        m["tagline"] = (j["Taglines"] as? JsonArray)?.firstOrNull()
        m["year"] = j["ProductionYear"]
        m["index"] = j["IndexNumber"]
        m["parentIndex"] = j["ParentIndexNumber"]
        m["contentRating"] = j["OfficialRating"]
        m["studio"] = j.objects("Studios").firstOrNull()?.get("Name")
        m["duration"] = ms(j["RunTimeTicks"])
        m["addedAt"] = epoch(j.str("DateCreated"))
        j.str("PremiereDate")?.let { m["originallyAvailableAt"] = it.take(10) }
        m["thumb"] = image(id, tags.str("Primary"))
        val backdrops = (j["BackdropImageTags"] as? JsonArray)
        if (backdrops != null && backdrops.isNotEmpty()) m["art"] = "/Items/$id/Images/Backdrop/0"
        else j.str("ParentBackdropItemId")?.let { m["art"] = "/Items/$it/Images/Backdrop/0" }

        when (jfType) {
            "Episode" -> {
                m["parentRatingKey"] = j["SeasonId"]; m["grandparentRatingKey"] = j["SeriesId"]
                m["parentTitle"] = j["SeasonName"]; m["grandparentTitle"] = j["SeriesName"]
                m["parentThumb"] = image(j.str("SeasonId"), j.str("SeasonId"))
                m["grandparentThumb"] = image(j.str("SeriesId"), j.str("SeriesPrimaryImageTag"))
                m["grandparentArt"] = j.str("ParentBackdropItemId")?.let { "/Items/$it/Images/Backdrop/0" }
                if (m["thumb"] == null) j.str("ParentThumbItemId")?.let { m["thumb"] = "/Items/$it/Images/Thumb" }
            }
            "Season" -> {
                m["parentRatingKey"] = j["SeriesId"] ?: j["ParentId"]; m["parentTitle"] = j["SeriesName"]
                m["parentThumb"] = image(j.str("SeriesId"), j.str("SeriesPrimaryImageTag")); m["parentIndex"] = null
            }
            "Audio" -> {
                m["parentRatingKey"] = j["AlbumId"]; m["parentTitle"] = j["Album"]
                m["grandparentTitle"] = j["AlbumArtist"] ?: (j["Artists"] as? JsonArray)?.firstOrNull()
                m["grandparentRatingKey"] = j.objects("AlbumArtists").firstOrNull()?.get("Id")
                m["parentThumb"] = image(j.str("AlbumId"), j.str("AlbumPrimaryImageTag"))
            }
            "MusicAlbum" -> { m["parentTitle"] = j["AlbumArtist"]; m["parentRatingKey"] = j.objects("AlbumArtists").firstOrNull()?.get("Id") }
            "Playlist" -> {
                m["playlistType"] = when (j.str("MediaType")) { "Audio" -> "audio"; "Photo" -> "photo"; else -> "video" }
                m["smart"] = false; m["composite"] = m["thumb"]; m["leafCount"] = j["ChildCount"]
            }
        }
        j.str("PlaylistItemId")?.let { m["playlistItemID"] = it }

        // Watch state.
        val played = user.bool("Played") ?: false
        m["viewCount"] = if (played) maxOf(user.int("PlayCount") ?: 1, 1) else 0
        ms(user["PlaybackPositionTicks"])?.takeIf { it > 0 }?.let { m["viewOffset"] = it }
        m["lastViewedAt"] = epoch(user.str("LastPlayedDate"))
        user.bool("Likes")?.let { m["userRating"] = if (it) 10 else 2 }
        if (type == "show" || type == "season") {
            val total = j.int("RecursiveItemCount") ?: j.int("ChildCount")
            if (type == "show") m["childCount"] = j["ChildCount"]
            if (total != null) {
                m["leafCount"] = total
                m["viewedLeafCount"] = maxOf(0, total - (user.int("UnplayedItemCount") ?: if (played) 0 else total))
            }
        } else if (type == "album" || type == "collection") m["leafCount"] = j["ChildCount"] ?: j["RecursiveItemCount"]

        // Scores and tags.
        val ratings = mutableListOf<Map<String, Any?>>()
        j.dbl("CriticRating")?.let { ratings += mapOf("image" to "jellyfin://critic", "value" to it / 10, "type" to "critic"); m["rating"] = it / 10 }
        j.dbl("CommunityRating")?.let { ratings += mapOf("image" to "jellyfin://community", "value" to it, "type" to "audience"); m["audienceRating"] = it }
        if (ratings.isNotEmpty()) m["Rating"] = ratings
        val genreItems = j.objects("GenreItems")
        m["Genre"] = if (genreItems.isNotEmpty()) genreItems.map { mapOf("tag" to (it.str("Name") ?: ""), "filter" to "genre=${it.str("Id") ?: ""}") }
            else (j["Genres"] as? JsonArray)?.map { mapOf("tag" to (it as? JsonPrimitive)?.content) }
        if (j["People"] is JsonArray) {
            val people = j.objects("People")
            fun tag(p: J): Map<String, Any?> = mapOf("tag" to (p.str("Name") ?: ""), "filter" to "actor=${p.str("Id") ?: ""}", "role" to p["Role"],
                "thumb" to if (p["PrimaryImageTag"] != null) p.str("Id")?.let { "/Items/$it/Images/Primary" } else null)
            m["Role"] = people.filter { it.str("Type") in setOf("Actor", "GuestStar") }.take(40).map(::tag)
            m["Director"] = people.filter { it.str("Type") == "Director" }.map(::tag)
        }
        val chapters = j.objects("Chapters")
        if (chapters.isNotEmpty()) m["Chapter"] = chapters.mapIndexed { i, c -> mapOf(
            "tag" to (c.str("Name") ?: "Chapter ${i + 1}"), "index" to i + 1, "startTimeOffset" to (ms(c["StartPositionTicks"]) ?: 0),
            "thumb" to if (c["ImageTag"] != null) "/Items/$id/Images/Chapter/$i" else null) }
        val sources = j.objects("MediaSources")
        if (sources.isNotEmpty() && type in setOf("movie", "episode", "clip", "track")) m["Media"] = sources.map { mapSource(it, id, type == "track", j) }
        return m.filterValues { it != null && it !is JsonNull }.toMutableMap()
    }

    /** A media source (one version of the file) as a Plex `Media` with one `Part`. */
    private fun mapSource(s: J, itemID: String, audio: Boolean, item: J): Map<String, Any?> {
        val sourceID = s.str("Id") ?: itemID
        // Keep version IDs stable for saved downloads and version preferences.
        val versionID = number(sourceID)
        val identity = listOf(serverID, userID, itemID, sourceID).joinToString("") { "${it.toByteArray().size}:$it" }
        var digest = 1469598103934665603uL
        for (b in identity.toByteArray()) digest = (digest xor b.toUByte().toULong()) * 1099511628211uL
        // Part IDs fit in an Int for the app's models: hash into a positive 31-bit range.
        val number = ((digest and 0x7fff_ffffuL).toInt()).coerceAtLeast(1)
        val streamBase = ((number and 0x3ff) shl 20) or (1 shl 30)
        val streams = s.objects("MediaStreams")
        val chosen = selection(number)
        val defaultAudio = chosen.first ?: s.int("DefaultAudioStreamIndex")
        val defaultSubtitle = chosen.second ?: s.int("DefaultSubtitleStreamIndex")
        var container = (s.str("Container") ?: "").lowercase()
        // Jellyfin lists every name of a format ("mov,mp4,m4a,3gp,3g2,mj2").
        if (container.contains(",")) container = if (container.contains("mp4")) "mp4" else container.split(",")[0]
        val video = streams.firstOrNull { it.str("Type") == "Video" }
        val audioStreams = streams.filter { it.str("Type") == "Audio" }
        val selectedAudio = audioStreams.firstOrNull { it.int("Index") == defaultAudio } ?: audioStreams.firstOrNull()

        val plexStreams = mutableListOf<Map<String, Any?>>()
        for (st in streams) {
            val index = st.int("Index") ?: 0
            if (index !in 0 until 0xfffff) continue
            val p: Out = mutableMapOf("id" to (streamBase or index), "index" to index)
            p["codec"] = codec(st.str("Codec"))
            val lang = st.str("Language")
            p["language"] = lang?.let { Locale.forLanguageTag(it).displayLanguage.takeIf { d -> d.isNotEmpty() } ?: it }
            p["languageCode"] = lang
            p["displayTitle"] = st["DisplayTitle"]; p["extendedDisplayTitle"] = st["DisplayTitle"]; p["title"] = st["Title"]
            p["default"] = st["IsDefault"]; p["forced"] = st["IsForced"]
            p["bitrate"] = st.long("BitRate")?.let { it / 1000 }
            when (st.str("Type")) {
                "Video" -> {
                    p["streamType"] = 1
                    p["frameRate"] = st["RealFrameRate"] ?: st["AverageFrameRate"]
                    val r = (st.str("VideoRangeType") ?: st.str("VideoRange") ?: "").uppercase()
                    when {
                        r.startsWith("DOVI") -> { p["DOVIPresent"] = true; p["colorTrc"] = "smpte2084" }
                        r.startsWith("HDR10") || r == "HDR" -> p["colorTrc"] = "smpte2084"
                        r == "HLG" -> p["colorTrc"] = "arib-std-b67"
                    }
                }
                "Audio" -> {
                    p["streamType"] = 2; p["channels"] = st["Channels"]; p["selected"] = index == selectedAudio?.int("Index")
                    if (audio) item.dbl("NormalizationGain")?.let { p["gain"] = it; p["albumGain"] = it }
                }
                "Subtitle" -> {
                    p["streamType"] = 3; p["selected"] = index == defaultSubtitle
                    // Text subtitles (in the file or beside it) come from the server as SRT.
                    if (st.bool("IsTextSubtitleStream") == true) {
                        p["key"] = "/Videos/$itemID/$sourceID/Subtitles/$index/0/Stream.srt"
                        p["codec"] = "srt"
                    }
                }
                else -> continue
            }
            plexStreams += p
        }
        if (audio && item.bool("HasLyrics") == true) {
            plexStreams += mapOf("id" to (streamBase or 0xfffff), "streamType" to 4, "key" to "/jellyfin/lyrics/$itemID", "codec" to "lrc")
        }

        // Trickplay thumbnails (10.9+): the widest set up to 320 pixels, for scrubbing.
        val indexes = item.obj("Trickplay")?.obj(sourceID)?.let { sets ->
            val infos = sets.values.mapNotNull { it as? J }.sortedBy { it.int("Width") ?: 0 }
            val info = infos.lastOrNull { (it.int("Width") ?: 0) <= 320 } ?: infos.firstOrNull()
            info?.let {
                val w = it.int("Width"); val h = it.int("Height"); val tw = it.int("TileWidth"); val th = it.int("TileHeight")
                val count = it.int("ThumbnailCount"); val interval = it.int("Interval")
                if (listOf(w, h, tw, th, count, interval).all { v -> v != null }) "jellyfin:$w:$h:$tw:$th:$count:$interval:$itemID:$sourceID" else null
            }
        }
        val width = video?.int("Width")
        val height = video?.int("Height")
        val duration = ms(s["RunTimeTicks"]) ?: ms(item["RunTimeTicks"])
        val part = mapOf(
            "id" to number,
            "key" to "/${if (audio) "Audio" else "Videos"}/$itemID/stream${if (container.isEmpty()) "" else ".$container"}?static=true&mediaSourceId=$sourceID",
            "duration" to (duration ?: 0), "file" to (s.str("Path") ?: ""), "size" to (s.long("Size") ?: 0), "container" to container,
            "Stream" to plexStreams, "indexes" to indexes,
        )
        return mapOf(
            "id" to versionID, "container" to container, "Part" to listOf(part), "duration" to duration,
            "bitrate" to s.long("Bitrate")?.let { it / 1000 }, "width" to width, "height" to height,
            "videoCodec" to codec(video?.str("Codec")), "audioCodec" to codec(selectedAudio?.str("Codec")), "audioChannels" to selectedAudio?.get("Channels"),
            "videoResolution" to if (width != null && height != null) when {
                width >= 3200 || height >= 1800 -> "4k"
                height >= 900 || width >= 1800 -> "1080"
                height >= 650 || width >= 1200 -> "720"
                height >= 500 -> "576"
                else -> "sd"
            } else null,
        )
    }
}
