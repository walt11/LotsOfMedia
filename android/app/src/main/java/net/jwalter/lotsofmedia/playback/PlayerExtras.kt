package net.jwalter.lotsofmedia.playback

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.plex.Fmt
import net.jwalter.lotsofmedia.plex.Http
import net.jwalter.lotsofmedia.plex.Kind
import net.jwalter.lotsofmedia.plex.PlexClient
import net.jwalter.lotsofmedia.plex.PlexMetadata
import net.jwalter.lotsofmedia.plex.PlexPart
import net.jwalter.lotsofmedia.plex.PlexServerApi
import net.jwalter.lotsofmedia.plex.PlexStream
import net.jwalter.lotsofmedia.plex.ServerDirectory
import net.jwalter.lotsofmedia.support.MediaPreferences
import net.jwalter.lotsofmedia.plex.int
import net.jwalter.lotsofmedia.plex.parseObject
import net.jwalter.lotsofmedia.plex.str
import net.jwalter.lotsofmedia.plex.dbl
import net.jwalter.lotsofmedia.plex.bool
import net.jwalter.lotsofmedia.plex.objects
import net.jwalter.lotsofmedia.plex.obj
import okhttp3.Request
import java.text.DateFormat
import java.util.Date

/** Which audio/subtitle streams to switch to so a video matches the remembered languages. */
object LanguagePreference {
    data class Change(val audioStreamID: Int? = null, val subtitleStreamID: Int? = null)

    /** null when the current selection already matches (or nothing matching exists). `subtitleStreamID == 0` turns subtitles off. */
    fun change(part: PlexPart?, audio: String?, subtitle: String?): Change? {
        part ?: return null
        var change = Change()
        if (audio != null && part.selectedAudio?.languageCode != audio) {
            part.audioStreams.firstOrNull { it.languageCode == audio }?.let { change = change.copy(audioStreamID = it.id) }
        }
        if (subtitle == "off") {
            if (part.selectedSubtitle != null) change = change.copy(subtitleStreamID = 0)
        } else if (subtitle != null && part.selectedSubtitle?.languageCode != subtitle) {
            val candidates = part.subtitleStreams.filter { it.languageCode == subtitle }
            // Prefer full subtitles over forced (foreign-parts-only) tracks.
            (candidates.firstOrNull { it.forced != true } ?: candidates.firstOrNull())?.let { change = change.copy(subtitleStreamID = it.id) }
        }
        return if (change == Change()) null else change
    }

    /** Mirrors the confirmed server selection on the item without another request. */
    fun applying(change: Change, item: PlexMetadata): PlexMetadata {
        val partID = item.primaryPart?.id ?: return item
        return item.copy(media = item.media.map { m ->
            m.copy(parts = m.parts.map { p ->
                if (p.id != partID) p else p.copy(streams = p.streams.map { s ->
                    when {
                        change.audioStreamID != null && s.streamType == 2 -> s.copy(selected = s.id == change.audioStreamID)
                        change.subtitleStreamID != null && s.streamType == 3 -> s.copy(selected = change.subtitleStreamID != 0 && s.id == change.subtitleStreamID)
                        else -> s
                    }
                })
            })
        })
    }

    /** Applies the remembered languages before opening media; the item is unchanged if the server doesn't answer. */
    suspend fun apply(api: PlexServerApi, item: PlexMetadata): PlexMetadata {
        val change = change(item.primaryPart, MediaPreferences.preferredAudioLanguage(), MediaPreferences.preferredSubtitleLanguage()) ?: return item
        val part = item.primaryPart ?: return item
        val ok = withTimeoutOrNull(4000) {
            runCatching { api.selectStreams(part.id, change.audioStreamID, change.subtitleStreamID) }.isSuccess
        } ?: false
        return if (ok) applying(change, item) else item
    }
}

/**
 * Thumbnails along a video's timeline, shown while scrubbing: Plex's preview thumbnails (one BIF file of JPEGs)
 * or Jellyfin's trickplay images (grids of thumbnails).
 */
class ScrubPreviews private constructor(private val api: PlexServerApi, private val bif: Bif?, private val trickplay: Trickplay?) {
    private class Bif(val frames: List<Pair<Int, IntRange>>, val data: ByteArray)

    class Trickplay(val width: Int, val height: Int, val tileWidth: Int, val tileHeight: Int, val count: Int, val intervalMs: Int,
                    val itemID: String, val sourceID: String) {
        val perTile get() = tileWidth * tileHeight

        companion object {
            /** From the part's `indexes` ("jellyfin:w:h:tw:th:count:interval:item:source"). */
            fun parse(indexes: String): Trickplay? {
                val f = indexes.split(":")
                if (f.size != 9 || f[0] != "jellyfin") return null
                val n = f.subList(1, 7).map { it.toIntOrNull() ?: return null }
                if (n[2] <= 0 || n[3] <= 0 || n[5] <= 0) return null
                return Trickplay(n[0], n[1], n[2], n[3], n[4], n[5], f[7], f[8])
            }
        }
    }

    private val images = LruCache<Int, Bitmap>(48)

    /** The thumbnail nearest `ms`. */
    suspend fun image(ms: Long): Bitmap? = withContext(Dispatchers.IO) {
        bif?.let { b ->
            val i = b.frames.indexOfLast { it.first <= ms }.takeIf { it >= 0 } ?: 0
            images.get(i)?.let { return@withContext it }
            val r = b.frames.getOrNull(i)?.second ?: return@withContext null
            BitmapFactory.decodeByteArray(b.data, r.first, r.last - r.first + 1)?.also { images.put(i, it) }
        } ?: trickplay?.let { t ->
            val n = (ms / t.intervalMs).toInt().coerceIn(0, (t.count - 1).coerceAtLeast(0))
            val tileIndex = n / t.perTile
            val tile = images.get(-1 - tileIndex) ?: run {
                val url = api.url("/Videos/${t.itemID}/Trickplay/${t.width}/$tileIndex.jpg", listOf("mediaSourceId" to t.sourceID), includeToken = true)
                fetch(url)?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }?.also { images.put(-1 - tileIndex, it) }
            } ?: return@withContext null
            val pos = n % t.perTile
            val x = pos % t.tileWidth * t.width
            val y = pos / t.tileWidth * t.height
            if (x + t.width > tile.width || y + t.height > tile.height) null else Bitmap.createBitmap(tile, x, y, t.width, t.height)
        }
    }

    private fun fetch(url: String): ByteArray? = runCatching {
        val b = Request.Builder().url(url)
        PlexClient.headers(api.token).forEach { (k, v) -> b.header(k, v) }
        Http.client.newCall(b.build()).execute().use { r -> if (r.isSuccessful) r.body?.bytes() else null }
    }.getOrNull()

    companion object {
        /** Previews for the item's chosen version, if the server made them (null otherwise). */
        suspend fun load(api: PlexServerApi, item: PlexMetadata): ScrubPreviews? = withContext(Dispatchers.IO) {
            val part = item.primaryPart ?: return@withContext null
            val indexes = part.indexes ?: return@withContext null
            if (api.isJellyfin) return@withContext Trickplay.parse(indexes)?.let { ScrubPreviews(api, null, it) }
            if (!indexes.contains("sd")) return@withContext null
            val url = api.url("/library/parts/${part.id}/indexes/sd", listOf("interval" to "10000") + PlexClient.queryItems(api.token))
            val data = ScrubPreviews(api, null, null).fetch(url) ?: return@withContext null
            val frames = parseBif(data)?.takeIf { it.isNotEmpty() } ?: return@withContext null
            ScrubPreviews(api, Bif(frames, data), null)
        }

        /** Frame offsets in a BIF file: a 64-byte header, then (timestamp, offset) pairs ending in 0xFFFFFFFF. */
        fun parseBif(data: ByteArray): List<Pair<Int, IntRange>>? {
            val magic = byteArrayOf(0x89.toByte(), 0x42, 0x49, 0x46, 0x0D, 0x0A, 0x1A, 0x0A)
            if (data.size <= 64 || !data.copyOfRange(0, 8).contentEquals(magic)) return null
            fun u32(at: Int): Long = (data[at].toLong() and 0xff) or ((data[at + 1].toLong() and 0xff) shl 8) or
                ((data[at + 2].toLong() and 0xff) shl 16) or ((data[at + 3].toLong() and 0xff) shl 24)
            val count = u32(12).toInt()
            val separation = u32(16).let { if (it == 0L) 1000L else it }
            if (count <= 0 || 64L + (count + 1L) * 8 > data.size) return null
            val out = mutableListOf<Pair<Int, IntRange>>()
            for (i in 0 until count) {
                val start = u32(64 + i * 8 + 4)
                val end = u32(64 + (i + 1) * 8 + 4)
                if (start >= end || end > data.size) continue
                val ms = u32(64 + i * 8) * separation
                if (ms > Int.MAX_VALUE) return null
                out += ms.toInt() to (start.toInt() until end.toInt())
            }
            return out
        }
    }
}

/** Everything useful for "why is this buffering / converting?", as labelled rows. */
class PlaybackDiagnostics {
    class Section(val title: String, val rows: List<Pair<String, String>>)
    val sections = mutableListOf<Section>()

    fun add(title: String, rows: List<Pair<String, String?>>) {
        val present = rows.mapNotNull { (l, v) -> v?.takeIf { it.isNotEmpty() }?.let { l to it } }
        if (present.isNotEmpty()) sections += Section(title, present)
    }

    /** Plain text for sharing. Never contains account tokens. */
    fun report(): String {
        val out = mutableListOf("LotsOfMedia playback report", DateFormat.getDateTimeInstance().format(Date()), "")
        for (s in sections) {
            out += "[${s.title}]"
            out += s.rows.map { "${it.first}: ${it.second}" }
            out += ""
        }
        return redact(out.joinToString("\n"))
    }

    companion object {
        /** Strips Plex tokens from any URL or header-like text ("X-Plex-Token=…", "token: …"). */
        fun redact(text: String): String = listOf(
            Regex("(?i)(x-plex-token=)[^&\\s\"]+"),
            Regex("(?i)(x-plex-token[\"']?\\s*[:=]\\s*[\"']?)[^&\\s\"',]+"),
            Regex("(?i)((?:^|[?&\\s])(?:api_key|apikey|token)=)[^&\\s\"]+"),
            Regex("(?i)(authToken[\"']?\\s*[:=]\\s*[\"']?)[^&\\s\"',]+"),
        ).fold(text) { s, r -> r.replace(s, "$1REDACTED") }

        /** What could make this play better, in plain words. */
        fun advice(isDownloaded: Boolean, isConverting: Boolean, incompatibilities: List<String>, qualityIsOriginal: Boolean,
                   imageSubtitle: Boolean, relay: Boolean, cellular: Boolean, stalls: Int, serverSpeed: Double?): List<String> {
            if (isDownloaded) return emptyList()
            val out = mutableListOf<String>()
            if (isConverting && incompatibilities.isEmpty() && !qualityIsOriginal) out += "Set Streaming Quality to Original to play the file as-is."
            if (imageSubtitle && isConverting) out += "Image subtitles are drawn into the picture by the server; turn them off or pick a text subtitle to avoid converting."
            if (serverSpeed != null && serverSpeed < 1) out += "Your server converts slower than real time. Turn on hardware-accelerated conversion in Plex's settings, or play the original."
            if (relay) out += "This plays through Plex Relay, which limits speed. Turning on Remote Access on your server gives a direct connection."
            if (stalls > 0 && cellular && qualityIsOriginal) out += "On cellular, a lower Streaming Quality can stop the pauses."
            else if (stalls > 2 && !isConverting) out += "It paused to load. A lower Streaming Quality makes a smaller stream that loads faster."
            return out
        }

        @androidx.annotation.OptIn(UnstableApi::class)
        suspend fun build(item: PlexMetadata, api: PlexServerApi?, player: ExoPlayer, isDownloaded: Boolean, isConverting: Boolean,
                          transcodeSessionID: String?, qualityLabel: String, qualityIsOriginal: Boolean, stalls: Int, error: String?): PlaybackDiagnostics {
            val d = PlaybackDiagnostics()
            val media = item.primaryMedia
            val part = item.primaryPart
            val problems = media?.let { PlaybackDecider.incompatibilities(it, item.kind) }.orEmpty()
            val why = when {
                isDownloaded -> "Playing the copy saved on this device."
                isConverting && media != null -> if (problems.isEmpty()) "Converting to match the $qualityLabel quality setting or the selected subtitle."
                    else "This device can't play " + problems.joinToString(", ") + "."
                else -> "The original file plays as-is."
            }
            val mode = if (isDownloaded) "Downloaded" else if (isConverting) "Converted by server" else "Direct Play"
            d.add("Playback", listOf("Mode" to mode, "Why" to why, "Quality setting" to qualityLabel,
                "Title" to if (item.kind == Kind.EPISODE) listOfNotNull(item.grandparentTitle, item.subtitleLine).joinToString(" · ") else item.title))
            d.add("Source File", listOf(
                "Container" to (media?.container ?: part?.container)?.uppercase(),
                "Video" to listOfNotNull(media?.videoCodec?.uppercase(), media?.videoResolution?.let { if (it.all(Char::isDigit)) "${it}p" else it.uppercase() }).joinToString(" · "),
                "Audio" to (part?.selectedAudio?.label ?: media?.audioCodec?.uppercase()),
                "Subtitles" to (part?.selectedSubtitle?.label ?: "Off"),
                "Bitrate" to media?.bitrate?.let { "$it kbps" },
                "Size" to part?.size?.let(Fmt::bytes),
            ))
            val video = player.videoFormat
            val audio = player.audioFormat
            val counters = player.videoDecoderCounters
            d.add("Stream", listOf(
                "Picture" to video?.takeIf { it.width > 0 }?.let { "${it.width}×${it.height}" },
                "Video codec" to video?.sampleMimeType?.substringAfter('/'),
                "Audio codec" to audio?.sampleMimeType?.substringAfter('/')?.let { c -> audio.channelCount.takeIf { it > 0 }?.let { "$c · $it ch" } ?: c },
                "Indicated bitrate" to (video?.bitrate?.takeIf { it > 0 } ?: video?.averageBitrate?.takeIf { it > 0 })?.let { "${it / 1000} kbps" },
                "Stalls" to "$stalls",
                "Dropped frames" to counters?.droppedBufferCount?.toString(),
                "Buffered ahead" to "${player.totalBufferedDuration / 1000} s",
            ))
            val sid = api?.serverID
            val server = sid?.let { ServerDirectory.server(it) }
            val uri = sid?.let { ServerDirectory.endpointUri(it) }
            val connection = server?.connections?.firstOrNull { it.uri == uri }
            val route = if (isDownloaded) "Not needed (downloaded)" else connection?.let {
                if (it.relay) "Plex Relay (limited speed)" else if (it.local) "Local network" else "Remote (direct)"
            } ?: if (AppState.isLocalConnection) "Local network" else "Remote"
            d.add("Connection", listOf("Server" to server?.name, "Route" to route,
                "Address" to if (isDownloaded) null else uri?.let { runCatching { java.net.URI(it).host }.getOrNull() },
                "Network" to if (!AppState.isOnline) "Offline" else if (AppState.isCellular) "Cellular" else "Wi-Fi"))
            var serverSpeed: Double? = null
            if (isConverting && transcodeSessionID != null && api != null && !api.isJellyfin) {
                val session = runCatching { parseObject(api.data("/transcode/sessions", timeoutSeconds = 8).body) }.getOrNull()
                    ?.obj("MediaContainer")?.objects("TranscodeSession")?.firstOrNull { it.str("key")?.endsWith(transcodeSessionID) == true }
                if (session != null) {
                    serverSpeed = session.dbl("speed")
                    fun decision(kind: String): String? {
                        val dec = session.str("${kind}Decision") ?: return null
                        val codecs = listOfNotNull(session.str("source${kind.replaceFirstChar(Char::uppercase)}Codec")?.uppercase()?.takeIf { it.isNotEmpty() },
                            session.str("${kind}Codec")?.takeIf { it != "*" && it.isNotEmpty() }?.uppercase()).joinToString(" → ")
                        val word = when (dec) { "copy" -> "Copied"; "transcode" -> "Converted"; else -> dec.replaceFirstChar(Char::uppercase) }
                        return if (codecs.isEmpty()) word else "$word ($codecs)"
                    }
                    d.add("Server Conversion", listOf(
                        "Video" to decision("video"), "Audio" to decision("audio"),
                        "Speed" to serverSpeed?.let { String.format("%.1f× realtime", it) },
                        "Hardware" to session.bool("transcodeHwFullPipeline")?.let { if (it) "Full hardware" else if (session.bool("transcodeHwRequested") == true) "Partial" else "Software" },
                        "Throttled" to session.bool("throttled")?.let { if (it) "Yes (ahead of playback)" else "No" },
                    ))
                }
            }
            val sub = part?.selectedSubtitle
            val imageSubtitle = sub != null && (sub.codec ?: "").lowercase() !in PlexStream.TEXT_SUBTITLE_CODECS
            val tips = advice(isDownloaded, isConverting, problems, qualityIsOriginal, imageSubtitle, connection?.relay == true,
                AppState.isOnline && AppState.isCellular, stalls, serverSpeed)
            if (tips.isNotEmpty()) d.add("Improve Playback", tips.mapIndexed { i, t -> "Tip ${i + 1}" to t })
            d.add("Errors", listOf("Message" to error, "Player error" to player.playerError?.let { "${it.errorCodeName}: ${it.message}" }))
            return d
        }
    }
}
