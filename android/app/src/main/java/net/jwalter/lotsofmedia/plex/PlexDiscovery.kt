package net.jwalter.lotsofmedia.plex

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.jwalter.lotsofmedia.plex.Http.await
import okhttp3.Request
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * Collect only addresses associated with a Plex server. Tailscale does not carry Plex's LAN
 * discovery broadcasts. Never enumerate the shared subnet.
 */
object PlexDiscovery {
    data class Match(val name: String, val url: String, val serverID: String) { val id get() = url }

    fun isDeviceIP(host: String): Boolean {
        val parts = host.split(".")
        if (parts.size != 4 || parts[0] != "100") return false
        if (parts.any { p -> p.toIntOrNull()?.let { it in 0..255 && it.toString() == p } != true }) return false
        if (parts[1].toInt() !in 64..127) return false
        // Tailscale reserves internal services, Quad100, tshello and ChromeOS.
        return !host.startsWith("100.100.0.") && !host.startsWith("100.100.100.") &&
            !host.startsWith("100.115.92.") && !host.startsWith("100.115.93.") && host != "100.101.102.103"
    }

    private fun numericHost(raw: String): String? {
        if (isDeviceIP(raw)) return raw
        if (!raw.lowercase().endsWith(".plex.direct")) return null
        val ip = raw.substringBefore(".").replace("-", ".")
        return if (isDeviceIP(ip)) ip else null
    }

    private fun deviceName(name: String): String? {
        val normalized = name.lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }.joinToString("-")
        return if (normalized.length in 1..63 && normalized.any { it.isLetter() }) normalized else null
    }

    private suspend fun candidates(server: PlexServer, lookup: suspend (String) -> String?): List<String> {
        val urls = mutableListOf<String>()
        val names = mutableListOf<String>()
        fun include(ip: String, port: Int) {
            if (!isDeviceIP(ip) || port !in 1..65535) return
            val url = "http://$ip:$port"
            if (url !in urls) urls += url
        }
        var defaultPort = 32400
        for (c in server.connections.filter { !it.relay }) {
            val base = runCatching { URI(c.uri) }.getOrNull()
            val port = base?.port?.takeIf { it != -1 } ?: c.port ?: 32400
            if (c.local && port in 1..65535) defaultPort = port
            val host = base?.host?.lowercase() ?: ""
            if (isDeviceIP(host)) {
                runCatching { PlexRoute.baseUrl(c.uri) }.getOrNull()?.let { if (it !in urls) urls += it }
            } else {
                val ip = numericHost(host) ?: c.address?.let(::numericHost)
                if (ip != null) include(ip, port)
                else if (host.endsWith(".ts.net") && base?.scheme == "http") { names += host; defaultPort = port }
            }
        }
        // Don't send private server names through DNS if Plex already gave us an IP.
        if (urls.isEmpty()) {
            if (server.owned) deviceName(server.name)?.let { names += it }
            for (name in names.take(3)) {
                val ip = lookup(name)
                if (ip != null && isDeviceIP(ip)) { include(ip, defaultPort); break }
            }
        }
        return urls
    }

    private val probeClient by lazy {
        PlexRoute.directOnly.newBuilder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(3, TimeUnit.SECONDS).build()
    }

    /** The device list is advisory: only verified account matches are shown as Plex servers. */
    suspend fun scan(servers: List<PlexServer>, lookup: suspend (String) -> String? = ::resolve, onMatch: suspend (Match) -> Unit) {
        val seen = mutableSetOf<String>()
        withTimeoutOrNull(9_000) {
            coroutineScope {
                val limit = Semaphore(4)
                servers.filter { !it.isJellyfin }.map { server ->
                    async {
                        limit.withPermit {
                            for (url in candidates(server, lookup)) {
                                val ok = runCatching {
                                    withContext(Dispatchers.IO) {
                                        probeClient.newCall(Request.Builder().url("$url/identity").header("Accept", "application/json").build())
                                            .await().use { r -> r.code == 200 && PlexServerApi.decodeContainer(r.body?.string() ?: "").machineIdentifier == server.id }
                                    }
                                }.getOrDefault(false)
                                if (ok && server.id.isNotEmpty()) {
                                    val m = Match(server.name, url, server.id)
                                    if (seen.add(m.id)) withContext(Dispatchers.Main) { onMatch(m) }
                                }
                            }
                        }
                    }
                }.awaitAll()
            }
        }
    }

    /** User-entered MagicDNS names use the numeric route for HTTP; HTTPS names stay for certificates. */
    suspend fun addressForEntry(raw: String, lookup: suspend (String) -> String? = ::resolve): String {
        val url = PlexRoute.baseUrl(raw)
        val uri = URI(url)
        val host = uri.host?.lowercase() ?: return url
        if (uri.scheme != "http" || !(host.endsWith(".ts.net") || (!host.contains(".") && !host.contains(":") && host != "localhost"))) return url
        val ip = lookup(host)
        if (ip != null && isDeviceIP(ip)) return "http://$ip:${uri.port}${uri.rawPath ?: ""}"
        if (host.endsWith(".ts.net")) throw PlexError.Unsupported("Check the Tailscale connection and the device’s MagicDNS name.")
        return url
    }

    /** The system resolves short names through its VPN search domains; slow answers are dropped. */
    suspend fun resolve(host: String): String? = withTimeoutOrNull(2_000) {
        withContext(Dispatchers.IO) {
            runCatching { InetAddress.getAllByName(host).filterIsInstance<Inet4Address>().map { it.hostAddress }.firstOrNull { isDeviceIP(it ?: "") } }.getOrNull()
        }
    }
}
