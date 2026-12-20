package net.jwalter.lotsofmedia.support

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import net.jwalter.lotsofmedia.plex.parseObject

/**
 * Settings → Back Up Settings: preferences, Favorites, Watch Later, Home layouts and channel collections as one
 * file, to restore on a new device (or after reinstalling). Sign-ins, servers and anything about this device's
 * session stay out of it; those live in encrypted storage, which is never exported.
 */
object SettingsTransfer {
    private const val MARKER = "LotsOfMediaSettings"

    /** This session and device: never carried to another install. */
    private val excludedKeys = setOf("selectedServerID", "serverEndpoints.v1", "currentUserUUID", "mediaMode", "clientIdentifier")
    private val excludedPrefixes = listOf("liveTV.hasDVR.", "live.recent.", "live.lastChannel.")

    fun isTransferable(key: String): Boolean {
        val lower = key.lowercase()
        return key !in excludedKeys && excludedPrefixes.none { key.startsWith(it) } && "token" !in lower && "password" !in lower
    }

    fun export(): String = buildJsonObject {
        put(MARKER, 1)
        put("values", buildJsonObject {
            for ((key, value) in Storage.defaults.all) {
                if (!isTransferable(key)) continue
                when (value) {
                    is String -> put(key, buildJsonObject { put("s", value) })
                    is Boolean -> put(key, buildJsonObject { put("b", value) })
                    is Int -> put(key, buildJsonObject { put("i", value) })
                    is Long -> put(key, buildJsonObject { put("l", value) })
                    is Float -> put(key, buildJsonObject { put("f", value) })
                }
            }
        })
    }.toString()

    /** Restores a backup over the current settings; returns how many were restored. */
    fun restore(text: String): Int {
        val root = parseObject(text)?.takeIf { it.containsKey(MARKER) }
            ?: throw IllegalArgumentException("That file isn't a LotsOfMedia settings backup.")
        val values = root["values"] as? JsonObject ?: return 0
        val edit = Storage.defaults.edit()
        var count = 0
        for ((key, entry) in values) {
            if (!isTransferable(key)) continue
            val typed = runCatching { entry.jsonObject }.getOrNull() ?: continue
            val (type, raw) = typed.entries.firstOrNull() ?: continue
            val p = raw as? JsonPrimitive ?: continue
            when (type) {
                "s" -> edit.putString(key, p.content)
                "b" -> edit.putBoolean(key, p.booleanOrNull ?: continue)
                "i" -> edit.putInt(key, p.content.toIntOrNull() ?: continue)
                "l" -> edit.putLong(key, p.content.toLongOrNull() ?: continue)
                "f" -> edit.putFloat(key, p.content.toFloatOrNull() ?: continue)
                else -> continue
            }
            count++
        }
        edit.apply()
        return count
    }
}
