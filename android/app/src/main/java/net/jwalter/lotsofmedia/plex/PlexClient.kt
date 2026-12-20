package net.jwalter.lotsofmedia.plex

import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import net.jwalter.lotsofmedia.BuildConfig
import net.jwalter.lotsofmedia.support.Storage
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

/** Identity of this app as a Plex client. Sent with every request. */
object PlexClient {
    const val PRODUCT = "LotsOfMedia"
    const val PLATFORM = "Android"
    val version: String get() = BuildConfig.VERSION_NAME
    val platformVersion: String get() = Build.VERSION.RELEASE ?: ""
    val deviceKind: String get() = if (isTablet) "Android Tablet" else "Android"
    var isTablet = false
    val deviceName: String get() = listOf(Build.MANUFACTURER, Build.MODEL).filter { !it.isNullOrBlank() }
        .joinToString(" ").ifBlank { deviceKind }

    /** Stable per-install identifier, kept with the app's secrets. */
    val identifier: String by lazy {
        Storage.secret("clientIdentifier") ?: UUID.randomUUID().toString().also { Storage.setSecret("clientIdentifier", it) }
    }

    fun headers(token: String?): Map<String, String> = buildMap {
        put("Accept", "application/json")
        put("X-Plex-Product", PRODUCT)
        put("X-Plex-Version", version)
        put("X-Plex-Client-Identifier", identifier)
        put("X-Plex-Platform", PLATFORM)
        put("X-Plex-Platform-Version", platformVersion)
        put("X-Plex-Device", deviceKind)
        put("X-Plex-Device-Name", "LotsOfMedia ($deviceName)")
        put("X-Plex-Model", Build.MODEL ?: deviceKind)
        put("X-Plex-Provides", "player")
        put("X-Plex-Language", Locale.getDefault().toLanguageTag())
        if (token != null) put("X-Plex-Token", token)
    }

    /** Same identity as query items, for URLs handed to the player. */
    fun queryItems(token: String?): List<Pair<String, String>> = buildList {
        add("X-Plex-Product" to PRODUCT)
        add("X-Plex-Version" to version)
        add("X-Plex-Client-Identifier" to identifier)
        add("X-Plex-Platform" to PLATFORM)
        add("X-Plex-Platform-Version" to platformVersion)
        add("X-Plex-Device" to deviceKind)
        add("X-Plex-Device-Name" to "LotsOfMedia ($deviceName)")
        if (token != null) add("X-Plex-Token" to token)
    }
}

sealed class PlexError(message: String) : Exception(message) {
    class Http(val code: Int, val body: String?) : PlexError(
        when (code) {
            401 -> "Plex didn't accept this sign-in (401)."
            403 -> "You don't have access to this (403)."
            404 -> "The server couldn't find that (404)."
            else -> "The server answered with an error ($code)."
        })
    object InvalidResponse : PlexError("The server sent a response the app couldn't read.")
    object NotSignedIn : PlexError("Sign in to Plex first.")
    object NoServer : PlexError("Choose a server first.")
    object NoReachableConnection : PlexError("Couldn't reach the server at any of its addresses.")
    class Unsupported(message: String) : PlexError(message)
}

/** One HTTP client for the whole app. */
object Http {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    fun withTimeout(seconds: Long): OkHttpClient = client.newBuilder()
        .connectTimeout(seconds, TimeUnit.SECONDS).readTimeout(seconds, TimeUnit.SECONDS).callTimeout(seconds, TimeUnit.SECONDS).build()

    class Result(val code: Int, val body: String, val headers: okhttp3.Headers)

    suspend fun send(
        url: String, method: String = "GET", headers: Map<String, String> = emptyMap(),
        body: String? = null, contentType: String = "application/json", timeoutSeconds: Long? = null,
    ): Result = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url(url)
        headers.forEach { (k, v) -> builder.header(k, v) }
        val requestBody = when {
            body != null -> body.toRequestBody(okhttp3.MediaType.Companion.run { contentType.toMediaTypeOrNullCompat() })
            method in setOf("POST", "PUT", "PATCH") -> ByteArray(0).toRequestBody(null)
            else -> null
        }
        builder.method(method, requestBody)
        val c = timeoutSeconds?.let { withTimeout(it) } ?: client
        c.newCall(builder.build()).await().use { resp ->
            Result(resp.code, resp.body?.string() ?: "", resp.headers)
        }
    }

    private fun String.toMediaTypeOrNullCompat() = runCatching {
        okhttp3.MediaType.Companion.run { this@toMediaTypeOrNullCompat.toMediaType() }
    }.getOrNull()

    suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { runCatching { cancel() } }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { if (cont.isActive) cont.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) { cont.resumeWith(kotlin.Result.success(response)) }
        })
    }
}
