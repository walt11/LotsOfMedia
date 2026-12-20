package net.jwalter.lotsofmedia.plex

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.util.UUID
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// MARK: - Container

class PlexContainer(
    val size: Int? = null,
    val totalSize: Int? = null,
    val offset: Int? = null,
    val title1: String? = null,
    val title2: String? = null,
    val identifier: String? = null,
    val machineIdentifier: String? = null,
    val friendlyName: String? = null,
    val version: String? = null,
    val librarySectionID: Int? = null,
    val viewGroup: String? = null,
    val playQueueID: Int? = null,
    val metadata: List<PlexMetadata> = emptyList(),
    /** A malformed or missing list must never stand in for an empty playlist during sync. */
    val hasCompleteMetadata: Boolean = true,
    val directories: List<PlexDirectory> = emptyList(),
    val hubs: List<PlexHub> = emptyList(),
    val streams: List<PlexStream> = emptyList(),
    val downloadQueueIDs: List<Int> = emptyList(),
    val downloadQueueItems: List<DownloadQueueItem> = emptyList(),
    val addedQueueItemIDs: List<Int> = emptyList(),
) {
    /** One item in the server's download queue (PMS 1.41.9+): deciding, waiting, processing, available, error, expired. */
    data class DownloadQueueItem(val id: Int, val status: String?, val error: String?, val progress: Double?)

    companion object {
        fun from(root: JsonObject?): PlexContainer {
            val c = root?.obj("MediaContainer") ?: return PlexContainer()
            val size = c.int("size")
            val total = c.int("totalSize")
            val hasMeta = c.containsKey("Metadata")
            val meta = c.list("Metadata", PlexMetadata::from)
            return PlexContainer(
                size = size, totalSize = total, offset = c.int("offset"),
                title1 = c.str("title1"), title2 = c.str("title2"), identifier = c.str("identifier"),
                machineIdentifier = c.str("machineIdentifier"), friendlyName = c.str("friendlyName"),
                version = c.str("version"), librarySectionID = c.int("librarySectionID"),
                viewGroup = c.str("viewGroup"), playQueueID = c.int("playQueueID"),
                metadata = meta,
                hasCompleteMetadata = if (hasMeta) c["Metadata"] is kotlinx.serialization.json.JsonArray else (size == 0 || total == 0),
                directories = c.list("Directory", PlexDirectory::from),
                hubs = c.list("Hub", PlexHub::from),
                streams = c.list("Stream", PlexStream::from),
                downloadQueueIDs = c.objects("DownloadQueue").mapNotNull { it.int("id") },
                downloadQueueItems = c.objects("DownloadQueueItem").map {
                    DownloadQueueItem(it.int("id") ?: 0, it.str("status"), it.str("error"), it.obj("TranscodeSession")?.dbl("progress"))
                },
                addedQueueItemIDs = c.objects("AddedQueueItems").mapNotNull { it.int("id") },
            )
        }
    }
}

// MARK: - Library sections

data class PlexDirectory(
    val key: String,
    val title: String,
    val type: String? = null,
    val thumb: String? = null,
    val art: String? = null,
    val uuid: String? = null,
    val agent: String? = null,
    val fastKey: String? = null,
    val count: Int? = null,
    val filter: String? = null,
) {
    val id: String get() = key + (uuid ?: "")

    companion object {
        fun from(o: JsonObject) = PlexDirectory(
            key = o.str("key") ?: "", title = o.str("title") ?: "", type = o.str("type"),
            thumb = o.str("thumb"), art = o.str("art"), uuid = o.str("uuid"), agent = o.str("agent"),
            fastKey = o.str("fastKey"), count = o.int("count"), filter = o.str("filter"),
        )
    }
}

// MARK: - Hubs

data class PlexHub(
    val hubIdentifier: String?,
    val title: String,
    val type: String?,
    val key: String?,
    val size: Int?,
    val more: Boolean?,
    val style: String?,
    val metadata: List<PlexMetadata>,
    val directories: List<PlexDirectory> = emptyList(),
) {
    val id: String get() = (hubIdentifier ?: "") + title + (key ?: "")

    companion object {
        fun from(o: JsonObject) = PlexHub(
            hubIdentifier = o.str("hubIdentifier"), title = o.str("title") ?: "", type = o.str("type"),
            key = o.str("key"), size = o.int("size"), more = o.bool("more"), style = o.str("style"),
            metadata = o.list("Metadata", PlexMetadata::from), directories = o.list("Directory", PlexDirectory::from),
        )
    }
}

// MARK: - Metadata pieces

data class PlexTag(val tag: String, val thumb: String? = null, val role: String? = null, val filter: String? = null, val id: String? = null) {
    companion object {
        fun from(o: JsonObject) = PlexTag(o.str("tag") ?: "", o.str("thumb"), o.str("role"), o.str("filter"), o.str("id"))
    }
}

data class PlexRatingSource(val image: String, val value: Double, val type: String?) {
    companion object {
        fun from(o: JsonObject) = PlexRatingSource(o.str("image") ?: "", o.dbl("value") ?: 0.0, o.str("type"))
    }
}

/** A score ready to show: "IMDb 7.8", "Rotten Tomatoes 91%". */
data class ExternalScore(val site: Site, val positive: Boolean, val text: String) {
    enum class Site(val label: String) { IMDB("IMDb"), TOMATOES("Rotten Tomatoes"), TOMATOES_AUDIENCE("Audience"), TMDB("TMDB"), TVDB("TVDB"), COMMUNITY("Rating") }
}

/** Intro / credits markers. */
data class PlexMarker(val type: String, val startTimeOffset: Int, val endTimeOffset: Int, val final: Boolean?) {
    val isIntro get() = type == "intro"
    val isCredits get() = type == "credits" || type == "credit"

    companion object {
        fun from(o: JsonObject) = PlexMarker(o.str("type") ?: "", o.int("startTimeOffset") ?: 0, o.int("endTimeOffset") ?: 0, o.bool("final"))
    }
}

data class PlexChapter(val title: String, val startTimeOffset: Int, val endTimeOffset: Int?, val thumb: String? = null) {
    companion object {
        fun from(o: JsonObject) = PlexChapter(
            o.str("tag") ?: "Chapter ${o.int("index") ?: 0}", o.int("startTimeOffset") ?: 0, o.int("endTimeOffset"), o.str("thumb"),
        )
    }
}

data class PlexStream(
    val id: Int,
    /** 1 video, 2 audio, 3 subtitle. */
    val streamType: Int,
    val codec: String? = null,
    val language: String? = null,
    val languageCode: String? = null,
    val displayTitle: String? = null,
    val extendedDisplayTitle: String? = null,
    val title: String? = null,
    val selected: Boolean? = null,
    val isDefault: Boolean? = null,
    val forced: Boolean? = null,
    /** Set for external (sidecar) subtitles. */
    val key: String? = null,
    val channels: Int? = null,
    val colorTrc: String? = null,
    val doviPresent: Boolean? = null,
    val bitrate: Int? = null,
    val frameRate: Double? = null,
    val gain: Double? = null,
    val albumGain: Double? = null,
    val providerTitle: String? = null,
    val score: Double? = null,
    val hearingImpaired: Boolean? = null,
) {
    val label: String get() = extendedDisplayTitle ?: displayTitle ?: language ?: "Track $id"
    val isSidecarText: Boolean get() = key != null && (codec ?: "").lowercase() in TEXT_SUBTITLE_CODECS

    companion object {
        val TEXT_SUBTITLE_CODECS = setOf("srt", "subrip", "ass", "ssa", "vtt", "webvtt", "smi", "sami", "txt", "text")
        fun from(o: JsonObject) = PlexStream(
            id = o.int("id") ?: 0, streamType = o.int("streamType") ?: 0, codec = o.str("codec"),
            language = o.str("language"), languageCode = o.str("languageCode"), displayTitle = o.str("displayTitle"),
            extendedDisplayTitle = o.str("extendedDisplayTitle"), title = o.str("title"), selected = o.bool("selected"),
            isDefault = o.bool("default"), forced = o.bool("forced"), key = o.str("key"), channels = o.int("channels"),
            colorTrc = o.str("colorTrc"), doviPresent = o.bool("DOVIPresent"), bitrate = o.int("bitrate"),
            frameRate = o.dbl("frameRate"), gain = o.dbl("gain"), albumGain = o.dbl("albumGain"),
            providerTitle = o.str("providerTitle"), score = o.dbl("score"), hearingImpaired = o.bool("hearingImpaired"),
        )
    }
}

data class PlexPart(
    val id: Int,
    val key: String?,
    val duration: Int?,
    val file: String?,
    val size: Long?,
    val container: String?,
    val streams: List<PlexStream>,
    val indexes: String? = null,
) {
    val audioStreams get() = streams.filter { it.streamType == 2 }
    val subtitleStreams get() = streams.filter { it.streamType == 3 }
    val videoStream get() = streams.firstOrNull { it.streamType == 1 }
    val selectedAudio get() = audioStreams.firstOrNull { it.selected == true } ?: audioStreams.firstOrNull()
    val selectedSubtitle get() = subtitleStreams.firstOrNull { it.selected == true }

    companion object {
        fun from(o: JsonObject) = PlexPart(
            o.int("id") ?: 0, o.str("key"), o.int("duration"), o.str("file"), o.long("size"), o.str("container"),
            o.list("Stream", PlexStream::from), o.str("indexes"),
        )
    }
}

data class PlexMedia(
    val id: Int,
    val duration: Int? = null,
    val bitrate: Int? = null,
    val width: Int? = null,
    val height: Int? = null,
    val container: String? = null,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val audioChannels: Int? = null,
    val videoResolution: String? = null,
    val optimizedForStreaming: Boolean? = null,
    val parts: List<PlexPart> = emptyList(),
) {
    /** Resolution class ("1080", "4k"…) as a line count; a 1920×800 scope film counts as 1080p. */
    val resolutionClass: Int?
        get() {
            when (val r = videoResolution?.lowercase()) {
                "4k" -> return 2160
                "sd" -> return 480
                null -> {}
                else -> r.removeSuffix("p").toIntOrNull()?.let { return it }
            }
            val h = height ?: return null
            val w = width
            if (w != null && w >= 1800) return max(h, 1080)
            if (w != null && w >= 1200) return max(h, 720)
            return h
        }

    val resolutionLabel: String?
        get() {
            val r = videoResolution ?: return null
            return when (r.lowercase()) {
                "4k" -> "4K"
                "sd" -> "SD"
                else -> if (r.endsWith("p")) r else r + "p"
            }
        }

    /** One line naming a version: "4K · HEVC · Dolby Vision · 58.2 GB". */
    fun versionLabel(size: Long? = null): String {
        val video = parts.firstOrNull()?.streams?.firstOrNull { it.streamType == 1 }
        val bits = listOfNotNull(resolutionLabel, videoCodec?.uppercase()).toMutableList()
        when {
            video?.doviPresent == true -> bits += "Dolby Vision"
            video?.colorTrc == "smpte2084" -> bits += "HDR10"
            video?.colorTrc == "arib-std-b67" -> bits += "HLG"
        }
        audioCodec?.let { a ->
            val ch = audioChannels?.let { if (it > 2) " " + when (it) { 6 -> "5.1"; 8 -> "7.1"; else -> "${it}ch" } else "" } ?: ""
            bits += a.uppercase() + ch
        }
        (size ?: parts.firstOrNull()?.size)?.let { bits += Fmt.bytes(it) }
        return if (bits.isEmpty()) "Version $id" else bits.joinToString(" · ")
    }

    companion object {
        fun from(o: JsonObject) = PlexMedia(
            id = o.int("id") ?: 0, duration = o.int("duration"), bitrate = o.int("bitrate"), width = o.int("width"),
            height = o.int("height"), container = o.str("container"), videoCodec = o.str("videoCodec"),
            audioCodec = o.str("audioCodec"), audioChannels = o.int("audioChannels"), videoResolution = o.str("videoResolution"),
            optimizedForStreaming = o.bool("optimizedForStreaming"), parts = o.list("Part", PlexPart::from),
        )
    }
}

// MARK: - Metadata

enum class Kind { MOVIE, SHOW, SEASON, EPISODE, ARTIST, ALBUM, TRACK, PHOTO, PHOTO_ALBUM, CLIP, PLAYLIST, COLLECTION, OTHER }

data class PlexMetadata(
    val ratingKey: String,
    val key: String? = null,
    val guid: String? = null,
    val parentGuid: String? = null,
    val grandparentGuid: String? = null,
    val type: String? = null,
    val subtype: String? = null,
    val title: String,
    val titleSort: String? = null,
    val originalTitle: String? = null,
    val summary: String? = null,
    val tagline: String? = null,
    val year: Int? = null,
    val index: Int? = null,
    val parentIndex: Int? = null,
    val parentTitle: String? = null,
    val grandparentTitle: String? = null,
    val parentRatingKey: String? = null,
    val grandparentRatingKey: String? = null,
    val parentKey: String? = null,
    val grandparentKey: String? = null,
    val thumb: String? = null,
    val art: String? = null,
    val parentThumb: String? = null,
    val grandparentThumb: String? = null,
    val grandparentArt: String? = null,
    val duration: Int? = null,
    val viewOffset: Int? = null,
    val viewCount: Int? = null,
    val leafCount: Int? = null,
    val viewedLeafCount: Int? = null,
    val childCount: Int? = null,
    val addedAt: Long? = null,
    val lastViewedAt: Long? = null,
    val viewedAt: Long? = null,
    val originallyAvailableAt: String? = null,
    val contentRating: String? = null,
    val studio: String? = null,
    val rating: Double? = null,
    val audienceRating: Double? = null,
    val userRating: Double? = null,
    val ratings: List<PlexRatingSource> = emptyList(),
    val ratingImage: String? = null,
    val audienceRatingImage: String? = null,
    val librarySectionID: Int? = null,
    val librarySectionTitle: String? = null,
    val playlistItemID: String? = null,
    val playlistType: String? = null,
    val smart: Boolean? = null,
    val composite: String? = null,
    val media: List<PlexMedia> = emptyList(),
    val genres: List<PlexTag> = emptyList(),
    val directors: List<PlexTag> = emptyList(),
    val writers: List<PlexTag> = emptyList(),
    val roles: List<PlexTag> = emptyList(),
    val markers: List<PlexMarker> = emptyList(),
    val chapters: List<PlexChapter> = emptyList(),
    /** The server the item came from, for playback after the selection changes. */
    val playbackServerID: String? = null,
    val playbackMediaID: Int? = null,
    /** The server's JSON for this item, kept so downloads can save and rebuild it offline. */
    val raw: JsonObject? = null,
) {
    val id: String get() = ratingKey.ifEmpty { key ?: title }

    val kind: Kind
        get() = when (type) {
            "movie" -> Kind.MOVIE; "show" -> Kind.SHOW; "season" -> Kind.SEASON; "episode" -> Kind.EPISODE
            "artist" -> Kind.ARTIST; "album" -> Kind.ALBUM; "track" -> Kind.TRACK; "photo" -> Kind.PHOTO
            "photoalbum" -> Kind.PHOTO_ALBUM; "clip" -> Kind.CLIP; "playlist" -> Kind.PLAYLIST
            "collection" -> Kind.COLLECTION; else -> Kind.OTHER
        }

    val isPlayableVideo get() = kind in setOf(Kind.MOVIE, Kind.EPISODE, Kind.CLIP)
    val isLeaf get() = kind in setOf(Kind.MOVIE, Kind.EPISODE, Kind.CLIP, Kind.TRACK, Kind.PHOTO)
    val isWatched: Boolean
        get() {
            val lc = leafCount
            val vl = viewedLeafCount
            if (lc != null && lc > 0 && vl != null) return vl >= lc
            return (viewCount ?: 0) > 0
        }
    val progress: Double?
        get() {
            val o = viewOffset ?: return null
            val d = duration ?: return null
            if (d <= 0 || o <= 0) return null
            return min(1.0, o.toDouble() / d)
        }
    val unwatchedCount: Int?
        get() {
            val lc = leafCount ?: return null
            val vl = viewedLeafCount ?: return null
            return max(0, lc - vl)
        }

    /** Poster-style art, preferring the show's poster for episodes. */
    val posterThumb: String?
        get() = when (kind) {
            Kind.EPISODE -> grandparentThumb ?: parentThumb ?: thumb
            Kind.SEASON -> thumb ?: parentThumb
            Kind.TRACK -> parentThumb ?: thumb ?: grandparentThumb
            Kind.PLAYLIST -> thumb ?: composite
            else -> thumb
        }

    val backdrop: String? get() = art ?: grandparentArt

    val displayTitle: String get() = if (kind == Kind.EPISODE && grandparentTitle != null) grandparentTitle else title

    val subtitleLine: String?
        get() = when (kind) {
            Kind.EPISODE -> {
                val code = listOfNotNull(parentIndex?.let { "S$it" }, index?.let { "E$it" }).joinToString("")
                if (code.isEmpty()) title else "$code · $title"
            }
            Kind.SEASON -> parentTitle
            Kind.ALBUM -> parentTitle ?: year?.toString()
            Kind.TRACK -> grandparentTitle ?: parentTitle
            else -> year?.toString()
        }

    /** The version that plays: the one chosen on the item's page, else the first. */
    val primaryMedia: PlexMedia?
        get() = media.firstOrNull { it.id == playbackMediaID } ?: media.getOrNull(MediaVersionChoice.index(this)) ?: media.firstOrNull()
    val primaryPart: PlexPart? get() = primaryMedia?.parts?.firstOrNull()

    /** IMDb, Rotten Tomatoes (critics and audience) and TMDB scores, from whichever the server has. */
    val externalScores: List<ExternalScore>
        get() {
            val sources = ratings.toMutableList()
            if (sources.isEmpty()) {
                if (rating != null && ratingImage != null) sources += PlexRatingSource(ratingImage, rating, "critic")
                if (audienceRating != null && audienceRatingImage != null) sources += PlexRatingSource(audienceRatingImage, audienceRating, "audience")
            }
            val out = mutableListOf<ExternalScore>()
            for (s in sources) {
                if (s.value <= 0) continue
                val image = s.image.lowercase()
                val percent = "${(s.value * 10).roundToInt()}%"
                val score = when {
                    image.startsWith("imdb://") -> ExternalScore(ExternalScore.Site.IMDB, true, "%.1f".format(s.value))
                    image.startsWith("rottentomatoes://") -> {
                        val badge = image.removePrefix("rottentomatoes://")
                        val critic = s.type != "audience" && !badge.contains("upright") && !badge.contains("spilled")
                        ExternalScore(if (critic) ExternalScore.Site.TOMATOES else ExternalScore.Site.TOMATOES_AUDIENCE,
                            !(badge.contains("rotten") || badge.contains("spilled")), percent)
                    }
                    image.startsWith("themoviedb://") -> ExternalScore(ExternalScore.Site.TMDB, true, percent)
                    image.startsWith("thetvdb://") -> ExternalScore(ExternalScore.Site.TVDB, true, "%.1f".format(s.value))
                    image.startsWith("jellyfin://") -> ExternalScore(
                        if (s.type == "critic") ExternalScore.Site.TOMATOES else ExternalScore.Site.COMMUNITY, s.value >= 6,
                        if (s.type == "critic") percent else "%.1f".format(s.value))
                    else -> null
                }
                if (score != null && out.none { it.site == score.site }) out += score
            }
            return out
        }

    fun forPlayback(serverID: String) = copy(playbackServerID = serverID, playbackMediaID = playbackMediaID ?: primaryMedia?.id)

    companion object {
        fun from(o: JsonObject) = PlexMetadata(
            ratingKey = o.str("ratingKey") ?: "", key = o.str("key"), guid = o.str("guid"),
            parentGuid = o.str("parentGuid"), grandparentGuid = o.str("grandparentGuid"), type = o.str("type"),
            subtype = o.str("subtype"), title = o.str("title") ?: "", titleSort = o.str("titleSort"),
            originalTitle = o.str("originalTitle"), summary = o.str("summary"), tagline = o.str("tagline"),
            year = o.int("year"), index = o.int("index"), parentIndex = o.int("parentIndex"),
            parentTitle = o.str("parentTitle"), grandparentTitle = o.str("grandparentTitle"),
            parentRatingKey = o.str("parentRatingKey"), grandparentRatingKey = o.str("grandparentRatingKey"),
            parentKey = o.str("parentKey"), grandparentKey = o.str("grandparentKey"), thumb = o.str("thumb"),
            art = o.str("art"), parentThumb = o.str("parentThumb"), grandparentThumb = o.str("grandparentThumb"),
            grandparentArt = o.str("grandparentArt"), duration = o.int("duration"), viewOffset = o.int("viewOffset"),
            viewCount = o.int("viewCount"), leafCount = o.int("leafCount"), viewedLeafCount = o.int("viewedLeafCount"),
            childCount = o.int("childCount"), addedAt = o.long("addedAt"), lastViewedAt = o.long("lastViewedAt"),
            viewedAt = o.long("viewedAt"), originallyAvailableAt = o.str("originallyAvailableAt"),
            contentRating = o.str("contentRating"), studio = o.str("studio"), rating = o.dbl("rating"),
            audienceRating = o.dbl("audienceRating"), userRating = o.dbl("userRating"),
            ratings = o.list("Rating", PlexRatingSource::from), ratingImage = o.str("ratingImage"),
            audienceRatingImage = o.str("audienceRatingImage"), librarySectionID = o.int("librarySectionID"),
            librarySectionTitle = o.str("librarySectionTitle"), playlistItemID = o.str("playlistItemID"),
            playlistType = o.str("playlistType"), smart = o.bool("smart"), composite = o.str("composite"),
            media = o.list("Media", PlexMedia::from), genres = o.list("Genre", PlexTag::from),
            directors = o.list("Director", PlexTag::from), writers = o.list("Writer", PlexTag::from),
            roles = o.list("Role", PlexTag::from), markers = o.list("Marker", PlexMarker::from),
            chapters = o.list("Chapter", PlexChapter::from).sortedBy { it.startTimeOffset },
            raw = o,
        )

        /** What kind of extra a video is, from its `subtype`. */
        fun extraKind(subtype: String?) = when (subtype) {
            "trailer" -> "Trailer"
            "behindTheScenes" -> "Behind the Scenes"
            "deletedScene" -> "Deleted Scene"
            "featurette" -> "Featurette"
            "interview" -> "Interview"
            "sceneOrSample" -> "Scene"
            "short" -> "Short"
            else -> "Extra"
        }
    }
}

// MARK: - plex.tv resources

@Serializable
data class PlexConnection(
    val protocol: String? = null,
    val address: String? = null,
    val port: Int? = null,
    val uri: String,
    val local: Boolean = false,
    val relay: Boolean = false,
    val IPv6: Boolean? = null,
    val addedByUser: Boolean? = null,
) {
    /** Lower is better: local direct, then remote direct https, remote http, relay. */
    val rank: Int
        get() = when {
            relay -> 4
            local -> if (uri.startsWith("https")) 0 else 1
            else -> if (uri.startsWith("https")) 2 else 3
        }

    companion object {
        fun from(o: JsonObject) = PlexConnection(
            o.str("protocol"), o.str("address"), o.int("port"), o.str("uri") ?: "", o.bool("local") ?: false,
            o.bool("relay") ?: false, o.bool("IPv6"), null,
        )
    }
}

@Serializable
data class PlexServer(
    val name: String,
    val clientIdentifier: String,
    val accessToken: String? = null,
    val owned: Boolean = false,
    val productVersion: String? = null,
    val presence: Boolean? = null,
    val connections: List<PlexConnection> = emptyList(),
    val isManual: Boolean = false,
    val jellyfinUserID: String? = null,
    val jellyfinUserName: String? = null,
) {
    val id: String get() = clientIdentifier
    val isJellyfin: Boolean get() = clientIdentifier.startsWith(JELLYFIN_PREFIX)
    val kindName: String get() = if (isJellyfin) "Jellyfin" else "Plex"

    /** "Plex · Local", "Jellyfin · Remote": the kind of server and how it's reached. */
    fun kindLabel(local: Boolean?): String = if (local == null) kindName else kindName + if (local) " · Local" else " · Remote"

    companion object {
        const val JELLYFIN_PREFIX = "jellyfin:"

        /** A plex.tv resource; null for devices that aren't servers. */
        fun fromResource(o: JsonObject): PlexServer? {
            val provides = (o.str("provides") ?: "").split(",")
            if ("server" !in provides) return null
            return PlexServer(
                name = o.str("name") ?: "Plex Server",
                clientIdentifier = o.str("clientIdentifier") ?: UUID.randomUUID().toString(),
                accessToken = o.str("accessToken"),
                owned = o.bool("owned") ?: false,
                productVersion = o.str("productVersion"),
                presence = o.bool("presence"),
                connections = o.list("connections", PlexConnection::from),
            )
        }
    }
}

data class PlexUser(
    val id: Int? = null,
    val uuid: String? = null,
    val username: String? = null,
    val title: String? = null,
    val email: String? = null,
    val thumb: String? = null,
) {
    companion object {
        fun from(o: JsonObject) = PlexUser(o.int("id"), o.str("uuid"), o.str("username"), o.str("title"), o.str("email"), o.str("thumb"))
    }
}

@Serializable
data class PlexHomeUser(
    val id: Int,
    val uuid: String,
    val title: String,
    val username: String? = null,
    val thumb: String? = null,
    /** Requires a PIN to switch to. */
    val isProtected: Boolean = false,
    val admin: Boolean = false,
    val restricted: Boolean = false,
    val guest: Boolean = false,
) {
    companion object {
        fun from(o: JsonObject): PlexHomeUser {
            val username = o.str("username")
            return PlexHomeUser(
                o.int("id") ?: 0, o.str("uuid") ?: "", o.str("title") ?: username ?: "User", username, o.str("thumb"),
                o.bool("protected") ?: o.bool("hasPassword") ?: false, o.bool("admin") ?: false,
                o.bool("restricted") ?: false, o.bool("guest") ?: false,
            )
        }

        fun fromXml(a: Map<String, String>) = PlexHomeUser(
            a["id"]?.toIntOrNull() ?: 0, a["uuid"] ?: "", a["title"] ?: a["username"] ?: "User", a["username"], a["thumb"],
            a["protected"] == "1", a["admin"] == "1", a["restricted"] == "1", a["guest"] == "1",
        )
    }
}
