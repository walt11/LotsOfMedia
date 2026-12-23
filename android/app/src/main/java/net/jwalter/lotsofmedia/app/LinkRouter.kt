package net.jwalter.lotsofmedia.app

import android.net.Uri
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import net.jwalter.lotsofmedia.plex.ServerDirectory

/**
 * lotsofmedia://play/<ratingKey>?server=<id>&user=<id> links from the Home Screen widget: switch to the
 * item's server if needed, then resume it.
 */
object LinkRouter {
    private var job: Job? = null

    private fun active(api: net.jwalter.lotsofmedia.plex.PlexServerApi) =
        AppState.api === api && AppState.selectedServerID == api.serverID && ServerDirectory.authorizes(api)

    fun handle(intent: android.content.Intent) {
        if (intent.action != android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) {
            open(intent.data)
            return
        }
        val query = intent.getStringExtra(android.app.SearchManager.QUERY)?.trim().orEmpty()
        job?.cancel()
        job = AppState.scope.launch {
            val api = connected() ?: return@launch
            val tracks = runCatching {
                if (query.isEmpty()) api.history(true, 0, 40)
                else api.search(query).flatMap { it.metadata }
            }.getOrDefault(emptyList()).filter { it.kind == net.jwalter.lotsofmedia.plex.Kind.TRACK }
            if (!active(api) || !isActive) return@launch
            if (tracks.isEmpty()) AppState.actionError = "No matching songs found."
            else AppState.playAll(tracks)
        }
    }

    fun open(uri: Uri?) {
        if (uri?.scheme != "lotsofmedia") return
        val action = uri.host ?: return
        when (action) {
            "resume", "next-episode" -> { shortcut(action); return }
            "downloads" -> { AppState.selectTab(Tab.DOWNLOADS, AppState.mediaMode); return }
        }
        val ratingKey = uri.pathSegments.firstOrNull() ?: return
        val server = uri.getQueryParameter("server")
        val user = uri.getQueryParameter("user")
        if (action != "play" && action != "item") return
        job?.cancel()
        job = AppState.scope.launch {
            // An item from another profile isn't this profile's to resume.
            if (user != null && AppState.currentUserID != null && user != AppState.currentUserID) return@launch
            if (server != null && server != AppState.selectedServerID) {
                if (ServerDirectory.server(server) == null) return@launch
                AppState.select(server)
                launch { AppState.connect() }
            }
            val api = withTimeoutOrNull(20_000) {
                while (AppState.api == null || (server != null && AppState.api?.serverID != server)) delay(200)
                AppState.api
            } ?: run { AppState.actionError = "Connect to your server to play this."; return@launch }
            val item = runCatching { api.metadata(ratingKey) }.getOrNull()
                ?: run { AppState.actionError = "This item is no longer available."; return@launch }
            if (!isActive || !active(api) || (user != null && user != AppState.currentUserID)) return@launch
            if (action == "item") net.jwalter.lotsofmedia.ui.openLinkedItem(item)
            else AppState.play(item, api.serverID)
        }
    }

    /** Launcher shortcuts: resume Continue Watching's first item, or the first episode you're up to. */
    private fun shortcut(action: String) {
        job?.cancel()
        job = AppState.scope.launch {
            val api = connected() ?: run { AppState.actionError = "Connect to your server to play this."; return@launch }
            val item = runCatching {
                if (action == "resume") api.continueWatching().firstOrNull { it.isPlayableVideo }
                else (runCatching { api.container("/library/onDeck").metadata }.getOrDefault(emptyList()) + api.continueWatching()).firstOrNull { it.kind == net.jwalter.lotsofmedia.plex.Kind.EPISODE }
            }.getOrNull()
            if (item == null) { AppState.actionError = if (action == "resume") "Nothing in Continue Watching." else "No episode to play next."; return@launch }
            if (isActive && active(api)) AppState.play(item, api.serverID)
        }
    }

    private suspend fun connected() = withTimeoutOrNull(20_000) {
        while (AppState.api == null) delay(200)
        AppState.api
    }
}
