package net.jwalter.lotsofmedia.plex

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import net.jwalter.lotsofmedia.plex.Http.await
import net.jwalter.lotsofmedia.support.Storage
import okhttp3.FormBody
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Optional, read-only device lookup. The OAuth client is kept with this device's secrets once it
 * has worked; the short-lived access token and the device list are never saved.
 */
object TailscaleDirectory {
    data class Device(val name: String, val address: String) { val id get() = address }

    @Serializable
    data class Credentials(val clientID: String, val secret: String)

    private const val SAVED_KEY = "tailscaleOAuthClient"

    /** The OAuth client last used successfully. Set to null to forget it. */
    var saved: Credentials?
        get() = Storage.secret(SAVED_KEY)?.let { runCatching { LenientJson.decodeFromString(Credentials.serializer(), it) }.getOrNull() }
        set(value) = Storage.setSecret(SAVED_KEY, value?.let { LenientJson.encodeToString(Credentials.serializer(), it) })

    sealed class Failure(message: String) : Exception(message) {
        object BadCredentials : Failure("Use a Tailscale OAuth client ID and its matching client secret.")
        object Refused : Failure("Check the OAuth credentials and grant Devices Core read access.")
        object Unavailable : Failure("Couldn’t reach Tailscale. Check your connection and try again.")
        object BadResponse : Failure("Tailscale didn’t return a valid device list. Please try again.")
    }

    private val client by lazy {
        Http.client.newBuilder().followRedirects(false).followSslRedirects(false).cache(null)
            .callTimeout(20, TimeUnit.SECONDS).build()
    }

    private fun valid(text: String) = text.isNotEmpty() && text.all { it.code < 128 && (it.isLetterOrDigit() || it == '-' || it == '_') }

    private fun displayName(name: String?, hostname: String?): String? {
        for (value in listOfNotNull(name, hostname)) {
            val clean = value.substringBefore(".").take(64).filter { !it.isISOControl() }.trim()
            if (clean.isNotEmpty()) return clean
        }
        return null
    }

    suspend fun devices(clientID: String, secret: String): List<Device> = withContext(Dispatchers.IO) {
        val id = clientID.trim()
        val key = secret.trim()
        if (!valid(id) || id.startsWith("tskey-") || !valid(key) || !key.startsWith("tskey-client-") || key.length <= "tskey-client-".length) {
            throw Failure.BadCredentials
        }
        suspend fun fetch(request: Request): kotlinx.serialization.json.JsonObject {
            val response = try { client.newCall(request).await() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { throw Failure.Unavailable }
            response.use { r ->
                if (r.request.url != request.url) throw Failure.BadResponse
                if (r.code in setOf(400, 401, 403)) throw Failure.Refused
                if (r.code != 200) throw Failure.BadResponse
                return parseObject(r.body?.string() ?: "") ?: throw Failure.BadResponse
            }
        }
        val scope = "devices:core:read"
        val token = fetch(Request.Builder().url("https://api.tailscale.com/api/v2/oauth/token")
            .post(FormBody.Builder().add("grant_type", "client_credentials").add("scope", scope)
                .add("client_id", id).add("client_secret", key).build()).build())
        val access = token.str("access_token") ?: throw Failure.Refused
        if (!valid(access) || (token.str("token_type") ?: "Bearer").lowercase() != "bearer" || (token.str("scope") ?: scope) != scope) {
            throw Failure.Refused
        }
        val directory = fetch(Request.Builder().url("https://api.tailscale.com/api/v2/tailnet/-/devices")
            .header("Authorization", "Bearer $access").build())
        val seen = mutableSetOf<String>()
        directory.objects("devices").mapNotNull { item ->
            if (item.bool("authorized") == false) return@mapNotNull null
            val addresses = (item["addresses"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull {
                (it as? kotlinx.serialization.json.JsonPrimitive)?.content
            }.orEmpty()
            val address = addresses.firstOrNull(PlexDiscovery::isDeviceIP) ?: return@mapNotNull null
            if (!seen.add(address)) return@mapNotNull null
            Device(displayName(item.str("name"), item.str("hostname")) ?: address, address)
        }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    }
}
