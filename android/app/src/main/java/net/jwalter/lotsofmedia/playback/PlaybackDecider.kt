package net.jwalter.lotsofmedia.playback

import android.media.MediaCodecList
import net.jwalter.lotsofmedia.plex.Kind
import net.jwalter.lotsofmedia.plex.PlexClient
import net.jwalter.lotsofmedia.plex.PlexMedia
import net.jwalter.lotsofmedia.plex.PlexMetadata
import net.jwalter.lotsofmedia.plex.PlexServerApi

enum class StreamingQuality(val label: String, val bitrate: Int?, val resolution: String) {
    ORIGINAL("Original (Direct Play)", null, "1920x1080"),
    Q20("1080p · 20 Mbps", 20_000, "1920x1080"),
    Q12("1080p · 12 Mbps", 12_000, "1920x1080"),
    Q8("1080p · 8 Mbps", 8_000, "1920x1080"),
    Q4("720p · 4 Mbps", 4_000, "1280x720"),
    Q2("720p · 2 Mbps", 2_000, "1280x720"),
    Q1("480p · 1 Mbps", 1_000, "854x480"),
    Q05("360p · 500 kbps", 500, "640x360"),
    Q025("240p · 250 kbps", 250, "426x240"),
    Q015("144p · 150 kbps", 150, "256x144");

    val lowVideoAudioBitrate: Int? get() = if ((bitrate ?: Int.MAX_VALUE) <= 500) 64 else null

    val lowerForStall: StreamingQuality
        get() = when (this) {
            ORIGINAL, Q20, Q12, Q8 -> Q4
            Q4, Q2 -> Q1
            Q1 -> Q05
            Q05 -> Q025
            Q025, Q015 -> Q015
        }

    companion object {
        val cellularCap = Q4
        fun limited(selected: StreamingQuality, cap: StreamingQuality) =
            if ((selected.bitrate ?: Int.MAX_VALUE) > (cap.bitrate ?: Int.MAX_VALUE)) cap else selected
    }
}

/** Playback speeds offered for video. */
val VIDEO_SPEEDS = listOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 3f, 4f)

/** Whether a file plays on this device as it is (ExoPlayer), or the server converts it. */
object PlaybackDecider {
    val videoContainers = setOf("mp4", "m4v", "mov", "mkv", "matroska", "webm", "mpegts", "ts", "3gp")
    val audioContainers = setOf("mp3", "m4a", "mp4", "aac", "flac", "wav", "ogg", "opus", "webm", "mka", "matroska")
    private val textSubtitleCodecs = setOf("srt", "subrip", "ass", "ssa", "vtt", "webvtt", "mov_text", "tx3g", "ttml")

    private val decoders: Set<String> by lazy {
        runCatching {
            MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.filter { !it.isEncoder }.flatMap { it.supportedTypes.toList() }
                .map { it.lowercase() }.toSet()
        }.getOrDefault(emptySet())
    }

    private fun hasDecoder(mime: String) = decoders.isEmpty() || mime in decoders

    fun isVideoCodecSupported(codec: String): Boolean = when (codec.lowercase()) {
        "h264", "avc" -> true
        "hevc", "h265" -> hasDecoder("video/hevc")
        "vp9" -> hasDecoder("video/x-vnd.on2.vp9")
        "vp8" -> hasDecoder("video/x-vnd.on2.vp8")
        "av1" -> hasDecoder("video/av01")
        "mpeg4" -> hasDecoder("video/mp4v-es")
        "mpeg2video" -> hasDecoder("video/mpeg2")
        else -> false
    }

    fun isAudioCodecSupported(codec: String): Boolean {
        val c = codec.lowercase()
        if (c.startsWith("pcm")) return true
        return when (c) {
            "aac", "mp3", "flac", "opus", "vorbis", "alac", "mp2" -> true
            "ac3" -> hasDecoder("audio/ac3")
            "eac3" -> hasDecoder("audio/eac3")
            "dca", "dts" -> hasDecoder("audio/vnd.dts")
            "truehd" -> hasDecoder("audio/true-hd")
            else -> false
        }
    }

    /** What this device can't play about the media, in plain words. Empty means it plays as-is. */
    fun incompatibilities(media: PlexMedia, kind: Kind): List<String> {
        val container = (media.container ?: media.parts.firstOrNull()?.container ?: "").lowercase()
        val problems = mutableListOf<String>()
        val audio = media.parts.firstOrNull()?.selectedAudio?.codec ?: media.audioCodec
        if (kind == Kind.TRACK) {
            if (container.isNotEmpty() && container !in audioContainers) problems += "${displayName(container)} audio files"
            if (audio != null && !isAudioCodecSupported(audio)) problems += "${displayName(audio)} audio"
            if (media.parts.size > 1) problems += "files split into parts"
            return problems
        }
        if (container !in videoContainers) problems += "${displayName(container.ifEmpty { "this" })} files"
        media.videoCodec?.let { if (!isVideoCodecSupported(it)) problems += "${displayName(it)} video" }
        if (audio != null && !isAudioCodecSupported(audio)) problems += "${displayName(audio)} audio"
        if (media.parts.size > 1) problems += "files split into parts"
        return problems
    }

    fun canPlayOnDevice(media: PlexMedia, kind: Kind) = incompatibilities(media, kind).isEmpty()

    private fun displayName(codec: String) = when (codec) {
        "dca", "dts", "dts-hd" -> "DTS"
        "truehd" -> "Dolby TrueHD"
        "vc1" -> "VC-1"
        "mpeg2video" -> "MPEG-2"
        "mpeg1video" -> "MPEG-1"
        "msmpeg4", "msmpeg4v2", "msmpeg4v3", "divx", "xvid" -> "DivX/Xvid"
        "wmv3", "wmv2" -> "WMV"
        "wmapro", "wmav2" -> "WMA"
        "av1" -> "AV1"
        "opus", "vorbis" -> codec.replaceFirstChar { it.uppercase() }
        "this" -> "these"
        else -> codec.uppercase()
    }

    /** Direct play needs playable media, the Original quality setting and a subtitle the player can draw. */
    fun shouldDirectPlay(item: PlexMetadata, quality: StreamingQuality): Boolean {
        if (quality != StreamingQuality.ORIGINAL) return false
        val media = item.primaryMedia ?: return false
        if (media.parts.size != 1 || !canPlayOnDevice(media, item.kind)) return false
        val sub = media.parts.first().selectedSubtitle
        if (sub != null && !sub.isSidecarText) {
            // Image subtitles (PGS, VobSub) in MKV are drawn by ExoPlayer too; others are burned in.
            val codec = sub.codec?.lowercase()
            if (codec != null && codec !in textSubtitleCodecs && codec !in setOf("pgs", "hdmv_pgs_subtitle", "dvd_subtitle", "vobsub", "dvb_subtitle")) return false
        }
        return true
    }

    fun streamingProfile(): String = listOf(
        "add-transcode-target(type=videoProfile&context=streaming&protocol=hls&container=mpegts&videoCodec=h264&audioCodec=aac,ac3,eac3)",
        "add-transcode-target(type=musicProfile&context=streaming&protocol=hls&container=mpegts&audioCodec=aac,mp3)",
    ).joinToString("+")

    fun transcodeUrl(api: PlexServerApi, item: PlexMetadata, quality: StreamingQuality, sessionID: String, isLocal: Boolean,
                     music: Boolean = false, musicBitrate: Int = 0, burnSubtitleID: Int? = null, isCellular: Boolean = false,
                     offsetMs: Long = 0): String {
        if (api.isJellyfin) return net.jwalter.lotsofmedia.plex.JellyfinBridge.transcodeUrl(api, item, quality, sessionID, music, musicBitrate, burnSubtitleID)
        val mediaIndex = item.media.indexOfFirst { it.id == item.primaryMedia?.id }.coerceAtLeast(0)
        val q = linkedMapOf(
            "path" to "/library/metadata/${item.ratingKey}",
            "mediaIndex" to "$mediaIndex",
            "partIndex" to "0",
            "protocol" to "hls",
            "fastSeek" to "1",
            "directPlay" to "0",
            "directStream" to "1",
            "directStreamAudio" to "1",
            "copyts" to "1",
            "subtitles" to if (burnSubtitleID == null) "none" else "burn",
            "subtitleSize" to "100",
            "audioBoost" to "100",
            "location" to if (isCellular) "cellular" else if (isLocal) "lan" else "wan",
            "session" to sessionID,
            "X-Plex-Session-Identifier" to sessionID,
            "X-Plex-Client-Profile-Extra" to streamingProfile(),
            "autoAdjustQuality" to "0",
        )
        if (offsetMs > 0) q["offset"] = "${offsetMs / 1000}"
        if (music && musicBitrate > 0) {
            q["directStream"] = "0"; q["directStreamAudio"] = "0"
            q["musicBitrate"] = "$musicBitrate"; q["audioBitrate"] = "$musicBitrate"; q["maxAudioBitrate"] = "$musicBitrate"
        }
        val bitrate = quality.bitrate
        if (bitrate != null) {
            if (!music) {
                q["directStream"] = "0"
                quality.lowVideoAudioBitrate?.let { a ->
                    q["directStreamAudio"] = "0"; q["maxAudioBitrate"] = "$a"; q["audioBitrate"] = "$a"; q["maxAudioChannels"] = "2"
                }
            }
            q["maxVideoBitrate"] = "$bitrate"; q["videoBitrate"] = "$bitrate"; q["videoResolution"] = quality.resolution; q["videoQuality"] = "100"
        } else {
            q["maxVideoBitrate"] = "200000"; q["videoQuality"] = "100"
        }
        burnSubtitleID?.let { q["subtitleStreamID"] = "$it" }
        val path = if (music) "/music/:/transcode/universal/start.m3u8" else "/video/:/transcode/universal/start.m3u8"
        return api.url(path, q.toList() + PlexClient.queryItems(api.token))
    }

    fun directUrl(api: PlexServerApi, item: PlexMetadata): String? {
        val key = item.primaryPart?.key ?: return null
        return api.url(key, PlexClient.queryItems(api.token))
    }
}
