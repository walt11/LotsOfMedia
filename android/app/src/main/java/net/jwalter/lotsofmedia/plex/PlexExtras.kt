package net.jwalter.lotsofmedia.plex

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

// MARK: Playlist editing (follows the PlexAPI playlist and poster implementations)

suspend fun PlexServerApi.renamePlaylist(id: String, title: String) {
    val name = title.trim()
    if (name.isEmpty()) throw PlexError.Unsupported("Enter a playlist name.")
    data("/playlists/$id", listOf("title" to name), "PUT")
}

suspend fun PlexServerApi.removePlaylistEntry(playlist: String, entryID: String) {
    data("/playlists/$playlist/items/$entryID", method = "DELETE")
}

suspend fun PlexServerApi.movePlaylistEntry(playlist: String, entryID: String, after: String?) {
    data("/playlists/$playlist/items/$entryID/move", after?.let { listOf("after" to it) } ?: emptyList(), "PUT")
}

suspend fun PlexServerApi.deletePlaylist(id: String) {
    data("/playlists/$id", method = "DELETE")
}

private suspend fun PlexServerApi.playlistPosters(id: String): List<String> {
    val mc = parseObject(data("/library/metadata/$id/posters").body)?.obj("MediaContainer") ?: return emptyList()
    return (mc.objects("Photo").ifEmpty { mc.objects("Metadata") }).mapNotNull { it.str("ratingKey") }
}

/** Uploads a JPEG as the playlist's poster, then selects the new poster. */
suspend fun PlexServerApi.uploadPlaylistArtwork(id: String, jpeg: ByteArray) {
    val before = playlistPosters(id).toSet()
    val code = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url(url("/library/metadata/$id/posters")).post(jpeg.toRequestBody("image/jpeg".toMediaType()))
        PlexClient.headers(token).forEach { (k, v) -> builder.header(k, v) }
        Http.withTimeout(30).newCall(builder.build()).execute().use { it.code }
    }
    if (code !in 200..299) throw PlexError.Unsupported("The server couldn't update this playlist's artwork.")
    val uploaded = playlistPosters(id).firstOrNull { it !in before }
        ?: throw PlexError.Unsupported("Artwork was uploaded, but the server did not identify the new poster. Refresh the playlist before retrying.")
    data("/library/metadata/$id/poster", listOf("url" to uploaded), "PUT")
}

// MARK: Handoff to Plex players (follows the Plex companion client implementation)

/** A Plex player that can take over playback ("Play on Another Device"). */
data class PlexPlayerTarget(val id: String, val name: String, val product: String?,
                            /** Where to send companion commands directly; null means only through the server. */
                            val baseUrl: String?, val sources: Set<String>)

/** Plex players the server knows about that can take playback (not this device). */
suspend fun PlexServerApi.playbackDevices(): List<PlexPlayerTarget> {
    if (isJellyfin) return emptyList()
    val mc = parseObject(data("/clients").body)?.obj("MediaContainer") ?: return emptyList()
    return mc.objects("Server").mapNotNull { o ->
        val id = o.str("machineIdentifier") ?: return@mapNotNull null
        val caps = (o.str("protocolCapabilities") ?: "").split(",")
        if (id.isEmpty() || id == PlexClient.identifier || "playback" !in caps) null
        else PlexPlayerTarget(id, o.str("name") ?: "Plex player", o.str("product"), null, setOf("server"))
    }
}

/**
 * Finds Plex players three ways and merges them: the local network (Plex's GDM discovery, sent
 * to each address on this subnet), players signed in to the Plex account (plex.tv resources that
 * provide "player"), and players the server knows about (`/clients`).
 */
object PlayerDiscovery {
    const val GDM_PORT = 32412

    suspend fun discover(api: PlexServerApi, accountToken: String?): List<PlexPlayerTarget> = kotlinx.coroutines.coroutineScope {
        val network = async(Dispatchers.IO) { runCatching { scanNetwork() }.getOrDefault(emptyList()) }
        val account = async { accountPlayers(accountToken) }
        val server = async { runCatching { api.playbackDevices() }.getOrDefault(emptyList()) }
        val byID = linkedMapOf<String, PlexPlayerTarget>()
        fun add(p: PlexPlayerTarget) {
            if (p.id.isEmpty() || p.id == PlexClient.identifier) return
            val existing = byID[p.id]
            byID[p.id] = if (existing == null) p else existing.copy(
                sources = existing.sources + p.sources,
                baseUrl = if (existing.baseUrl == null || "network" in p.sources) p.baseUrl ?: existing.baseUrl else existing.baseUrl,
            )
        }
        network.await().forEach(::add); account.await().forEach(::add); server.await().forEach(::add)
        byID.values.sortedBy { it.name.lowercase() }
    }

    private suspend fun accountPlayers(token: String?): List<PlexPlayerTarget> {
        if (token == null) return emptyList()
        val r = runCatching { Http.send("https://clients.plex.tv/api/v2/resources?includeHttps=1&includeRelay=0&includeIPv6=0",
            headers = PlexClient.headers(token), timeoutSeconds = 10) }.getOrNull() ?: return emptyList()
        if (r.code != 200) return emptyList()
        val list = parseElement(r.body) as? kotlinx.serialization.json.JsonArray ?: return emptyList()
        return list.mapNotNull { e ->
            val o = e as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
            if ("player" !in (o.str("provides") ?: "").split(",")) return@mapNotNull null
            val id = o.str("clientIdentifier") ?: return@mapNotNull null
            val conns = o.objects("connections")
            val local = conns.firstOrNull { it.bool("local") == true } ?: conns.firstOrNull()
            PlexPlayerTarget(id, o.str("name") ?: "Plex player", o.str("product"), local?.str("uri"), setOf("account"))
        }
    }

    /** Parses a GDM reply ("HTTP/1.0 200 OK" followed by header lines). */
    fun parseGDM(text: String, host: String): PlexPlayerTarget? {
        val fields = mutableMapOf<String, String>()
        text.lines().forEach { line ->
            val colon = line.indexOf(':')
            if (colon > 0) fields[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }
        val id = fields["resource-identifier"]?.takeIf { it.isNotEmpty() } ?: return null
        val caps = (fields["protocol-capabilities"] ?: "").split(",").filter { it.isNotEmpty() }
        // A server answering (it has no playback capability) isn't a player.
        if (fields["content-type"] == "plex/media-server" || (caps.isNotEmpty() && "playback" !in caps)) return null
        val port = fields["port"]?.toIntOrNull() ?: 32500
        return PlexPlayerTarget(id, fields["name"] ?: "Plex player", fields["product"], "http://$host:$port", setOf("network"))
    }

    /** Every other address on this device's Wi-Fi/Ethernet subnet (at most a /22, as mesh routers use). */
    private fun subnetHosts(): List<java.net.InetAddress> {
        val out = mutableListOf<java.net.InetAddress>()
        for (nif in java.net.NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()) {
            if (!nif.isUp || nif.isLoopback || !(nif.name.startsWith("wlan") || nif.name.startsWith("eth"))) continue
            for (ia in nif.interfaceAddresses) {
                val addr = ia.address as? java.net.Inet4Address ?: continue
                val prefix = ia.networkPrefixLength.toInt().coerceIn(22, 30)
                val ip = java.nio.ByteBuffer.wrap(addr.address).int.toLong() and 0xffffffffL
                val mask = (0xffffffffL shl (32 - prefix)) and 0xffffffffL
                val net = ip and mask
                val broadcast = net or (mask.inv() and 0xffffffffL)
                for (h in (net + 1) until broadcast) if (h != ip) {
                    out += java.net.InetAddress.getByAddress(byteArrayOf((h shr 24).toByte(), (h shr 16).toByte(), (h shr 8).toByte(), h.toByte()))
                }
            }
        }
        return out
    }

    private fun scanNetwork(timeoutMs: Long = 2000): List<PlexPlayerTarget> {
        val hosts = subnetHosts()
        if (hosts.isEmpty()) return emptyList()
        java.net.DatagramSocket().use { socket ->
            socket.broadcast = true
            socket.soTimeout = 200
            val message = "M-SEARCH * HTTP/1.1\r\n\r\n".toByteArray()
            // Twice, in case a reply or request is dropped.
            repeat(2) { hosts.forEach { h -> runCatching { socket.send(java.net.DatagramPacket(message, message.size, h, GDM_PORT)) } } }
            val found = mutableMapOf<String, PlexPlayerTarget>()
            val buffer = ByteArray(2048)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val packet = java.net.DatagramPacket(buffer, buffer.size)
                try { socket.receive(packet) } catch (e: java.net.SocketTimeoutException) { continue }
                val host = packet.address?.hostAddress ?: continue
                parseGDM(String(packet.data, 0, packet.length), host)?.let { found[it.id] = it }
            }
            return found.values.toList()
        }
    }
}

private fun handoffCheck(body: String) {
    val o = parseObject(body)
    val code = (o?.obj("Response") ?: o)?.int("code")
        ?: Regex("<Response[^>]*code=\"(\\d+)\"").find(body)?.groupValues?.get(1)?.toIntOrNull()
    if (code != null && code !in 200..299) throw PlexError.Unsupported("The other player rejected playback ($code). Open Plex on that device and try again.")
}

/**
 * Starts `item` on another Plex player at `offsetMs`. Sends the command straight to the player
 * when its address is known (Plex's companion protocol), else asks the server to relay it.
 */
suspend fun PlexServerApi.handoff(item: PlexMetadata, offsetMs: Long, target: PlexPlayerTarget) {
    if (!(item.kind == Kind.TRACK || item.isPlayableVideo) || item.ratingKey.isEmpty() || !item.ratingKey.all { it.isDigit() }) {
        throw PlexError.Unsupported("This item cannot be sent to a Plex player.")
    }
    val uri = java.net.URI(baseUrl)
    val scheme = uri.scheme ?: "http"
    val host = uri.host ?: throw PlexError.Unsupported("This item cannot be sent to a Plex player.")
    val port = if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80
    val machine = machineIdentifier()
    val offset = offsetMs.coerceAtLeast(0)
    val base = target.baseUrl
    if (base == null) {
        val q = listOf(
            "uri" to "server://$machine/com.plexapp.plugins.library/library/metadata/${item.ratingKey}",
            "type" to if (item.kind == Kind.TRACK) "audio" else "video", "offset" to "$offset",
            "protocol" to scheme, "address" to host, "port" to "$port", "machineIdentifier" to machine, "source" to machine,
            "shuffle" to "0", "repeat" to "0", "includeRelated" to "0", "commandID" to "${System.currentTimeMillis()}",
        )
        handoffCheck(data("/player/playback/createPlayQueue", q, headers = mapOf("X-Plex-Target-Client-Identifier" to target.id), timeoutSeconds = 15).body)
        return
    }
    // A play queue on the server, so the player gets the item and can move on from it.
    val queue = parseObject(data("/playQueues", listOf(
        "type" to if (item.kind == Kind.TRACK) "audio" else "video",
        "uri" to "server://$machine/com.plexapp.plugins.library/library/metadata/${item.ratingKey}",
        "shuffle" to "0", "repeat" to "0", "continuous" to "1"), "POST").body)?.obj("MediaContainer")?.str("playQueueID")
    // The player streams from the server itself, so it gets the server's access token (never the account's).
    val q = mutableListOf(
        "key" to "/library/metadata/${item.ratingKey}", "offset" to "$offset", "machineIdentifier" to machine,
        "address" to host, "port" to "$port", "protocol" to scheme, "type" to if (item.kind == Kind.TRACK) "music" else "video",
        "commandID" to "${System.currentTimeMillis() % 1_000_000}",
    )
    queue?.let { q += "containerKey" to "/playQueues/$it?own=1&window=200" }
    token?.let { q += "token" to it }
    val url = base.trimEnd('/') + "/player/playback/playMedia?" + q.joinToString("&") { (k, v) -> android.net.Uri.encode(k) + "=" + android.net.Uri.encode(v) }
    val r = Http.send(url, headers = PlexClient.headers(null) + ("X-Plex-Target-Client-Identifier" to target.id), timeoutSeconds = 10)
    if (r.code !in 200..299) throw PlexError.Unsupported("${target.name} didn't accept playback. Make sure Plex is open on it.")
    handoffCheck(r.body)
}

// MARK: Online subtitles

/** Subtitles the server can fetch from its providers for this item. */
suspend fun PlexServerApi.searchSubtitles(ratingKey: String, language: String, hearingImpaired: Boolean = false): List<PlexStream> =
    container("/library/metadata/$ratingKey/subtitles", listOf(
        "language" to language, "hearingImpaired" to if (hearingImpaired) "1" else "0", "forced" to "0")).streams

/** Asks the server to download a search result and attach it to the item. */
suspend fun PlexServerApi.addSubtitle(ratingKey: String, result: PlexStream) {
    val q = mutableListOf("key" to (result.key ?: ""))
    result.codec?.let { q += "codec" to it }
    (result.languageCode ?: result.language)?.let { q += "language" to it }
    result.providerTitle?.let { q += "providerTitle" to it }
    q += "hearingImpaired" to if (result.hearingImpaired == true) "1" else "0"
    q += "forced" to if (result.forced == true) "1" else "0"
    data("/library/metadata/$ratingKey/subtitles", q, "PUT", timeoutSeconds = 30)
}
