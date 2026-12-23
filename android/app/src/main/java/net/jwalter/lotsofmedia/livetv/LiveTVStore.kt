package net.jwalter.lotsofmedia.livetv

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.plex.LenientJson
import net.jwalter.lotsofmedia.plex.PlexServerApi
import net.jwalter.lotsofmedia.support.Storage
import java.io.File
import java.util.UUID

/** Guide, channels and recordings for the selected server's DVR. */
object LiveTVStore {
    /** How much guide is fetched at a time, and how far ahead it can go (seconds). */
    const val CHUNK = 4 * 3600L
    const val MAX_AHEAD = 24 * 3600L

    enum class RecordState { NONE, SCHEDULED, RECORDING, SERIES }

    @Serializable data class ChannelCollection(val name: String, val channelIDs: List<String>)
    @Serializable data class Tracked(val title: String, val endsAt: Long, val failed: Boolean, val serverID: String?)
    /** A series whose recordings should be downloaded once the show reaches the library. */
    @Serializable data class AutoDownloadPlan(val serverID: String, val title: String, val thumb: String?, val keep: Int, val guid: String)

    private var _favoritesOnly by mutableStateOf(false)
    var favoritesOnly: Boolean
        get() = _favoritesOnly
        set(v) { _favoritesOnly = v; if (v) _collectionFilter = null }
    private var _collectionFilter by mutableStateOf<String?>(null)
    /** Shows only the channels in this collection. */
    var collectionFilter: String?
        get() = _collectionFilter
        set(v) { _collectionFilter = v; if (v != null) _favoritesOnly = false }
    var channelQuery by mutableStateOf("")
    /** Shows only channels with this kind of program on (now and the next few hours). */
    var category by mutableStateOf<GuideCategory?>(null)

    var favoriteIDs by mutableStateOf<Set<String>>(emptySet()); private set
    var lastChannelID by mutableStateOf<String?>(null); private set
    var recentChannelIDs by mutableStateOf<List<String>>(emptyList()); private set
    var collections by mutableStateOf<List<ChannelCollection>>(emptyList()); private set

    var dvr by mutableStateOf<LiveDVR?>(null); private set
    var channels by mutableStateOf<List<LiveChannel>>(emptyList()); private set
    /** By channel ID, sorted by start. */
    var airings by mutableStateOf<Map<String, List<LiveAiring>>>(emptyMap()); private set
    var guideStart by mutableStateOf(slot(nowSeconds())); private set
    var loadedUntil by mutableStateOf(0L); private set
    var rules by mutableStateOf<List<LiveSubscription>>(emptyList()); private set
    var scheduled by mutableStateOf<List<ScheduledRecording>>(emptyList()); private set
    var isLoadingGuide by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set
    var serverID by mutableStateOf<String?>(null); private set
    var autoDownloads by mutableStateOf<Map<String, AutoDownloadPlan>>(emptyMap()); private set

    private var loadingMore = false
    private var guideRevision = UUID.randomUUID()
    private var contextToken: String? = null
    private var contextGeneration = UUID.randomUUID()
    private var tracked = mutableMapOf<String, Tracked>()
    private var loadedFiles = false

    val collectionNames: List<String> get() = collections.map { it.name }
    val lastChannel: LiveChannel? get() = channels.firstOrNull { it.id == lastChannelID }

    val visibleChannels: List<LiveChannel>
        get() {
            val collection = collectionFilter?.let { channels(inCollection = it).toSet() }
            val from = nowSeconds(); val to = from + 4 * 3600
            val query = channelQuery.trim()
            val cat = category
            return channels.filter { ch ->
                (!favoritesOnly || ch.id in favoriteIDs) &&
                    (collection?.contains(ch.id) ?: true) &&
                    (query.isEmpty() || "${ch.number} ${ch.title}".contains(query, ignoreCase = true)) &&
                    (cat == null || (airings[ch.id] ?: emptyList()).any { it.endsAt > from && it.beginsAt < to && cat.matches(it) })
            }
        }

    /** True once a DVR is found, and right away at launch for a server known to have one. */
    val isAvailable: Boolean
        get() {
            if (dvr != null) return true
            val id = serverID ?: AppState.selectedServerID ?: return false
            return Storage.bool(hasDVRKey(id))
        }

    private fun hasDVRKey(serverID: String) = "liveTV.hasDVR.$serverID"

    /** Start of the half hour containing `sec` (guide columns begin on :00 and :30). */
    fun slot(sec: Long) = sec - sec % 1800

    // MARK: Channel collections

    fun channels(inCollection: String): List<String> = collections.firstOrNull { it.name == inCollection }?.channelIDs ?: emptyList()

    fun createCollection(name: String, channelID: String? = null) {
        val n = name.trim()
        if (n.isEmpty()) return
        if (collections.none { it.name.equals(n, ignoreCase = true) }) collections = collections + ChannelCollection(n, emptyList())
        if (channelID != null && channelID !in channels(n)) toggle(channelID, n) else saveCollections()
    }

    fun deleteCollection(name: String) {
        collections = collections.filter { it.name != name }
        if (collectionFilter == name) collectionFilter = null
        saveCollections()
    }

    fun toggle(channelID: String, inCollection: String) {
        val i = collections.indexOfFirst { it.name.equals(inCollection, ignoreCase = true) }
        if (i < 0) return
        val c = collections[i]
        val ids = if (channelID in c.channelIDs) c.channelIDs - channelID else c.channelIDs + channelID
        collections = collections.toMutableList().also { it[i] = c.copy(channelIDs = ids) }
        saveCollections()
    }

    private fun collectionsKey(serverID: String) = "live.collections.$serverID"
    private fun loadCollections(serverID: String) {
        collections = Storage.string(collectionsKey(serverID))?.let {
            runCatching { LenientJson.decodeFromString<List<ChannelCollection>>(it) }.getOrNull()
        } ?: emptyList()
    }
    private fun saveCollections() {
        val id = serverID ?: return
        Storage.setString(collectionsKey(id), LenientJson.encodeToString(collections))
    }

    /**
     * Recent channels and the last channel are each profile's own (favorites and collections are
     * the household's): keyed by server and the profile in use.
     */
    private fun profileKey(prefix: String, serverID: String): String {
        val profile = Storage.string("currentUserUUID") ?: return prefix + serverID
        return "$prefix$serverID|$profile"
    }
    private fun recentChannels(serverID: String): List<String> =
        (Storage.string(profileKey("live.recent.", serverID)) ?: Storage.string("live.recent.$serverID"))
            ?.split("\n")?.filter { it.isNotEmpty() } ?: emptyList()
    private fun lastChannel(serverID: String) =
        Storage.string(profileKey("live.lastChannel.", serverID)) ?: Storage.string("live.lastChannel.$serverID")

    fun toggleFavorite(channel: LiveChannel) {
        favoriteIDs = if (channel.id in favoriteIDs) favoriteIDs - channel.id else favoriteIDs + channel.id
        serverID?.let { Storage.setString("live.favorites.$it", favoriteIDs.joinToString("\n")) }
    }

    fun rememberChannel(id: String, serverID: String) {
        Storage.setString(profileKey("live.lastChannel.", serverID), id)
        val recent = (listOf(id) + recentChannels(serverID).filter { it != id }).take(8)
        Storage.setString(profileKey("live.recent.", serverID), recent.joinToString("\n"))
        if (this.serverID == serverID) { lastChannelID = id; recentChannelIDs = recent }
    }

    fun conflictMessage(airing: LiveAiring): String? {
        val tuners = dvr?.tunerCount ?: return null
        if (tuners <= 0) return null
        val others = scheduled.filter { it.status == "scheduled" || it.status == "inprogress" }.mapNotNull { it.airing }
        if (!RecordingConflict.hasConflict(airing, others, tuners)) return null
        return "Potential recording conflict: all $tuners tuners are scheduled during this airing. Check Other Airings before recording. Live viewing also uses a tuner."
    }

    // MARK: Loading

    fun clearSession() {
        contextGeneration = UUID.randomUUID()
        serverID = null; contextToken = null
        favoriteIDs = emptySet(); lastChannelID = null; recentChannelIDs = emptyList(); favoritesOnly = false; channelQuery = ""
        collections = emptyList(); collectionFilter = null; category = null
        dvr = null; channels = emptyList(); airings = emptyMap(); rules = emptyList(); scheduled = emptyList()
        loadedUntil = 0; error = null; isLoadingGuide = false; loadingMore = false
    }

    private fun matches(api: PlexServerApi) = serverID == api.serverID && contextToken == api.token

    /** Checks the server for a DVR and loads channels, the guide and recordings. */
    suspend fun refresh(api: PlexServerApi, force: Boolean = false) {
        loadFiles()
        if (sampleRequested) { loadSample(api.serverID); return }
        if (!matches(api)) {
            clearSession()
            contextToken = api.token
            serverID = api.serverID
            favoriteIDs = Storage.string("live.favorites.${api.serverID}")?.split("\n")?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()
            loadCollections(api.serverID)
            recentChannelIDs = recentChannels(api.serverID)
            lastChannelID = lastChannel(api.serverID)
        }
        var generation = contextGeneration
        error = null
        try {
            val found = api.liveDVRs().firstOrNull { it.epgIdentifier.isNotEmpty() }
            if (generation != contextGeneration) return
            if (dvr?.key != found?.key || dvr?.epgIdentifier != found?.epgIdentifier) {
                contextGeneration = UUID.randomUUID()
                generation = contextGeneration
                guideRevision = UUID.randomUUID()
                channels = emptyList()
                airings = emptyMap()
                rules = emptyList()
                scheduled = emptyList()
                loadedUntil = 0
                isLoadingGuide = false
                loadingMore = false
            }
            if (found == null) {
                dvr = null; channels = emptyList(); airings = emptyMap(); loadedUntil = 0
                guideRevision = UUID.randomUUID()
                Storage.setBool(hasDVRKey(api.serverID), false)
                return
            }
            dvr = found
            Storage.setBool(hasDVRKey(api.serverID), true)
            if (channels.isEmpty() || force) {
                val loaded = api.liveChannels(found.epgIdentifier)
                if (generation != contextGeneration) return
                channels = loaded
            }
            if (channels.isEmpty()) { error = "Your server's DVR has no channels."; return }
            // A stale guide (left open for a while) restarts at the current half hour.
            val currentSlot = slot(nowSeconds())
            if (force || currentSlot != guideStart || loadedUntil < nowSeconds() + 3600) reloadGuide(api, currentSlot)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (generation != contextGeneration) return
            // Keep the remembered answer; the tab shows this error and pull-to-refresh retries.
            error = e.message ?: "Couldn't load Live TV."
        }
        if (generation != contextGeneration) return
        refreshRecordings(api)
    }

    private suspend fun reloadGuide(api: PlexServerApi, start: Long) {
        val dvr = dvr ?: return
        if (isLoadingGuide) return
        val generation = contextGeneration
        isLoadingGuide = true
        val end = start + CHUNK
        try {
            val list = api.liveGrid(dvr.epgIdentifier, start, end)
            if (generation != contextGeneration) return
            guideRevision = UUID.randomUUID()
            guideStart = start
            airings = group(list)
            loadedUntil = end
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (generation == contextGeneration) error = "Couldn't load the guide. ${e.message ?: ""}".trim()
        } finally {
            if (generation == contextGeneration) isLoadingGuide = false
        }
    }

    /** Extends the guide to the right as the user scrolls. */
    suspend fun loadMore(api: PlexServerApi) {
        val dvr = dvr ?: return
        if (!matches(api) || loadedUntil == 0L || isLoadingGuide || loadingMore || loadedUntil >= guideStart + MAX_AHEAD) return
        val generation = contextGeneration
        loadingMore = true
        try {
            val revision = guideRevision
            val from = loadedUntil
            val end = from + CHUNK
            val list = runCatching { api.liveGrid(dvr.epgIdentifier, from, end) }.getOrNull() ?: return
            if (generation != contextGeneration || revision != guideRevision) return
            val merged = airings.toMutableMap()
            for ((ch, items) in group(list)) {
                val row = (merged[ch] ?: emptyList()).toMutableList()
                val known = row.map { it.id }.toMutableSet()
                items.filter { known.add(it.id) }.forEach(row::add)
                merged[ch] = row.sortedBy { it.beginsAt }
            }
            airings = merged
            loadedUntil = end
        } finally {
            if (generation == contextGeneration) loadingMore = false
        }
    }

    private fun group(list: List<LiveAiring>): Map<String, List<LiveAiring>> =
        list.groupBy { it.channelID }.mapValues { (_, row) ->
            val seen = mutableSetOf<String>()
            row.sortedBy { it.beginsAt }.filter { seen.add(it.id) }
        }

    // MARK: Lookups

    fun channel(id: String) = channels.firstOrNull { it.id == id }
    fun current(channelID: String, at: Long = nowSeconds()) = airings[channelID]?.firstOrNull { it.isOnAir(at) }
    fun next(channelID: String, after: Long = nowSeconds()) = airings[channelID]?.firstOrNull { it.beginsAt > after }

    fun recordState(airing: LiveAiring): RecordState {
        scheduled.firstOrNull { it.airing?.channelID == airing.channelID && it.airing.beginsAt == airing.beginsAt }?.let {
            return if (it.isRecording) RecordState.RECORDING else RecordState.SCHEDULED
        }
        val show = airing.grandparentGuid
        if (show != null && rules.any { it.isSeries && it.guid == show }) return RecordState.SERIES
        return RecordState.NONE
    }

    /** The rule that schedules this exact airing, if it's a one-off. */
    fun oneShotRule(airing: LiveAiring): LiveSubscription? =
        rules.firstOrNull { r -> !r.isSeries && r.upcoming.any { it.airing?.beginsAt == airing.beginsAt && it.airing.channelID == airing.channelID } }
            ?: rules.firstOrNull { !it.isSeries && it.guid != null && it.guid == airing.guid }

    fun seriesRule(airing: LiveAiring): LiveSubscription? {
        val show = airing.grandparentGuid ?: return null
        return rules.firstOrNull { it.isSeries && it.guid == show }
    }

    // MARK: Recording

    suspend fun refreshRecordings(api: PlexServerApi) {
        val generation = contextGeneration
        val updatedRules = runCatching { api.recordingRules() }.getOrNull()
        if (generation != contextGeneration) return
        if (updatedRules != null && matches(api)) rules = updatedRules
        runCatching { api.scheduledRecordings() }.getOrNull()?.let { list ->
            if (generation != contextGeneration) return
            val sorted = list.sortedBy { it.airing?.beginsAt ?: Long.MAX_VALUE }
            if (matches(api)) scheduled = sorted
            noteRecordingProgress(sorted, api.serverID)
        }
        if (generation == contextGeneration) setUpAutoDownloads(api)
    }

    suspend fun record(option: RecordingOption, prefs: Map<String, String>, airing: LiveAiring, autoDownload: Int?, api: PlexServerApi) {
        var location: String? = null
        val section = option.targetLibrarySectionID
        if (option.targetSectionLocationID == null && section != null) location = api.sectionLocationID(section)
        api.createRecording(option, prefs, location)
        val show = airing.grandparentGuid ?: airing.guid
        if (autoDownload != null && show != null) {
            autoDownloads = autoDownloads + (scopedKey(api.serverID, show) to AutoDownloadPlan(api.serverID, airing.showTitle, airing.poster, autoDownload, show))
            persistAutoDownloads()
        }
        refreshRecordings(api)
    }

    suspend fun cancel(rule: LiveSubscription, api: PlexServerApi) {
        api.deleteRecording(rule.id)
        rule.guid?.let { guid ->
            val key = scopedKey(api.serverID, guid)
            if (key in autoDownloads) { autoDownloads = autoDownloads - key; persistAutoDownloads() }
        }
        refreshRecordings(api)
    }

    suspend fun update(rule: LiveSubscription, prefs: Map<String, String>, api: PlexServerApi) {
        api.updateRecording(rule.id, prefs)
        refreshRecordings(api)
    }

    // MARK: Finished-recording alerts

    fun scopedKey(serverID: String, id: String) = "${serverID.length}:$serverID$id"

    private fun noteRecordingProgress(recordings: List<ScheduledRecording>, serverID: String) {
        val now = nowSeconds()
        val current = mutableSetOf<String>()
        for (grab in recordings) {
            val a = grab.airing ?: continue
            val id = scopedKey(serverID, grab.id)
            current += id
            val title = if (a.isEpisode) listOfNotNull(a.showTitle, a.episodeLine).joinToString(" · ") else a.title
            tracked[id] = Tracked(title, a.endsAt, grab.status == "error", serverID)
        }
        tracked.filter { it.value.serverID == serverID && it.key !in current }.forEach { (id, t) ->
            // Gone from the schedule after its end time: it finished. Gone earlier: cancelled.
            if (now >= t.endsAt - 120) {
                Notifier.post(id, if (t.failed) "Recording failed" else "Recording finished",
                    if (t.failed) "${t.title} couldn't be recorded." else "${t.title} is ready to watch.")
            }
            tracked.remove(id)
        }
        save("live-tracked.json", LenientJson.encodeToString(tracked.toMap()))
    }

    // MARK: Downloading recordings

    /** The first recording creates the show in the library; then Smart Downloads takes over. */
    private suspend fun setUpAutoDownloads(api: PlexServerApi) {
        for ((key, plan) in autoDownloads) {
            if (plan.serverID != api.serverID) continue
            val show = api.libraryShow(plan.guid) ?: continue
            if (!net.jwalter.lotsofmedia.plex.ServerDirectory.authorizes(api) || key !in autoDownloads) return
            net.jwalter.lotsofmedia.downloads.SmartDownloads.set(net.jwalter.lotsofmedia.downloads.SmartDownloadRule(
                plan.serverID, show.ratingKey, show.title, show.thumb, plan.keep, deleteWatched = true))
            autoDownloads = autoDownloads - key
            persistAutoDownloads()
        }
    }

    fun autoDownloadKeep(showGuid: String?): Int? {
        val id = serverID ?: return null
        return showGuid?.let { autoDownloads[scopedKey(id, it)]?.keep }
    }

    private fun persistAutoDownloads() = save("live-autodownload.json", LenientJson.encodeToString(autoDownloads))

    // MARK: Sample guide (debug builds only)

    /** Debug builds launched with `--ez liveSample true` show a made-up guide on servers without a DVR. */
    var sampleRequested = false

    private fun loadSample(serverID: String) {
        if (!net.jwalter.lotsofmedia.BuildConfig.DEBUG) return
        if (this.serverID == serverID && channels.isNotEmpty()) return
        val names = listOf("Metro News", "City Sports", "Kids Zone", "Classic Cinema", "Nature HD", "Laugh Track",
            "Food Network East", "History Now", "Sports Extra", "Movie Vault", "Science Channel One", "Family Time",
            "World News 24", "Home & Garden", "Music Live", "Retro TV")
        val shows = mapOf(
            "News" to listOf(Triple("Morning Report", "News", 60), Triple("Midday Update", "News", 30), Triple("Evening News", "News", 30), Triple("Newsnight", "News", 60)),
            "Sports" to listOf(Triple("Game Night Live", "Sports", 180), Triple("Sports Desk", "Sports", 30), Triple("College Football", "Sports", 210), Triple("Highlights", "Sports", 30)),
            "Kids" to listOf(Triple("Space Pups", "Children", 30), Triple("The Doodle Club", "Animation", 30), Triple("Wild Wonders", "Children", 30), Triple("Robot Pals", "Animation", 30)),
            "Movies" to listOf(Triple("The Long Road", "Drama", 120), Triple("Midnight Heist", "Action", 110), Triple("Summer in Paris", "Romance", 100), Triple("Starfall", "Science Fiction", 130)),
            "Nature" to listOf(Triple("Ocean Giants", "Documentary", 60), Triple("Desert Life", "Documentary", 60), Triple("Wild Planet", "Documentary", 30)),
            "Comedy" to listOf(Triple("The Neighbors", "Comedy", 30), Triple("Office Hours", "Comedy", 30), Triple("Stand-Up Tonight", "Comedy", 60)),
        )
        val kinds = listOf("News", "Sports", "Kids", "Movies", "Nature", "Comedy", "Nature", "Nature", "Sports", "Movies", "Nature", "Kids",
            "News", "Comedy", "Comedy", "Comedy")
        val start = slot(nowSeconds()) - 3 * 3600
        val chans = mutableListOf<LiveChannel>()
        val list = mutableListOf<LiveAiring>()
        names.forEachIndexed { i, name ->
            val id = "sample-$i"; val number = "${i * 2 + 2}.1"
            chans += LiveChannel(id, number, name, null, null, true)
            val programs = shows.getValue(kinds[i])
            var t = start; var n = i
            while (t < start + 12 * 3600) {
                val (title, genre, minutes) = programs[n % programs.size]
                val end = t + minutes * 60
                val movie = kinds[i] == "Movies"
                list += LiveAiring("$id-$n", null, "sample://$title", if (movie) null else "sample://show/$title", if (movie) "movie" else "episode",
                    title, if (movie) null else title, "A sample listing for trying out the guide.", null, null, null, null, null, null, null, null,
                    listOf(genre), t, end, id, name, number, null, false, null)
                t = end; n++
            }
        }
        clearSession()
        this.serverID = serverID
        channels = chans
        airings = group(list)
        guideStart = slot(nowSeconds())
        loadedUntil = start + 12 * 3600
        dvr = LiveDVR("sample", "sample", "Sample", 2, null)
        favoriteIDs = Storage.string("live.favorites.$serverID")?.split("\n")?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()
        loadCollections(serverID)
        recentChannelIDs = recentChannels(serverID)
        lastChannelID = lastChannel(serverID)
    }

    // MARK: Persistence

    private fun file(name: String) = File(AppState.context.filesDir, name)
    private fun save(name: String, text: String) { runCatching { file(name).writeText(text) } }
    private fun loadFiles() {
        if (loadedFiles) return
        loadedFiles = true
        runCatching { tracked = LenientJson.decodeFromString<Map<String, Tracked>>(file("live-tracked.json").readText()).filterValues { it.serverID != null }.toMutableMap() }
        runCatching { autoDownloads = LenientJson.decodeFromString<Map<String, AutoDownloadPlan>>(file("live-autodownload.json").readText()) }
    }
}

/** Local notifications (recording finished). */
object Notifier {
    private const val CHANNEL = "recordings"

    fun canPost(): Boolean = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(AppState.context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun post(id: String, title: String, body: String) {
        val context = AppState.context
        if (!canPost()) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel(CHANNEL, "Recordings", NotificationManager.IMPORTANCE_DEFAULT))
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title).setContentText(body).setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(id.hashCode(), n)
        } catch (_: SecurityException) {
            // The viewer can revoke permission between the check and delivery.
        }
    }
}
