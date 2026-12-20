package net.jwalter.lotsofmedia.plex

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import net.jwalter.lotsofmedia.support.Storage

/**
 * Which version of a title (4K or 1080p, a director's cut…) plays and downloads, chosen on its
 * page. Remembered per title on each server; a version that's gone falls back to the first.
 */
object MediaVersionChoice {
    private const val KEY = "mediaVersionChoice"
    private val serializer = MapSerializer(String.serializer(), Int.serializer())
    private var choices: MutableMap<String, Int>? = null
    var serverID: String = ""
    /** Read by screens so they redraw when a choice changes. */
    var revision by mutableIntStateOf(0)
        private set

    private fun all(): MutableMap<String, Int> = choices ?: runCatching {
        Storage.string(KEY)?.let { LenientJson.decodeFromString(serializer, it).toMutableMap() }
    }.getOrNull().orEmpty().toMutableMap().also { choices = it }

    fun mediaID(ratingKey: String, server: String = serverID): Int? =
        runCatching { all()["$server|$ratingKey"] }.getOrNull()

    fun index(item: PlexMetadata): Int {
        if (item.media.size <= 1) return 0
        val id = mediaID(item.ratingKey, item.playbackServerID ?: serverID) ?: return 0
        return item.media.indexOfFirst { it.id == id }.coerceAtLeast(0)
    }

    fun choose(media: PlexMedia, item: PlexMetadata) {
        val map = all()
        val key = "$serverID|${item.ratingKey}"
        if (media.id == item.media.firstOrNull()?.id) map.remove(key) else map[key] = media.id
        Storage.setString(KEY, LenientJson.encodeToString(serializer, map))
        revision++
    }
}
