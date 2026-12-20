package net.jwalter.lotsofmedia.plex

import android.net.Uri
import android.util.Xml
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader

/** plex.tv account operations: PIN sign-in, user info, server discovery, Plex Home. */
object PlexAccount {
    data class Pin(val id: Int, val code: String, val authToken: String?, val expiresIn: Int?)
    data class PreparedSession(val token: String, val user: PlexUser, val servers: List<PlexServer>)

    private suspend fun request(url: String, method: String = "GET", token: String? = null, accept: String? = null): String {
        val headers = PlexClient.headers(token).toMutableMap()
        if (accept != null) headers["Accept"] = accept
        val r = Http.send(url, method, headers, timeoutSeconds = 20)
        if (r.code !in 200..299) throw PlexError.Http(r.code, r.body)
        return r.body
    }

    private fun pin(text: String): Pin {
        val o = parseObject(text) ?: throw PlexError.InvalidResponse
        return Pin(o.int("id") ?: throw PlexError.InvalidResponse, o.str("code") ?: "", o.str("authToken")?.takeIf { it.isNotEmpty() }, o.int("expiresIn"))
    }

    /** Resolve everything before the caller commits any identity or credentials. */
    suspend fun prepareSession(token: String, fallbackUser: PlexUser? = null): PreparedSession {
        val discovered = servers(token)
        val resolved = try { user(token) } catch (e: Exception) { fallbackUser ?: throw e }
        return PreparedSession(token, resolved, discovered)
    }

    /** `strong` gives a long code for the browser flow; otherwise a 4-character code for plex.tv/link. */
    suspend fun createPin(strong: Boolean): Pin = pin(request("https://plex.tv/api/v2/pins?strong=$strong", "POST"))

    suspend fun checkPin(id: Int): Pin = pin(request("https://plex.tv/api/v2/pins/$id"))

    /**
     * Browser sign-in page for a strong PIN. No `forwardUrl`: app.plex.tv rejects non-http(s)
     * forward URLs. The app polls the PIN and returns once it's claimed.
     */
    fun authUrl(pin: Pin): String {
        val q = listOf(
            "clientID" to PlexClient.identifier,
            "code" to pin.code,
            "context[device][product]" to PlexClient.PRODUCT,
            "context[device][version]" to PlexClient.version,
            "context[device][platform]" to PlexClient.PLATFORM,
            "context[device][platformVersion]" to PlexClient.platformVersion,
            "context[device][device]" to PlexClient.deviceKind,
            "context[device][deviceName]" to "LotsOfMedia (${PlexClient.deviceName})",
            "context[device][layout]" to "mobile",
        ).joinToString("&") { (k, v) -> Uri.encode(k) + "=" + Uri.encode(v) }
        return "https://app.plex.tv/auth#?$q"
    }

    suspend fun user(token: String): PlexUser =
        PlexUser.from(parseObject(request("https://plex.tv/api/v2/user", token = token)) ?: throw PlexError.InvalidResponse)

    suspend fun servers(token: String): List<PlexServer> {
        val text = request("https://clients.plex.tv/api/v2/resources?includeHttps=1&includeRelay=1&includeIPv6=1", token = token)
        val array = parseElement(text) as? JsonArray ?: throw PlexError.InvalidResponse
        return array.mapNotNull { (it as? JsonObject)?.let(PlexServer::fromResource) }
    }

    /** Every resource on the account, for matching a server found by address to its token. */
    suspend fun resources(token: String): List<JsonObject> {
        val text = request("https://clients.plex.tv/api/v2/resources?includeHttps=1&includeRelay=1&includeIPv6=1", token = token)
        return (parseElement(text) as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
    }

    // MARK: Plex Home

    suspend fun homeUsers(token: String): List<PlexHomeUser> {
        try {
            val text = request("https://plex.tv/api/v2/home/users", token = token)
            val element = parseElement(text)
            val users = when (element) {
                is JsonObject -> element.list("users", PlexHomeUser::from)
                is JsonArray -> element.mapNotNull { (it as? JsonObject)?.let(PlexHomeUser::from) }
                else -> emptyList()
            }
            if (users.isNotEmpty()) return users
        } catch (e: PlexError.Http) {
            if (e.code == 401 || e.code == 403) throw PlexError.Http(e.code, null)
        } catch (_: Exception) {}
        // Legacy XML endpoint.
        val xml = request("https://plex.tv/api/home/users", token = token, accept = "application/xml")
        return xmlElements("User", xml).map(PlexHomeUser::fromXml)
    }

    /** The account token for `user`; `pin` is required for protected users. */
    suspend fun switchUser(user: PlexHomeUser, pin: String?, token: String): String {
        val pinQuery = if (!pin.isNullOrEmpty()) "?pin=" + Uri.encode(pin) else ""
        try {
            val text = request("https://plex.tv/api/v2/home/users/${user.uuid}/switch$pinQuery", "POST", token)
            parseObject(text)?.str("authToken")?.takeIf { it.isNotEmpty() }?.let { return it }
        } catch (e: PlexError.Http) {
            if (e.code in setOf(401, 403, 422)) {
                throw PlexError.Unsupported(if (e.body?.lowercase()?.contains("pin") == true || pin != null) "Incorrect PIN." else "Not allowed to switch to this user.")
            }
        } catch (_: Exception) {}
        val r = Http.send("https://plex.tv/api/home/users/${user.id}/switch$pinQuery", "POST",
            PlexClient.headers(token) + ("Accept" to "application/xml"), timeoutSeconds = 20)
        if (r.code == 401 || r.code == 403) throw PlexError.Unsupported("Incorrect PIN.")
        val switched = (xmlElements("user", r.body) + xmlElements("User", r.body)).firstNotNullOfOrNull { it["authenticationToken"] }
        if (r.code >= 300 || switched == null) throw PlexError.Http(r.code, null)
        return switched
    }

    /** Attributes of every element with this name: enough for the legacy plex.tv endpoints. */
    fun xmlElements(name: String, xml: String): List<Map<String, String>> {
        val found = mutableListOf<Map<String, String>>()
        runCatching {
            val parser = Xml.newPullParser()
            parser.setInput(StringReader(xml))
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.START_TAG && parser.name == name) {
                    found += (0 until parser.attributeCount).associate { parser.getAttributeName(it) to parser.getAttributeValue(it) }
                }
            }
        }
        return found
    }
}
