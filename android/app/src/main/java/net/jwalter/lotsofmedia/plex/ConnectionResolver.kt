package net.jwalter.lotsofmedia.plex

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Races every advertised connection for a server and picks the best one that answers. Local
 * direct connections win, then remote direct, then relay.
 */
object ConnectionResolver {
    /** How long a better (local or https) address may still answer after a worse one has. */
    const val GRACE_AFTER_FIRST_ANSWER_MS = 400L

    suspend fun resolve(server: PlexServer): String {
        val uri = findEndpoint(server)
        val current = ServerDirectory.server(server.id)
        if (current != null && current.accessToken == server.accessToken && current.connections == server.connections) {
            ServerDirectory.setEndpoint(uri, server.id)
        }
        return uri
    }

    private suspend fun findEndpoint(server: PlexServer): String {
        val candidates = server.connections.toMutableList()
        ServerDirectory.endpointUri(server.id)?.let { last ->
            if (candidates.none { it.uri == last }) candidates += PlexConnection(uri = last)
        }
        if (candidates.isEmpty()) throw PlexError.NoReachableConnection
        val preferred = candidates.firstOrNull { it.addedByUser == true }
        val lock = Mutex()
        var best: Pair<String, Int>? = null
        val done = CompletableDeferred<Unit>()
        coroutineScope {
            val jobs = candidates.map { conn ->
                launch {
                    val pinned = conn.addedByUser == true
                    val skipID = server.isManual && !server.isJellyfin && !pinned
                    val ok = probe(conn.uri, if (conn.local) 4 else 8, if (skipID) null else server.clientIdentifier, pinned)
                    if (!ok) return@launch
                    val rank = if (pinned) -1 else conn.rank
                    var firstAnswer = false
                    lock.withLock {
                        firstAnswer = best == null
                        if (best == null || rank < best!!.second) best = conn.uri to rank
                    }
                    if (rank < 0 || (preferred == null && rank <= 1)) done.complete(Unit)
                    else if (firstAnswer) launch { delay(GRACE_AFTER_FIRST_ANSWER_MS); done.complete(Unit) }
                }
            }
            val all = launch { jobs.forEach { it.join() }; done.complete(Unit) }
            done.await()
            jobs.forEach { it.cancel() }
            all.cancel()
            coroutineContext[kotlinx.coroutines.Job]?.children?.forEach { it.cancel() }
        }
        return best?.first ?: throw PlexError.NoReachableConnection
    }

    /** `/identity` needs no sign-in, so the token isn't sent to an address not yet known to be this server. */
    suspend fun probe(uri: String, timeoutSeconds: Long, expectedID: String?, requireID: Boolean = false): Boolean {
        if (expectedID != null && expectedID.startsWith(PlexServer.JELLYFIN_PREFIX)) {
            return probeJellyfin(uri, timeoutSeconds, expectedID.removePrefix(PlexServer.JELLYFIN_PREFIX))
        }
        return withTimeoutOrNull(timeoutSeconds * 1000 + 500) {
            runCatching {
                val r = Http.send(uri.trimEnd('/') + "/identity", headers = PlexClient.headers(null), timeoutSeconds = timeoutSeconds)
                if (r.code != 200) return@runCatching false
                if (expectedID == null) return@runCatching true
                val machine = PlexServerApi.decodeContainer(r.body).machineIdentifier
                machine == expectedID || (!requireID && machine == null)
            }.getOrDefault(false)
        } ?: false
    }

    /** A Jellyfin server answers its public info with its ID. */
    suspend fun probeJellyfin(uri: String, timeoutSeconds: Long, expectedID: String): Boolean = runCatching {
        val r = Http.send(uri.trimEnd('/') + "/System/Info/Public", timeoutSeconds = timeoutSeconds)
        if (r.code != 200) return@runCatching false
        val id = parseObject(r.body)?.str("Id")
        id == null || id == expectedID
    }.getOrDefault(false)

    /**
     * Private, link-local, CGNAT (Tailscale) and loopback addresses, `.local` names, and
     * `*.plex.direct` names, which spell out the server's IP.
     */
    fun looksLocal(url: String): Boolean {
        var host = runCatching { java.net.URI(url).host }.getOrNull()?.lowercase() ?: return false
        if (host == "localhost" || host.endsWith(".local")) return true
        if (host.endsWith(".plex.direct")) {
            val parts = host.substringBefore(".").split("-")
            val isV4 = parts.size == 4 && parts.all { it.toIntOrNull()?.let { n -> n in 0..255 } == true }
            host = parts.joinToString(if (isV4) "." else ":")
        }
        host = host.trim('[', ']')
        val octets = host.split(".").mapNotNull { it.toIntOrNull()?.takeIf { n -> n in 0..255 } }
        if (octets.size == 4 && host.count { it == '.' } == 3) {
            val (a, b) = octets[0] to octets[1]
            return a == 10 || a == 127 || (a == 192 && b == 168) || (a == 169 && b == 254) ||
                (a == 172 && b in 16..31) || (a == 100 && b in 64..127)
        }
        if (!host.contains(":")) return false
        return host == "::1" || host.startsWith("fc") || host.startsWith("fd") ||
            listOf("fe8", "fe9", "fea", "feb").any { host.startsWith(it) }
    }
}
