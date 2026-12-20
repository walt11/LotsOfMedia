package net.jwalter.lotsofmedia.livetv

import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import net.jwalter.lotsofmedia.playback.PlaybackDecider
import net.jwalter.lotsofmedia.playback.StreamingQuality
import net.jwalter.lotsofmedia.plex.Http
import net.jwalter.lotsofmedia.plex.PlexClient
import net.jwalter.lotsofmedia.plex.PlexError
import net.jwalter.lotsofmedia.plex.PlexMetadata
import net.jwalter.lotsofmedia.plex.PlexServerApi
import net.jwalter.lotsofmedia.plex.bool
import net.jwalter.lotsofmedia.plex.dbl
import net.jwalter.lotsofmedia.plex.int
import net.jwalter.lotsofmedia.plex.long
import net.jwalter.lotsofmedia.plex.obj
import net.jwalter.lotsofmedia.plex.objects
import net.jwalter.lotsofmedia.plex.parseObject
import net.jwalter.lotsofmedia.plex.str
import java.text.DateFormat
import java.util.Calendar
import java.util.Date
import java.util.UUID

// MARK: - DVR & channels

/** A DVR configured on the server (tuner device + guide lineup). */
data class LiveDVR(val key: String, val epgIdentifier: String, val lineupTitle: String?, val tunerCount: Int, val deviceModel: String?) {
    companion object {
        fun from(o: JsonObject): LiveDVR {
            val devices = o.objects("Device")
            return LiveDVR(
                key = o.str("key") ?: "", epgIdentifier = o.str("epgIdentifier") ?: "", lineupTitle = o.str("lineupTitle"),
                tunerCount = devices.sumOf { it.str("tuners")?.toIntOrNull() ?: 0 }, deviceModel = devices.firstOrNull()?.str("model"),
            )
        }
    }
}

data class LiveChannel(val id: String, val number: String, val title: String, val callSign: String?, val thumb: String?, val isHD: Boolean) {
    /** Numeric sort so 9.1 comes before 16.1. */
    val sortKey: List<Int> get() = number.split(".").map { it.toIntOrNull() ?: 0 }

    companion object {
        fun from(o: JsonObject) = LiveChannel(
            id = o.str("id") ?: "", number = o.str("vcn") ?: "", title = o.str("title") ?: "",
            callSign = o.str("callSign"), thumb = o.str("thumb"), isHD = o.bool("isHd") ?: false,
        )

        val order = Comparator<LiveChannel> { a, b ->
            val x = a.sortKey; val y = b.sortKey
            for (i in 0 until minOf(x.size, y.size)) if (x[i] != y[i]) return@Comparator x[i].compareTo(y[i])
            x.size.compareTo(y.size)
        }
    }
}

// MARK: - Airings

/** One broadcast of a program on a channel. Times are seconds since 1970. */
data class LiveAiring(
    val ratingKey: String, val key: String?, val guid: String?, val grandparentGuid: String?, val type: String?, val title: String,
    val grandparentTitle: String?, val summary: String?, val contentRating: String?, val year: Int?, val index: Int?, val parentIndex: Int?,
    val art: String?, val thumb: String?, val grandparentThumb: String?, val grandparentArt: String?, val genres: List<String>,
    val beginsAt: Long, val endsAt: Long, val channelID: String, val channelTitle: String?, val channelNumber: String?,
    val channelThumb: String?, val isPremiere: Boolean, val resolution: String?,
) {
    val id: String get() = "$channelID@$beginsAt"
    val isEpisode get() = type == "episode"
    val isMovie get() = type == "movie"
    /** Shows are the series name; episodes add their episode title below. */
    val showTitle: String get() = if (isEpisode) grandparentTitle ?: title else title
    val episodeLine: String?
        get() {
            if (!isEpisode) return year?.toString()
            val code = listOfNotNull(parentIndex?.let { "S$it" }, index?.let { "E$it" }).joinToString("")
            val name = if (title == grandparentTitle) null else title
            return listOfNotNull(code.ifEmpty { null }, name).joinToString(" · ").ifEmpty { null }
        }
    val backdrop: String? get() = art ?: grandparentArt ?: thumb
    val poster: String? get() = grandparentThumb ?: thumb

    fun isOnAir(at: Long = nowSeconds()) = beginsAt <= at && at < endsAt
    fun progress(at: Long = nowSeconds()): Float {
        val total = endsAt - beginsAt
        return if (total <= 0) 0f else ((at - beginsAt).toFloat() / total).coerceIn(0f, 1f)
    }
    val timeRange: String get() = LiveFmt.timeRange(beginsAt, endsAt)

    companion object {
        /** A program's metadata can list several airings (one per Media); each becomes a LiveAiring. */
        fun all(o: JsonObject): List<LiveAiring> = o.objects("Media").mapNotNull { m ->
            val b = m.long("beginsAt") ?: return@mapNotNull null
            val e = m.long("endsAt") ?: return@mapNotNull null
            val ch = m.str("channelIdentifier") ?: return@mapNotNull null
            LiveAiring(
                ratingKey = o.str("ratingKey") ?: "", key = o.str("key"), guid = o.str("guid"), grandparentGuid = o.str("grandparentGuid"),
                type = o.str("type"), title = o.str("title") ?: "", grandparentTitle = o.str("grandparentTitle"), summary = o.str("summary"),
                contentRating = o.str("contentRating"), year = o.int("year"), index = o.int("index"), parentIndex = o.int("parentIndex"),
                art = o.str("art"), thumb = o.str("thumb"), grandparentThumb = o.str("grandparentThumb"), grandparentArt = o.str("grandparentArt"),
                genres = o.objects("Genre").mapNotNull { it.str("tag") }, beginsAt = b, endsAt = e, channelID = ch,
                channelTitle = m.str("channelTitle"), channelNumber = m.str("channelVcn"), channelThumb = m.str("channelThumb"),
                isPremiere = m.str("premiere") == "1", resolution = m.str("videoResolution"),
            )
        }

        fun list(text: String): List<LiveAiring> =
            parseObject(text)?.obj("MediaContainer")?.objects("Metadata")?.flatMap(::all) ?: emptyList()
    }
}

// MARK: - Recordings

/** A recording rule ("This Episode" or "All Episodes" of a show). */
data class LiveSubscription(
    val id: String, val type: Int, val title: String, val airingsType: String?, val itemTitle: String, val itemThumb: String?,
    val guid: String?, val settings: Map<String, String>, val upcoming: List<ScheduledRecording>,
) {
    /** 4 = one episode/airing, 2 = series, 1 = movie. */
    val isSeries get() = type == 2

    companion object {
        fun from(o: JsonObject): LiveSubscription {
            val item = o.objects("Directory").firstOrNull() ?: o.objects("Video").firstOrNull()
            val title = o.str("title") ?: ""
            val settings = linkedMapOf<String, String>()
            o.objects("Setting").forEach { s -> val id = s.str("id") ?: ""; if (id !in settings) settings[id] = s.str("value") ?: "" }
            return LiveSubscription(
                id = o.str("key") ?: "", type = o.int("type") ?: 0, title = title, airingsType = o.str("airingsType"),
                itemTitle = item?.str("title") ?: title, itemThumb = item?.str("thumb"), guid = item?.str("guid"),
                settings = settings, upcoming = o.objects("MediaGrabOperation").map(ScheduledRecording::from),
            )
        }
    }
}

/** One airing the server will record (or is recording). */
data class ScheduledRecording(val id: String, val subscriptionID: String?, val status: String, val airing: LiveAiring?, val percent: Double?) {
    val isRecording get() = status == "inprogress"

    companion object {
        fun from(o: JsonObject) = ScheduledRecording(
            id = o.str("id") ?: UUID.randomUUID().toString(), subscriptionID = o.str("mediaSubscriptionID"),
            status = o.str("status") ?: "scheduled", percent = o.dbl("percent"),
            airing = o.objects("Metadata").firstOrNull()?.let { LiveAiring.all(it).firstOrNull() },
        )
    }
}

/** Options the server offers for recording a program ("This Episode", "All Episodes"). */
data class RecordingOption(
    val type: Int, val title: String, val parameters: String, val targetLibrarySectionID: String?,
    val targetSectionLocationID: String?, val settings: List<Setting>,
) {
    data class Setting(val id: String, val value: String, val choices: List<Pair<String, String>>)

    val isSeries get() = type == 2
    fun setting(id: String) = settings.firstOrNull { it.id == id }

    companion object {
        fun from(o: JsonObject) = RecordingOption(
            type = o.int("type") ?: 0, title = o.str("title") ?: "", parameters = o.str("parameters") ?: "",
            targetLibrarySectionID = o.str("targetLibrarySectionID"), targetSectionLocationID = o.str("targetSectionLocationID"),
            settings = o.objects("Setting").map { s ->
                Setting(s.str("id") ?: "", s.str("value") ?: "", (s.str("enumValues") ?: "").split("|").mapNotNull { pair ->
                    val parts = pair.split(":", limit = 2)
                    if (parts.size == 2) parts[0] to Uri.decode(parts[1]) else null
                })
            },
        )
    }
}

/** Result of tuning a channel: the live session to stream. */
data class LiveSession(val path: String, val ratingKey: String, val airing: LiveAiring?) {
    companion object {
        /** A response without a grab operation means no tuner could take the channel (busy, or no signal). */
        fun parseTune(text: String): LiveSession {
            val mc = parseObject(text)?.obj("MediaContainer") ?: throw PlexError.InvalidResponse
            val meta = mc.objects("MediaSubscription").firstOrNull()?.objects("MediaGrabOperation")?.firstOrNull()?.objects("Metadata")?.firstOrNull()
            val key = meta?.str("key") ?: throw PlexError.Unsupported(mc.str("message") ?: "Couldn't tune this channel.")
            return LiveSession(key, meta.str("ratingKey") ?: key, LiveAiring.all(meta).firstOrNull())
        }
    }
}

// MARK: - API

private suspend fun PlexServerApi.objects(path: String, key: String, query: List<Pair<String, String>> = emptyList(),
                                          method: String = "GET", timeout: Long = 20): List<JsonObject> {
    val body = data(path, query, method, timeoutSeconds = timeout).body
    return parseObject(body)?.obj("MediaContainer")?.objects(key) ?: emptyList()
}

suspend fun PlexServerApi.liveDVRs(): List<LiveDVR> {
    // Live TV here is Plex's DVR; a Jellyfin server has no Live TV tab.
    if (isJellyfin) return emptyList()
    return objects("/livetv/dvrs", "Dvr").map(LiveDVR::from)
}

suspend fun PlexServerApi.liveChannels(epg: String): List<LiveChannel> =
    objects("/$epg/lineups/dvr/channels", "Channel").map(LiveChannel::from).sortedWith(LiveChannel.order)

/** Guide entries overlapping [from, to). */
suspend fun PlexServerApi.liveGrid(epg: String, from: Long, to: Long): List<LiveAiring> =
    LiveAiring.list(data("/$epg/grid", listOf("type" to "1,4", "endsAt>" to "$from", "beginsAt<" to "$to"), timeoutSeconds = 40).body)

/** Every upcoming airing of a program (for "Other Airings"). */
suspend fun PlexServerApi.liveProgram(key: String): List<LiveAiring> = LiveAiring.list(data(key).body)

/** Starts a live stream on a free tuner. */
suspend fun PlexServerApi.tune(dvr: String, channel: String): LiveSession =
    LiveSession.parseTune(data("/livetv/dvrs/$dvr/channels/$channel/tune", method = "POST", timeoutSeconds = 30).body)

suspend fun PlexServerApi.recordingRules(): List<LiveSubscription> =
    objects("/media/subscriptions", "MediaSubscription", listOf("includeGrabs" to "1")).map(LiveSubscription::from)

suspend fun PlexServerApi.scheduledRecordings(): List<ScheduledRecording> =
    objects("/media/subscriptions/scheduled", "MediaGrabOperation").map(ScheduledRecording::from)

suspend fun PlexServerApi.recordingOptions(guid: String): List<RecordingOption> =
    objects("/media/subscriptions/template", "SubscriptionTemplate", listOf("guid" to guid))
        .firstOrNull()?.objects("MediaSubscription")?.map(RecordingOption::from) ?: emptyList()

/** Creates a recording rule from a template option, with setting overrides. */
suspend fun PlexServerApi.createRecording(option: RecordingOption, prefs: Map<String, String>, locationID: String?) {
    val items = mutableListOf<Pair<String, String>>()
    option.parameters.split("&").filter { it.isNotEmpty() }.forEach {
        val kv = it.split("=", limit = 2)
        items += Uri.decode(kv[0]) to Uri.decode(kv.getOrElse(1) { "" })
    }
    option.targetLibrarySectionID?.let { items += "targetLibrarySectionID" to it }
    (option.targetSectionLocationID ?: locationID)?.let { items += "targetSectionLocationID" to it }
    items += "includeGrabs" to "1"
    items += "type" to "${option.type}"
    val merged = linkedMapOf<String, String>()
    option.settings.forEach { if (it.id !in merged) merged[it.id] = it.value }
    merged.putAll(prefs)
    merged.toSortedMap().forEach { (k, v) -> items += "prefs[$k]" to v }
    data("/media/subscriptions", items, "POST", timeoutSeconds = 30)
}

suspend fun PlexServerApi.updateRecording(id: String, prefs: Map<String, String>) {
    data("/media/subscriptions/$id", prefs.map { (k, v) -> "prefs[$k]" to v }, "PUT")
}

suspend fun PlexServerApi.deleteRecording(id: String) {
    data("/media/subscriptions/$id", method = "DELETE")
}

/** First folder of a library section (new recordings are filed there). */
suspend fun PlexServerApi.sectionLocationID(sectionID: String): String? = runCatching {
    val mc = parseObject(data("/library/sections/$sectionID").body)?.obj("MediaContainer") ?: return null
    mc.objects("Location").firstOrNull()?.str("id") ?: mc.objects("Directory").firstOrNull()?.objects("Location")?.firstOrNull()?.str("id")
}.getOrNull()

/** A library show matching a guide show (to set up downloads for its recordings). */
suspend fun PlexServerApi.libraryShow(guid: String): PlexMetadata? =
    runCatching { container("/library/all", listOf("guid" to guid, "type" to "2")).metadata.firstOrNull() }.getOrNull()

/** Prepares the server's conversion for `liveStreamUrl` (must precede the stream request). */
suspend fun PlexServerApi.liveDecision(streamUrl: String) {
    val url = streamUrl.replaceFirst("start.m3u8", "decision")
    val r = Http.send(url, headers = PlexClient.headers(token), timeoutSeconds = 30)
    if (r.code !in 200..299) throw PlexError.Http(r.code, r.body)
    // 1xxx = OK; 2xxx/3xxx/4xxx = the server can't convert this right now.
    val mc = parseObject(r.body)?.obj("MediaContainer")
    val code = mc?.int("generalDecisionCode")
    if (code != null && code >= 2000) throw PlexError.Unsupported(mc.str("generalDecisionText") ?: "Your server can't convert this channel right now.")
}

sealed class LivePlaylistState {
    object Ready : LivePlaylistState()
    data class Variant(val path: String) : LivePlaylistState()
    object Waiting : LivePlaylistState()
    object Invalid : LivePlaylistState()
}

fun livePlaylistState(playlist: String): LivePlaylistState {
    val lines = playlist.lines().map { it.trim() }.filter { it.isNotEmpty() }
    if (lines.firstOrNull() != "#EXTM3U") return LivePlaylistState.Invalid
    var pending: LivePlaylistState? = null
    for (line in lines.drop(1)) {
        when {
            line.startsWith("#EXT-X-STREAM-INF:") -> pending = LivePlaylistState.Variant("")
            line.startsWith("#EXTINF:") -> pending = LivePlaylistState.Ready
            !line.startsWith("#") && pending != null -> return if (pending == LivePlaylistState.Ready) LivePlaylistState.Ready else LivePlaylistState.Variant(line)
        }
    }
    return LivePlaylistState.Waiting
}

/** Waits until the converted stream has its first segment, so the player doesn't give up while the server warms up. */
suspend fun waitForLiveSegments(streamUrl: String, timeoutSeconds: Long = 30) {
    val done = withTimeoutOrNull(timeoutSeconds * 1000) {
        var playlistUrl = streamUrl
        while (true) {
            val r = try { Http.send(playlistUrl, headers = mapOf("Cache-Control" to "no-cache"), timeoutSeconds = 10) }
                catch (e: CancellationException) { throw e } catch (e: Exception) { null }
            if (r != null && r.code == 200) {
                when (val state = livePlaylistState(r.body)) {
                    LivePlaylistState.Ready -> return@withTimeoutOrNull true
                    is LivePlaylistState.Variant -> {
                        val next = java.net.URI(playlistUrl).resolve(state.path).toString()
                        if (next == playlistUrl) throw PlexError.InvalidResponse
                        playlistUrl = next
                        continue
                    }
                    LivePlaylistState.Waiting -> {}
                    LivePlaylistState.Invalid -> throw PlexError.InvalidResponse
                }
            } else if (r != null && r.code !in setOf(404, 503)) throw PlexError.Http(r.code, r.body)
            delay(700)
        }
        @Suppress("UNREACHABLE_CODE") true
    }
    if (done == null) throw PlexError.Unsupported("Your server didn't start the channel in time. Try again or choose a lower streaming quality.")
}

/** HLS stream of a live session, converted for this device. */
fun PlexServerApi.liveStreamUrl(session: LiveSession, sessionID: String, quality: StreamingQuality, isLocal: Boolean): String {
    val q = linkedMapOf(
        "path" to session.path, "mediaIndex" to "0", "partIndex" to "0", "protocol" to "hls", "directPlay" to "0",
        "directStream" to if (quality == StreamingQuality.ORIGINAL) "1" else "0", "directStreamAudio" to "1",
        "subtitles" to "none", "location" to if (isLocal) "lan" else "wan", "session" to sessionID,
        "X-Plex-Session-Identifier" to sessionID, "X-Plex-Client-Profile-Extra" to PlaybackDecider.streamingProfile(),
        "autoAdjustQuality" to "0",
    )
    // Broadcasts are 1080i MPEG-2: always re-encoded, so cap at 1080p unless the user chose lower.
    val bitrate = quality.bitrate ?: 8_000
    q["maxVideoBitrate"] = "$bitrate"; q["videoBitrate"] = "$bitrate"; q["videoResolution"] = quality.resolution; q["videoQuality"] = "100"
    quality.lowVideoAudioBitrate?.let { a ->
        q["directStreamAudio"] = "0"; q["maxAudioBitrate"] = "$a"; q["audioBitrate"] = "$a"; q["maxAudioChannels"] = "2"
    }
    return url("/video/:/transcode/universal/start.m3u8", q.toList() + PlexClient.queryItems(token))
}

// MARK: - Categories

/** Program categories for filtering the guide, from each listing's genres and type. */
enum class GuideCategory(val title: String) {
    MOVIES("Movies"), SPORTS("Sports"), NEWS("News"), KIDS("Kids"), SERIES("Series");

    fun matches(a: LiveAiring): Boolean {
        val genres = a.genres.map { it.lowercase() }
        fun has(words: List<String>) = genres.any { g -> words.any { g.contains(it) } }
        return when (this) {
            MOVIES -> a.isMovie
            SPORTS -> has(listOf("sport", "football", "basketball", "baseball", "soccer", "hockey", "golf", "tennis", "racing", "wrestling", "boxing"))
            NEWS -> has(listOf("news", "weather", "public affairs"))
            KIDS -> has(listOf("children", "kids", "animation", "family", "cartoon"))
            SERIES -> a.isEpisode && !has(listOf("news", "sport"))
        }
    }
}

/** Half-open broadcast intervals: adjacent recordings don't compete for a tuner. */
object RecordingConflict {
    fun hasConflict(airing: LiveAiring, scheduled: List<LiveAiring>, tuners: Int): Boolean {
        if (tuners <= 0) return false
        val seen = mutableSetOf<String>()
        val overlaps = scheduled.filter { it.id != airing.id && seen.add(it.id) && it.beginsAt < airing.endsAt && it.endsAt > airing.beginsAt }
        val points = listOf(airing.beginsAt) + overlaps.map { it.beginsAt }.filter { it >= airing.beginsAt }
        return points.any { t -> overlaps.count { it.beginsAt <= t && t < it.endsAt } >= tuners }
    }
}

fun nowSeconds() = System.currentTimeMillis() / 1000

object LiveFmt {
    fun time(sec: Long): String = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(sec * 1000))
    fun timeRange(a: Long, b: Long) = "${time(a)} – ${time(b)}"
    /** "1 hr 5 min", "25 min". */
    fun minutes(m: Int): String {
        val n = m.coerceAtLeast(0)
        return if (n >= 60) "${n / 60} hr" + if (n % 60 > 0) " ${n % 60} min" else "" else "$n min"
    }
    /** Ruler label: weekday at the first column and at midnight. */
    fun ruler(sec: Long, first: Boolean): String {
        val c = Calendar.getInstance().apply { timeInMillis = sec * 1000 }
        val midnight = c.get(Calendar.HOUR_OF_DAY) == 0 && c.get(Calendar.MINUTE) == 0
        return if (first || midnight) java.text.SimpleDateFormat("EEE ", java.util.Locale.getDefault()).format(c.time) + time(sec) else time(sec)
    }
}
