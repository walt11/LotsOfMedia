package net.jwalter.lotsofmedia.plex

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import net.jwalter.lotsofmedia.support.Storage

/**
 * Every server this device knows: plex.tv's list for the signed-in account plus servers added by
 * address or Jellyfin sign-in, and the address that last worked for each.
 */
object ServerDirectory {
    private const val SERVERS = "servers.v1"
    private const val ENDPOINTS = "serverEndpoints.v1"
    private val listSerializer = ListSerializer(PlexServer.serializer())
    private val mapSerializer = MapSerializer(String.serializer(), String.serializer())

    var servers: List<PlexServer> = emptyList()
        private set
    private var endpoints: MutableMap<String, String> = mutableMapOf()

    fun load() {
        servers = runCatching { Storage.secret(SERVERS)?.let { LenientJson.decodeFromString(listSerializer, it) } }.getOrNull().orEmpty()
        endpoints = runCatching { Storage.string(ENDPOINTS)?.let { LenientJson.decodeFromString(mapSerializer, it) } }.getOrNull()
            .orEmpty().toMutableMap()
    }

    private fun save() {
        // Servers carry access tokens, so they're kept with the secrets.
        Storage.setSecret(SERVERS, LenientJson.encodeToString(listSerializer, servers))
        Storage.setString(ENDPOINTS, LenientJson.encodeToString(mapSerializer, endpoints))
    }

    fun server(id: String?): PlexServer? = servers.firstOrNull { it.id == id }

    /** plex.tv's list replaces the account's servers; manual and Jellyfin ones stay. */
    fun setDiscovered(discovered: List<PlexServer>) {
        val kept = servers.filter { it.isManual || it.isJellyfin }.filter { k -> discovered.none { it.id == k.id } }
        servers = discovered.map { d ->
            // Keep an address the user pinned when they added the server by hand.
            val pinned = servers.firstOrNull { it.id == d.id }?.connections?.filter { it.addedByUser == true }.orEmpty()
            d.copy(connections = pinned + d.connections.filter { c -> pinned.none { it.uri == c.uri } })
        } + kept
        save()
    }

    /** A new sign-in: the previous account's plex.tv servers go. */
    fun replaceSessionServers(discovered: List<PlexServer>) {
        servers = servers.filter { it.isJellyfin || (it.isManual && it.accessToken == null) }
        setDiscovered(discovered)
    }

    fun upsert(server: PlexServer) {
        servers = servers.filter { it.id != server.id } + server
        save()
    }

    fun remove(id: String) {
        servers = servers.filter { it.id != id }
        endpoints.remove(id)
        save()
    }

    fun endpointUri(id: String): String? = endpoints[id]
    fun setEndpoint(uri: String, id: String) { endpoints[id] = uri; save() }

    /** A best-effort API at the last address that worked, for cached browsing while offline. */
    fun api(id: String): PlexServerApi? {
        val server = server(id) ?: return null
        val uri = endpoints[id] ?: server.connections.minByOrNull { it.rank }?.uri ?: return null
        return PlexServerApi(uri, server.accessToken, id)
    }

    /** Whether an API still belongs to a saved server with the same token (not a stale session). */
    fun authorizes(api: PlexServerApi): Boolean = server(api.serverID)?.accessToken == api.token
}
