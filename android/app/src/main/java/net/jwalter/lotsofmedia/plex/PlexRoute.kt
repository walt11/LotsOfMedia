package net.jwalter.lotsofmedia.plex

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.net.URI
import java.util.concurrent.TimeUnit
import net.jwalter.lotsofmedia.plex.Http.await

/**
 * A numeric address in the shared IPv4 range is not proof that a VPN is running. Only remember it
 * after Plex identifies itself and returns a live library response.
 */
class PlexRoute(val server: PlexServer, val api: PlexServerApi, val sections: List<PlexDirectory>) {
    companion object {
        /** A numeric Tailscale route must answer directly; redirects aren't followed. */
        val directOnly = Http.client.newBuilder().followRedirects(false).followSslRedirects(false)
            .connectTimeout(10, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).build()

        fun isTailscaleIP(host: String?): Boolean {
            val parts = host?.split(".") ?: return false
            if (parts.size != 4 || parts.any { p -> p.toIntOrNull()?.let { it in 0..255 } != true }) return false
            return parts[0] == "100" && parts[1].toInt() in 64..127
        }

        /** Whether what the user typed or chose is a Tailscale address or MagicDNS name. */
        fun isTailscaleEntry(address: String): Boolean {
            val url = runCatching { baseUrl(address) }.getOrNull() ?: return false
            val host = URI(url).host ?: return false
            return isTailscaleIP(host) || host.lowercase().endsWith(".ts.net")
        }

        /**
         * A full web address typed without a port means the web's own port (a reverse proxy), not
         * Plex's 32400. Plain HTTP to an IP, a short name or a MagicDNS name still means Plex itself.
         */
        fun keepingWebPort(address: String): String {
            val raw = address.trim()
            val uri = runCatching { URI(raw) }.getOrNull() ?: return address
            val host = uri.host?.lowercase()
            if (uri.port != -1 || host.isNullOrEmpty()) return address
            val port = when (uri.scheme?.lowercase()) {
                "https" -> 443
                "http" -> if (host.contains(".") && host.any { it.isLetter() } && !host.contains(":") && !host.endsWith(".ts.net")) 80 else return address
                else -> return address
            }
            return runCatching { URI(uri.scheme, uri.userInfo, uri.host, port, uri.path, uri.query, uri.fragment).toString() }.getOrDefault(address)
        }

        fun baseUrl(address: String): String {
            var raw = address.trim()
            if (!raw.contains("://")) raw = "http://$raw"
            val bad = PlexError.Unsupported("Enter the server address and port without a password or web link.")
            val uri = runCatching { URI(raw) }.getOrNull() ?: throw bad
            val scheme = uri.scheme?.lowercase()
            val host = uri.host
            val port = if (uri.port == -1) 32400 else uri.port
            if (scheme !in setOf("http", "https") || host.isNullOrEmpty() || uri.userInfo != null || uri.rawQuery != null ||
                uri.rawFragment != null || port !in 1..65535) throw bad
            var path = uri.rawPath ?: ""
            while (path.endsWith("/")) path = path.dropLast(1)
            if (path == "/web") path = ""
            val hostPart = if (host.contains(":") && !host.startsWith("[")) "[$host]" else host
            return "$scheme://$hostPart:$port$path"
        }

        suspend fun verify(address: String, explicitToken: String?, accountToken: String?, servers: List<PlexServer>,
                           expectedID: String? = null): PlexRoute {
            val entry = PlexDiscovery.addressForEntry(keepingWebPort(address))
            val url = baseUrl(entry)
            val sharedIP = isTailscaleIP(URI(url).host)

            suspend fun read(path: String, token: String?): PlexContainer = withContext(Dispatchers.IO) {
                val b = Request.Builder().url("$url/$path")
                PlexClient.headers(token).forEach { (k, v) -> b.header(k, v) }
                val client = if (sharedIP) directOnly else Http.withTimeout(10)
                client.newCall(b.build()).await().use { r ->
                    if (r.code != 200) throw PlexError.Http(r.code, null)
                    PlexServerApi.decodeContainer(r.body?.string() ?: "")
                }
            }

            val supplied = explicitToken?.trim().orEmpty()
            val originalToken = supplied.ifEmpty { accountToken }
            val identity = read("identity", if (sharedIP) null else originalToken)
            val id = identity.machineIdentifier ?: if (sharedIP) "" else url
            if (id.isEmpty() || id.startsWith(PlexServer.JELLYFIN_PREFIX)) {
                throw PlexError.Unsupported("This address did not return a Plex server ID. Check the address and port.")
            }
            if (expectedID != null && expectedID != id) {
                throw PlexError.Unsupported("This address now belongs to a different Plex server. Scan again.")
            }
            val known = servers.firstOrNull { it.id == id }
            // Never send a general account token to an unrecognized shared-network IP.
            val fallback = if (sharedIP && known == null) null else accountToken
            val token = supplied.ifEmpty { known?.accessToken ?: fallback }
            val library = try {
                read("library/sections", token)
            } catch (e: PlexError.Http) {
                if (sharedIP && known == null && token == null && e.code in setOf(401, 403)) {
                    throw PlexError.Unsupported("Plex answered. Sign in and refresh the server list, then add this address again.")
                }
                throw e
            }
            if (sharedIP && library.machineIdentifier != null && library.machineIdentifier != id) throw PlexError.InvalidResponse
            val base = known ?: PlexServer(name = identity.friendlyName ?: URI(url).host ?: "Plex Server", clientIdentifier = id,
                accessToken = token, owned = true, isManual = true)
            val route = PlexConnection(uri = url, local = ConnectionResolver.looksLocal(url), relay = false,
                addedByUser = if (sharedIP) true else null)
            val server = base.copy(
                connections = listOf(route) + base.connections.filter { it.uri != url && it.addedByUser != true },
                accessToken = token,
            )
            return PlexRoute(server, PlexServerApi(url, token, id), library.directories)
        }
    }
}
