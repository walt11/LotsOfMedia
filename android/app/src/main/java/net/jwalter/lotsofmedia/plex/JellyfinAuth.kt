package net.jwalter.lotsofmedia.plex

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The `Authorization` header Jellyfin expects from a client. */
object JellyfinHeaders {
    fun authorization(token: String?): String {
        val parts = mutableListOf(
            "Client=\"${PlexClient.PRODUCT}\"", "Device=\"${PlexClient.deviceKind}\"",
            "DeviceId=\"${PlexClient.identifier}\"", "Version=\"${PlexClient.version}\"",
        )
        if (!token.isNullOrEmpty()) parts += "Token=\"$token\""
        return "MediaBrowser " + parts.joinToString(", ")
    }

    fun headers(token: String?) = mapOf("Accept" to "application/json", "Authorization" to authorization(token))
}

/** Signs in to a Jellyfin server: with a username and password, or with Quick Connect. */
object JellyfinAuth {
    data class ServerInfo(val id: String, val name: String, val version: String, val url: String)
    data class QuickConnect(val secret: String, val code: String)

    fun normalize(address: String): String {
        var t = address.trim()
        if (!t.contains("://")) t = "http://$t"
        return t.trimEnd('/')
    }

    /** Checks the address answers as a Jellyfin server (trying the default port when none is given). */
    suspend fun info(address: String): ServerInfo {
        val base = normalize(address)
        val candidates = mutableListOf(base)
        runCatching { java.net.URI(base) }.getOrNull()?.let { if (it.port == -1 && (it.path.isNullOrEmpty() || it.path == "/")) candidates += "$base:8096" }
        var last: Exception = PlexError.NoReachableConnection
        for (c in candidates) {
            try {
                val r = Http.send("$c/System/Info/Public", headers = JellyfinHeaders.headers(null), timeoutSeconds = 10)
                val o = parseObject(r.body)
                val id = o?.str("Id")
                if (r.code != 200 || id == null) throw PlexError.Unsupported("That address isn't a Jellyfin server.")
                return ServerInfo(id, o.str("ServerName") ?: "Jellyfin", o.str("Version") ?: "", c)
            } catch (e: Exception) { last = e }
        }
        throw last
    }

    suspend fun quickConnectEnabled(server: ServerInfo): Boolean = runCatching {
        Http.send(server.url + "/QuickConnect/Enabled", headers = JellyfinHeaders.headers(null), timeoutSeconds = 10).body.trim() == "true"
    }.getOrDefault(false)

    suspend fun startQuickConnect(server: ServerInfo): QuickConnect {
        val o = post(server.url + "/QuickConnect/Initiate", null)
        return QuickConnect(o.str("Secret") ?: throw PlexError.InvalidResponse, o.str("Code") ?: throw PlexError.InvalidResponse)
    }

    /** True once the code was approved. */
    suspend fun checkQuickConnect(server: ServerInfo, qc: QuickConnect): Boolean {
        val r = Http.send(server.url + "/QuickConnect/Connect?secret=" + java.net.URLEncoder.encode(qc.secret, "UTF-8"),
            headers = JellyfinHeaders.headers(null), timeoutSeconds = 10)
        if (r.code !in 200..299) {
            if (r.code in setOf(400, 401, 403, 404, 410)) throw PlexError.Unsupported("Quick Connect expired or was declined. Request a new code.")
            throw PlexError.Http(r.code, null)
        }
        return (parseObject(r.body)?.get("Authenticated") as? JsonPrimitive)?.booleanOrNull ?: throw PlexError.InvalidResponse
    }

    suspend fun signIn(server: ServerInfo, qc: QuickConnect): PlexServer =
        make(server, post(server.url + "/Users/AuthenticateWithQuickConnect", buildJsonObject { put("Secret", qc.secret) }))

    suspend fun signIn(server: ServerInfo, username: String, password: String): PlexServer = try {
        make(server, post(server.url + "/Users/AuthenticateByName", buildJsonObject { put("Username", username); put("Pw", password) }))
    } catch (e: PlexError.Http) {
        if (e.code == 401) throw PlexError.Unsupported("Wrong username or password.") else throw e
    }

    private fun make(server: ServerInfo, auth: JsonObject): PlexServer {
        val token = auth.str("AccessToken") ?: throw PlexError.InvalidResponse
        val user = auth.obj("User") ?: throw PlexError.InvalidResponse
        val userID = user.str("Id") ?: throw PlexError.InvalidResponse
        return PlexServer(
            name = server.name, clientIdentifier = PlexServer.JELLYFIN_PREFIX + server.id, accessToken = token, owned = true,
            productVersion = server.version,
            connections = listOf(PlexConnection(uri = server.url, local = ConnectionResolver.looksLocal(server.url))),
            isManual = true, jellyfinUserID = userID, jellyfinUserName = user.str("Name"),
        )
    }

    private suspend fun post(address: String, body: JsonObject?): JsonObject {
        val r = Http.send(address, "POST", JellyfinHeaders.headers(null), (body ?: JsonObject(emptyMap())).toString(), timeoutSeconds = 15)
        if (r.code !in 200..299) throw PlexError.Http(r.code, r.body)
        return parseObject(r.body) ?: JsonObject(emptyMap())
    }

    /** Ends the session on the server (signing out or removing it). */
    suspend fun signOut(server: PlexServer) {
        val uri = server.connections.firstOrNull()?.uri ?: return
        runCatching { Http.send("$uri/Sessions/Logout", "POST", JellyfinHeaders.headers(server.accessToken), timeoutSeconds = 5) }
    }
}
