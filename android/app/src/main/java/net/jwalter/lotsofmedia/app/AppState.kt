package net.jwalter.lotsofmedia.app

import net.jwalter.lotsofmedia.widget.WidgetSnapshot

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import net.jwalter.lotsofmedia.downloads.DownloadManager
import net.jwalter.lotsofmedia.playback.AudioPlayer
import net.jwalter.lotsofmedia.playback.StreamingQuality
import net.jwalter.lotsofmedia.playback.VideoLauncher
import net.jwalter.lotsofmedia.plex.ConnectionResolver
import net.jwalter.lotsofmedia.plex.Kind
import net.jwalter.lotsofmedia.plex.LibraryCache
import net.jwalter.lotsofmedia.plex.MediaVersionChoice
import net.jwalter.lotsofmedia.plex.PlexAccount
import net.jwalter.lotsofmedia.plex.PlexDirectory
import net.jwalter.lotsofmedia.plex.PlexError
import net.jwalter.lotsofmedia.plex.PlexHomeUser
import net.jwalter.lotsofmedia.plex.PlexHub
import net.jwalter.lotsofmedia.plex.PlexMetadata
import net.jwalter.lotsofmedia.plex.PlexServer
import net.jwalter.lotsofmedia.plex.PlexServerApi
import net.jwalter.lotsofmedia.plex.PlexUser
import net.jwalter.lotsofmedia.plex.PlexRoute
import net.jwalter.lotsofmedia.plex.ServerDirectory
import net.jwalter.lotsofmedia.plex.TailscaleDirectory
import net.jwalter.lotsofmedia.support.Storage
import java.util.UUID

/** Shared content boundary used by every browsing surface. */
enum class MediaMode(val title: String) {
    MUSIC("Listen"), WATCH("Watch");

    val playlistType get() = if (this == MUSIC) "audio" else "video"

    fun includes(item: PlexMetadata): Boolean {
        if (item.kind == Kind.PLAYLIST) return item.playlistType == playlistType
        return when (this) {
            MUSIC -> item.kind in setOf(Kind.ARTIST, Kind.ALBUM, Kind.TRACK)
            WATCH -> item.kind in setOf(Kind.MOVIE, Kind.SHOW, Kind.SEASON, Kind.EPISODE, Kind.CLIP, Kind.COLLECTION)
        }
    }

    fun includes(section: PlexDirectory) = if (this == MUSIC) section.type == "artist" else section.type in setOf("movie", "show")

    fun filter(hubs: List<PlexHub>) = hubs.mapNotNull { hub ->
        val items = hub.metadata.filter(::includes)
        if (items.isEmpty()) null else hub.copy(metadata = items)
    }
}

enum class Tab(val title: String) { HOME("Home"), LIBRARY("Library"), LIVE("Live TV"), SEARCH("Search"), DOWNLOADS("Downloads") }

sealed class ConnectionStatus {
    object Idle : ConnectionStatus()
    object Connecting : ConnectionStatus()
    object Connected : ConnectionStatus()
    data class Failed(val message: String) : ConnectionStatus()
}

/** The session: who is signed in, which server is chosen and how it's reached. */
object AppState {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    lateinit var context: Context
        private set

    var accountToken by mutableStateOf<String?>(null); private set
    var user by mutableStateOf<PlexUser?>(null); private set
    var homeUsers by mutableStateOf<List<PlexHomeUser>>(emptyList()); private set
    var isSwitchingUser by mutableStateOf(false); private set
    var servers by mutableStateOf<List<PlexServer>>(emptyList()); private set
    var selectedServerID by mutableStateOf<String?>(null); private set
    var api by mutableStateOf<PlexServerApi?>(null); private set
    var status by mutableStateOf<ConnectionStatus>(ConnectionStatus.Idle); private set
    var isLocalConnection by mutableStateOf(true); private set
    var isRefreshingServers by mutableStateOf(false); private set
    var contentVersion by mutableIntStateOf(0); private set
    var actionError by mutableStateOf<String?>(null)
    var signInExpired by mutableStateOf(false)
    var browsingDownloadsOnly by mutableStateOf(false)
    var signInFresh = false
    private var switchingPlexAccount by mutableStateOf(false)
    var isNetworkConnected by mutableStateOf(true); private set
    var isCellular by mutableStateOf(false); private set
    private var networkGeneration = 0

    var mediaMode by mutableStateOf(MediaMode.WATCH)
    private var musicTab by mutableStateOf(Tab.HOME)
    private var watchTab by mutableStateOf(Tab.HOME)
    var selectedTab: Tab
        get() = tab(mediaMode)
        set(value) = selectTab(value, mediaMode)
    fun tab(mode: MediaMode) = if (mode == MediaMode.MUSIC) musicTab else watchTab
    fun selectTab(tab: Tab, mode: MediaMode) { if (mode == MediaMode.MUSIC) musicTab = tab else watchTab = tab }

    var streamingQuality by mutableStateOf(StreamingQuality.ORIGINAL)

    val selectedServer: PlexServer? get() = servers.firstOrNull { it.id == selectedServerID }
    val isSignedIn get() = accountToken != null
    val needsOnboarding get() = accountToken == null && (servers.isEmpty() || switchingPlexAccount)
    val isOnline get() = status == ConnectionStatus.Connected
    /** The live connection, else the last address that worked (cached browsing offline). */
    val browseAPI: PlexServerApi? get() = api ?: selectedServerID?.let { ServerDirectory.api(it) }
    val currentUserID: String? get() = user?.uuid ?: Storage.string("currentUserUUID")
    val currentHomeUser get() = homeUsers.firstOrNull { it.uuid == currentUserID }
    val canSwitchUsers get() = homeUsers.size > 1 && selectedServer?.isJellyfin != true
    val jellyfinUser: String? get() = if (selectedServer?.isJellyfin == true) selectedServer?.jellyfinUserName ?: "Jellyfin user" else null
    val profileName: String? get() = jellyfinUser ?: currentHomeUser?.title ?: user?.title
    val profileThumb: String? get() = if (jellyfinUser != null) null else currentHomeUser?.thumb ?: user?.thumb
    private val primaryToken: String? get() = Storage.secret("primaryAccountToken") ?: accountToken

    /** Lower quality away from home on cellular, like the iOS app's Cellular setting. */
    val effectiveVideoQuality: StreamingQuality
        get() {
            val relay = selectedServer?.connections?.firstOrNull { it.uri == api?.baseUrl }?.relay == true
            if (relay) return StreamingQuality.limited(streamingQuality, StreamingQuality.Q2)
            if (isCellular) return StreamingQuality.limited(streamingQuality, StreamingQuality.cellularCap)
            return streamingQuality
        }

    internal var sessionGeneration = UUID.randomUUID()
        private set
    private var checkingSignIn = false
    private var connectJob: Job? = null
    private var lastContentRefresh = System.currentTimeMillis()

    fun init(context: Context) {
        this.context = context.applicationContext
        ServerDirectory.load()
        accountToken = Storage.secret("accountToken")
        servers = ServerDirectory.servers
        selectedServerID = Storage.string("selectedServerID")
        MediaVersionChoice.serverID = selectedServerID ?: ""
        mediaMode = runCatching { MediaMode.valueOf(Storage.string("mediaMode") ?: "WATCH") }.getOrDefault(MediaMode.WATCH)
        streamingQuality = runCatching { StreamingQuality.valueOf(Storage.string("streamingQuality") ?: "ORIGINAL") }.getOrDefault(StreamingQuality.ORIGINAL)
        watchNetwork()
        scope.launch { PlexServerApi.unauthorized.collect { serverRejected(it) } }
    }

    fun setMode(mode: MediaMode) { mediaMode = mode; Storage.setString("mediaMode", mode.name) }
    fun setQuality(q: StreamingQuality) { streamingQuality = q; Storage.setString("streamingQuality", q.name) }

    private fun watchNetwork() {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        fun update() {
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            val connected = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            val cellular = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
            scope.launch {
                val changed = connected != isNetworkConnected || cellular != isCellular
                isNetworkConnected = connected
                isCellular = cellular
                if (!changed) return@launch
                networkGeneration++
                if (connected) connect() else status = ConnectionStatus.Failed("No network connection")
            }
        }
        update()
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = update()
            override fun onLost(network: Network) = update()
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = update()
        })
    }

    /** A server refused the token; plex.tv refusing the account token too means the sign-in expired. */
    private fun serverRejected(token: String?) {
        val account = accountToken
        if (token == null || token != api?.token || account == null || checkingSignIn || signInExpired) return
        checkingSignIn = true
        val generation = sessionGeneration
        scope.launch {
            try { PlexAccount.user(account) } catch (e: PlexError.Http) {
                if (e.code == 401 && generation == sessionGeneration) signInExpired = true
            } catch (_: Exception) {}
            checkingSignIn = false
        }
    }

    // MARK: Session

    private var didBootstrap = false

    /** For Android Auto starting the music service before the app has opened. */
    fun bootstrapIfNeeded() { if (!didBootstrap) bootstrap() }

    fun bootstrap() {
        didBootstrap = true
        scope.launch {
            val generation = sessionGeneration
            val token = accountToken
            if (token != null) {
                if (Storage.secret("primaryAccountToken") == null) Storage.setSecret("primaryAccountToken", token)
                if (user == null) {
                    val lookUp = scope.launch {
                        runCatching { PlexAccount.user(token) }.getOrNull()?.let { if (generation == sessionGeneration) applyUser(it) }
                    }
                    if (currentUserID == null) lookUp.join()
                }
                if (generation != sessionGeneration) return@launch
                launch { loadHomeUsers() }
                if (servers.isEmpty()) refreshServers() else launch { refreshServers() }
            }
            if (selectedServerID == null) select(servers.firstOrNull { it.owned }?.id ?: servers.firstOrNull()?.id)
            connect()
        }
    }

    suspend fun signIn(token: String) {
        val generation = sessionGeneration
        try {
            val prepared = PlexAccount.prepareSession(token)
            if (generation != sessionGeneration) return
            commitSession(prepared.token, prepared.user, prepared.servers)
            Storage.setSecret("primaryAccountToken", token)
            homeUsers = emptyList()
            loadHomeUsers()
            connect()
        } catch (e: CancellationException) { throw e } catch (e: Exception) { actionError = e.message }
    }

    private fun commitSession(token: String, user: PlexUser, discovered: List<PlexServer>) {
        sessionGeneration = UUID.randomUUID()
        WidgetSnapshot.clear(context)
        connectJob?.cancel()
        connectJob = null
        AudioPlayer.stop()
        api = null
        status = ConnectionStatus.Idle
        ServerDirectory.replaceSessionServers(discovered)
        servers = ServerDirectory.servers
        Storage.setSecret("accountToken", token)
        accountToken = token
        switchingPlexAccount = false
        applyUser(user)
        if (selectedServer == null) select(servers.firstOrNull { it.owned }?.id ?: servers.firstOrNull()?.id)
        contentVersion++
    }

    /** Signs out and goes to sign-in for a different Plex account. Downloads stay on the device. */
    fun switchAccount() {
        switchingPlexAccount = true
        signOut()
        signInFresh = true
    }

    fun signOut() {
        browsingDownloadsOnly = false
        WidgetSnapshot.clear(context)   // the Home Screen widget's Continue Watching
        sessionGeneration = UUID.randomUUID()
        connectJob?.cancel()
        connectJob = null
        AudioPlayer.stop()
        Storage.setSecret("accountToken", null)
        Storage.setSecret("primaryAccountToken", null)
        TailscaleDirectory.saved = null
        LibraryCache.clear()
        accountToken = null
        user = null
        homeUsers = emptyList()
        Storage.setString("currentUserUUID", null)
        ServerDirectory.replaceSessionServers(emptyList())
        servers = ServerDirectory.servers
        select(selectedServer?.id ?: servers.firstOrNull()?.id)
        contentVersion++
        if (selectedServer != null && !switchingPlexAccount) scope.launch { connect() }
    }

    /** False when plex.tv couldn't be asked; the saved list stays. */
    suspend fun refreshServers(): Boolean {
        val token = accountToken ?: return false
        val generation = sessionGeneration
        isRefreshingServers = true
        try {
            val discovered = PlexAccount.servers(token)
            if (generation != sessionGeneration || token != accountToken) return false
            ServerDirectory.setDiscovered(discovered)
            servers = ServerDirectory.servers
            return true
        } catch (e: CancellationException) { throw e } catch (_: Exception) {
            if (generation == sessionGeneration) servers = ServerDirectory.servers
            return false
        } finally { isRefreshingServers = false }
    }

    /** Verify the server at an address, save it and connect. */
    suspend fun addPlexServer(address: String, token: String?, expectedID: String? = null) {
        val generation = sessionGeneration
        val route = PlexRoute.verify(address, token, accountToken, servers, expectedID)
        if (generation != sessionGeneration) throw CancellationException()
        connectJob?.cancel()
        connectJob = null
        ServerDirectory.upsert(route.server)
        ServerDirectory.setEndpoint(route.api.baseUrl, route.server.id)
        servers = ServerDirectory.servers
        select(route.server.id)
        connect()
    }

    /** A Jellyfin server just signed in to: saved, selected and connected. */
    suspend fun addJellyfinServer(server: PlexServer) {
        switchingPlexAccount = false
        ServerDirectory.upsert(server)
        server.connections.firstOrNull()?.uri?.let { ServerDirectory.setEndpoint(it, server.id) }
        servers = ServerDirectory.servers
        select(server.id)
        connect()
    }

    fun removeServer(id: String) {
        if (selectedServerID == id) {
            connectJob?.cancel()
            sessionGeneration = UUID.randomUUID()
            api = null
            status = ConnectionStatus.Idle
        }
        if (WidgetSnapshot.load(context)?.serverID == id) WidgetSnapshot.clear(context)
        ServerDirectory.remove(id)
        servers = ServerDirectory.servers
        contentVersion++
        if (selectedServerID == id) {
            select(servers.firstOrNull()?.id)
            scope.launch { connect() }
        }
    }

    fun select(serverID: String?) {
        if (serverID != selectedServerID) WidgetSnapshot.clear(context)
        selectedServerID = serverID
        Storage.setString("selectedServerID", serverID)
        MediaVersionChoice.serverID = serverID ?: ""
        api = null
        status = ConnectionStatus.Idle
    }

    /** Network changes, foregrounding and launch share an attempt for the same server. */
    suspend fun connect() {
        connectJob?.cancel()
        val job = scope.launch { performConnect() }
        connectJob = job
        job.join()
    }

    private suspend fun performConnect() {
        val generation = sessionGeneration
        val server = selectedServer ?: run { status = ConnectionStatus.Idle; return }
        if (!isNetworkConnected) { status = ConnectionStatus.Failed("No network connection"); return }
        val path = networkGeneration
        status = ConnectionStatus.Connecting
        try {
            val uri = ConnectionResolver.resolve(server)
            if (generation != sessionGeneration || server.id != selectedServerID || path != networkGeneration) return
            api = PlexServerApi(uri, server.accessToken, server.id)
            isLocalConnection = server.connections.firstOrNull { it.uri == uri }?.local ?: ConnectionResolver.looksLocal(uri)
            status = ConnectionStatus.Connected
            LibraryCache.isOffline = false
            scope.launch { DownloadManager.syncOfflineProgress(); net.jwalter.lotsofmedia.downloads.SmartDownloads.refresh() }
            DownloadManager.pump()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (generation != sessionGeneration || server.id != selectedServerID || path != networkGeneration) return
            api = ServerDirectory.api(server.id)
            status = ConnectionStatus.Failed(e.message ?: "Couldn't connect")
            LibraryCache.isOffline = true
        }
    }

    private fun applyUser(u: PlexUser) {
        val owner = u.uuid ?: u.id?.let { "plex-id:$it" }
        if (currentUserID != owner) WidgetSnapshot.clear(context)
        user = u
        Storage.setString("currentUserUUID", owner)
    }

    suspend fun loadHomeUsers() {
        val generation = sessionGeneration
        val token = primaryToken ?: return
        val users = runCatching { PlexAccount.homeUsers(token) }.getOrNull()
            ?: accountToken?.takeIf { it != token }?.let { runCatching { PlexAccount.homeUsers(it) }.getOrNull() }
        if (users != null && generation == sessionGeneration) homeUsers = users
    }

    /** Switches the active Plex Home user; server tokens, watch state and history follow. */
    suspend fun switchUser(target: PlexHomeUser, pin: String?) {
        val token = accountToken ?: primaryToken ?: throw PlexError.NotSignedIn
        if (isSwitchingUser) throw PlexError.Unsupported("A user switch is already in progress.")
        val generation = sessionGeneration
        isSwitchingUser = true
        try {
            val newToken = try {
                PlexAccount.switchUser(target, pin, token)
            } catch (e: Exception) {
                val primary = primaryToken
                if (primary == null || primary == token) throw e
                PlexAccount.switchUser(target, pin, primary)
            }
            val fallback = PlexUser(target.id, target.uuid, target.username, target.title, null, target.thumb)
            val prepared = PlexAccount.prepareSession(newToken, fallback)
            if (generation != sessionGeneration) throw CancellationException()
            commitSession(prepared.token, prepared.user, prepared.servers)
            connect()
            contentVersion++
        } finally { isSwitchingUser = false }
    }

    /** Reload server-driven screens so changes made elsewhere show up, at most once a minute. */
    fun refreshContentIfStale() {
        if (System.currentTimeMillis() - lastContentRefresh < 60_000) return
        lastContentRefresh = System.currentTimeMillis()
        contentVersion++
        net.jwalter.lotsofmedia.downloads.SmartDownloads.refreshSoon()
    }

    fun libraryChanged() { contentVersion++ }

    fun playbackEnded() {
        lastContentRefresh = System.currentTimeMillis()
        contentVersion++
        // An episode may have just been finished: delete it / queue the next one.
        net.jwalter.lotsofmedia.downloads.SmartDownloads.refreshSoon()
    }

    // MARK: Playback

    fun play(item: PlexMetadata, serverID: String? = null, fromStart: Boolean = false, queue: List<PlexMetadata> = emptyList()) {
        val sid = serverID ?: selectedServerID ?: ""
        if (item.kind == Kind.TRACK) {
            AudioPlayer.play(listOf(item) + queue.filter { it.kind == Kind.TRACK }, 0, sid)
            return
        }
        val api = ServerDirectory.server(sid)?.let { if (sid == selectedServerID) this.api ?: browseAPI else ServerDirectory.api(sid) }
        val record = DownloadManager.record(sid, item.ratingKey)
        val local = record?.let { DownloadManager.localFile(it) }
        if (api == null && local == null) { actionError = "Connect to your server to play this."; return }
        val start = if (local != null && record.viewOffset != null) item.copy(viewOffset = record.viewOffset) else item
        VideoLauncher.play(context, start.forPlayback(sid), api ?: PlexServerApi("http://offline.invalid", null, sid), fromStart,
            queue.filter { it.isPlayableVideo }, local)
    }

    /** Play a list in order (playlists); `shuffle` randomizes the order. */
    fun playAll(items: List<PlexMetadata>, shuffle: Boolean = false) {
        if (items.any { it.kind == Kind.TRACK }) {
            val tracks = items.filter { it.kind == Kind.TRACK }.let { if (shuffle) it.shuffled() else it }
            AudioPlayer.play(tracks, 0, selectedServerID ?: "")
            return
        }
        val list = items.filter { it.isPlayableVideo }.let { if (shuffle) it.shuffled() else it }
        val first = list.firstOrNull() ?: return
        play(first, fromStart = shuffle, queue = list.drop(1))
    }

    fun addToQueue(item: PlexMetadata, next: Boolean) {
        if (item.kind == Kind.TRACK) {
            if (next) AudioPlayer.playNext(item, selectedServerID ?: "") else AudioPlayer.enqueue(listOf(item), selectedServerID ?: "")
        } else if (item.isPlayableVideo) play(item)
    }

    suspend fun markWatched(item: PlexMetadata, watched: Boolean) {
        val api = api ?: run { actionError = "Connect to a server to change watch status."; return }
        try {
            if (watched) api.scrobble(item.ratingKey) else api.unscrobble(item.ratingKey)
            contentVersion++
        } catch (e: CancellationException) { throw e } catch (e: Exception) { actionError = e.message }
    }

    fun imageUrl(path: String?, width: Int, height: Int): String? = browseAPI?.imageUrl(path, width, height)
}
