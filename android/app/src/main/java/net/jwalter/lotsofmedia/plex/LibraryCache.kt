package net.jwalter.lotsofmedia.plex

import java.io.File
import java.security.MessageDigest

/** Saved library responses, so browsing keeps working offline and away from the server. */
object LibraryCache {
    private var dir: File? = null
    @Volatile var isOffline = false

    fun init(cacheDir: File) { dir = File(cacheDir, "library").apply { mkdirs() } }

    fun isCacheable(path: String): Boolean {
        val p = path.substringBefore("?")
        if (p.startsWith("/:/") || p.contains("/transcode") || p == "/identity") return false
        return p.startsWith("/library") || p.startsWith("/hubs") || p.startsWith("/playlists")
    }

    fun key(serverID: String, token: String?, path: String, query: List<Pair<String, String>>): String {
        val raw = serverID + "|" + (token?.takeLast(6) ?: "") + "|" + path + "|" + query.joinToString("&") { "${it.first}=${it.second}" }
        return MessageDigest.getInstance("SHA-256").digest(raw.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    fun read(key: String): String? = dir?.let { File(it, key) }?.takeIf { it.exists() }?.let { runCatching { it.readText() }.getOrNull() }

    fun write(key: String, text: String) {
        dir?.let { runCatching { File(it, key).writeText(text) } }
    }

    fun clear() { dir?.listFiles()?.forEach { it.delete() } }

    fun sizeBytes(): Long = dir?.listFiles()?.sumOf { it.length() } ?: 0
}
