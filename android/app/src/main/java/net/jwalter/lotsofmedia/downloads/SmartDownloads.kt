package net.jwalter.lotsofmedia.downloads

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.plex.LenientJson
import net.jwalter.lotsofmedia.plex.PlexMetadata
import net.jwalter.lotsofmedia.plex.ServerDirectory
import java.io.File

/** "Keep the next N unwatched episodes downloaded" for a show. */
@Serializable
data class SmartDownloadRule(
    val serverID: String,
    val showRatingKey: String,
    val showTitle: String,
    val showThumb: String? = null,
    val keepCount: Int,
    /** Remove episodes once they're fully watched. */
    val deleteWatched: Boolean = true,
    /** Also download Specials (season 0). Off unless chosen. */
    val includeSpecials: Boolean = false,
) {
    val id get() = serverID + "_" + showRatingKey
}

/**
 * Keeps smart-download shows topped up: queues upcoming unwatched episodes and removes watched
 * ones. Runs on connect, after playback and when the app returns to the foreground.
 */
object SmartDownloads {
    val keepChoices = listOf(1, 3, 5, 10)

    var rules by mutableStateOf<List<SmartDownloadRule>>(emptyList()); private set
    var isRefreshing by mutableStateOf(false); private set
    private var revision = 0L
    private var refreshAgain = false
    private var loaded = false

    private val file get() = File(AppState.context.filesDir, "smart-downloads.json")

    private fun load() {
        if (loaded) return
        loaded = true
        rules = runCatching { LenientJson.decodeFromString<List<SmartDownloadRule>>(file.readText()) }.getOrDefault(emptyList())
    }

    fun all(): List<SmartDownloadRule> { load(); return rules }

    fun rule(serverID: String, showRatingKey: String): SmartDownloadRule? {
        load(); return rules.firstOrNull { it.serverID == serverID && it.showRatingKey == showRatingKey }
    }

    fun set(rule: SmartDownloadRule) {
        load()
        rules = if (rules.any { it.id == rule.id }) rules.map { if (it.id == rule.id) rule else it } else rules + rule
        persist()
        AppState.scope.launchRefresh(rule.id)
    }

    fun remove(id: String) {
        load()
        rules = rules.filter { it.id != id }
        persist()
    }

    private fun persist() {
        revision++
        runCatching { file.writeText(LenientJson.encodeToString(rules)) }
    }

    private fun kotlinx.coroutines.CoroutineScope.launchRefresh(id: String?) { launch { refresh(id) } }

    fun refreshSoon() { load(); if (rules.isNotEmpty()) AppState.scope.launchRefresh(null) }

    suspend fun refresh(only: String? = null) {
        load()
        if (isRefreshing) { refreshAgain = true; return }
        val initial = revision
        isRefreshing = true
        try {
            val userID = AppState.currentUserID
            // Push offline progress first so "watched" is accurate and nothing unsynced is deleted.
            DownloadManager.syncOfflineProgress()
            for (rule in rules.filter { only == null || it.id == only }) {
                if (userID != AppState.currentUserID) return
                var leaves: List<PlexMetadata>? = null
                val api = ServerDirectory.api(rule.serverID)
                if (AppState.isNetworkConnected && api != null) {
                    leaves = runCatching { api.allLeaves(rule.showRatingKey) }.getOrNull()
                    if (userID != AppState.currentUserID || !ServerDirectory.authorizes(api)) return
                }
                if (revision != initial) return
                if (rule.deleteWatched) {
                    val watchedOnServer = (leaves ?: emptyList()).filter { (it.viewCount ?: 0) > 0 && (it.viewOffset ?: 0) == 0 }.map { it.ratingKey }.toSet()
                    DownloadManager.records.filter {
                        it.serverID == rule.serverID && it.metadata.grandparentRatingKey == rule.showRatingKey &&
                            it.state == DownloadRecord.State.COMPLETED && !it.pending
                    }.forEach { rec ->
                        val watchedLocally = rec.watched && (rec.viewOffset ?: 0) == 0
                        if (rec.ratingKey in watchedOnServer || watchedLocally) DownloadManager.delete(rec.id)
                    }
                }
                // Queue the next N unwatched episodes (in-progress ones count as unwatched).
                val list = leaves ?: continue
                val upcoming = list.filter { (it.viewCount ?: 0) == 0 && (rule.includeSpecials || it.parentIndex != 0) }.take(rule.keepCount)
                DownloadManager.enqueue(upcoming, rule.serverID)
            }
        } finally {
            isRefreshing = false
            if (refreshAgain || revision != initial) {
                refreshAgain = false
                refreshSoon()
            }
        }
    }
}
