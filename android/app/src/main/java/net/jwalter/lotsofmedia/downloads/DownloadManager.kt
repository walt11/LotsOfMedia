package net.jwalter.lotsofmedia.downloads

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.StatFs
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import android.util.AtomicFile
import kotlinx.serialization.SerialName
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import net.jwalter.lotsofmedia.R
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.playback.PlaybackDecider
import net.jwalter.lotsofmedia.plex.Http
import net.jwalter.lotsofmedia.plex.Http.await
import net.jwalter.lotsofmedia.plex.Kind
import net.jwalter.lotsofmedia.plex.LenientJson
import net.jwalter.lotsofmedia.plex.PlexClient
import net.jwalter.lotsofmedia.plex.PlexError
import net.jwalter.lotsofmedia.plex.PlexMetadata
import net.jwalter.lotsofmedia.plex.PlexServerApi
import net.jwalter.lotsofmedia.plex.ServerDirectory
import net.jwalter.lotsofmedia.plex.parseObject
import net.jwalter.lotsofmedia.support.Storage
import okhttp3.Request
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

enum class DownloadQuality(val label: String, val targetHeight: Int?, val bitrate: Int?, val resolution: String?) {
    ORIGINAL("Original Quality", null, null, null),
    HIGH("1080p (10 Mbps)", 1080, 10_000, "1920x1080"),
    MEDIUM("720p (4 Mbps)", 720, 4_000, "1280x720"),
    LOW("480p (1.5 Mbps)", 480, 1_500, "854x480");

    val detail: String get() = if (this == ORIGINAL) "Full quality, as the original file. Formats this device can't play are converted by your server automatically"
        else "Smaller file, converted by your server before downloading"
}

@Serializable
data class ViewerProgress(
    val offset: Int, val watched: Boolean, val pending: Boolean,
    val completedAt: Long? = null, val revision: String = UUID.randomUUID().toString()
)

internal fun viewerKey(serverID: String): String {
    val server = ServerDirectory.server(serverID)
    return if (server?.isJellyfin == true) server.jellyfinUserID?.let { "jf:$it" } ?: "local"
        else AppState.currentUserID?.let { "plex:$it" } ?: "local"
}

@Serializable
data class DownloadRecord(
    val id: String,
    val serverID: String,
    val ratingKey: String,
    /** The server's JSON for the item, so its page and player work offline. */
    val metadataJson: String,
    val quality: DownloadQuality = DownloadQuality.ORIGINAL,
    var state: State = State.QUEUED,
    var totalBytes: Long? = null,
    var receivedBytes: Long = 0,
    var fileName: String? = null,
    var queueID: Int? = null,
    var queueItemID: Int? = null,
    var conversionProgress: Double? = null,
    var error: String? = null,
    var mediaID: Int? = null,
    var addedAt: Long = System.currentTimeMillis(),
    @SerialName("viewOffset") val legacyOffset: Int? = null,
    var viewers: Map<String, ViewerProgress> = emptyMap(),
    var validator: String? = null,
    @SerialName("watched") val legacyWatched: Boolean = false,
    /** Legacy data without an owner stays local and blocks automatic deletion. */
    var unsyncedOffset: Int? = null,
    /** Paused by the storage limit; retried when space frees up or the limit changes. */
    var waitingForSpace: Boolean = false,
) {
    enum class State { QUEUED, PREPARING, DOWNLOADING, PAUSED, COMPLETED, FAILED }

    val progress get() = viewers[viewerKey(serverID)]
    val viewOffset get() = progress?.offset ?: legacyOffset.takeIf { viewerKey(serverID) == "local" }
    val watched get() = progress?.watched ?: (viewerKey(serverID) == "local" && legacyWatched)
    val pending get() = unsyncedOffset != null || viewers.values.any { it.pending }
    fun expiredFor(owner: String, cutoff: Long): Boolean {
        val saved = viewers[owner] ?: return false
        return state == State.COMPLETED && !pending && saved.watched && saved.offset == 0 &&
            (saved.completedAt ?: Long.MAX_VALUE) < cutoff
    }

    fun acknowledge(owner: String, revision: String): DownloadRecord {
        val saved = viewers[owner]?.takeIf { it.revision == revision } ?: return this
        return copy(viewers = viewers + (owner to saved.copy(pending = false)))
    }
    val metadata: PlexMetadata
        get() = (parseObject(metadataJson)?.let(PlexMetadata::from) ?: PlexMetadata(ratingKey = ratingKey, title = "Download"))
            .copy(viewOffset = viewOffset, viewCount = if (watched) 1 else 0, playbackServerID = serverID, playbackMediaID = mediaID)
    val isAudio get() = metadata.kind == Kind.TRACK
    val fraction: Double get() = totalBytes?.takeIf { it > 0 }?.let { receivedBytes.toDouble() / it } ?: 0.0
}

/**
 * Downloads for offline viewing and listening: the original file when this device plays it, else
 * a copy converted by the server (PMS download queue), resumable after interruptions.
 */
@SuppressLint("StaticFieldLeak")
object DownloadManager {
    private lateinit var context: Context
    private val serializer = ListSerializer(DownloadRecord.serializer())
    var records by mutableStateOf<List<DownloadRecord>>(emptyList()); private set
    var defaultQuality by mutableStateOf(DownloadQuality.ORIGINAL); private set
    var allowCellular by mutableStateOf(false); private set
    var chargingOnly by mutableStateOf(false); private set
    var removeWatchedAfterDays by mutableStateOf(0); private set
    var storageCapGB by mutableStateOf(0); private set
    var freeSpaceWithWatched by mutableStateOf(true); private set
    private var worker: Job? = null
    private var current: String? = null

    val mediaDir: File get() = File(context.getExternalFilesDir(null) ?: context.filesDir, "media").apply { mkdirs() }
    private val artDir: File get() = File(context.filesDir, "download-art").apply { mkdirs() }
    private val recordsFile: File get() = File(context.filesDir, "downloads.json")

    private val writes = Channel<List<DownloadRecord>>(Channel.CONFLATED)
    private val syncLock = Mutex()
    private fun read(file: File) = runCatching {
        LenientJson.decodeFromString(serializer, AtomicFile(file).readFully().decodeToString())
    }.getOrNull()

    private fun write(file: File, data: ByteArray) {
        val target = AtomicFile(file)
        val stream = target.startWrite()
        try {
            stream.write(data)
            target.finishWrite(stream)
        } catch (e: Exception) {
            target.failWrite(stream)
            throw e
        }
    }

    fun init(context: Context) {
        this.context = context.applicationContext
        val backup = File(context.filesDir, "downloads.previous.json")
        val primary = read(recordsFile)
        val recovered = primary ?: read(backup)
        var canPersist = true
        if (primary == null && recordsFile.exists()) {
            if (!recordsFile.renameTo(File(context.filesDir, "downloads.invalid-" + UUID.randomUUID()))) {
                // Leave the damaged file untouched; skip the writer but still load settings below.
                AppState.actionError = "Cannot preserve damaged downloads inventory. Check available storage."
                canPersist = false
            }
        }
        if (canPersist) AppState.scope.launch(Dispatchers.IO) {
            var previous = recovered
            for (snapshot in writes) {
                try {
                    previous?.let { write(backup, LenientJson.encodeToString(serializer, it).encodeToByteArray()) }
                    write(recordsFile, LenientJson.encodeToString(serializer, snapshot).encodeToByteArray())
                    previous = snapshot
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) { AppState.actionError = "Could not save downloads. Check available storage." }
                }
            }
        }
        records = recovered.orEmpty()
            .map { if (it.state == DownloadRecord.State.DOWNLOADING || it.state == DownloadRecord.State.PREPARING) it.copy(state = DownloadRecord.State.QUEUED) else it }
        defaultQuality = runCatching { DownloadQuality.valueOf(Storage.string("downloadQuality") ?: "ORIGINAL") }.getOrDefault(DownloadQuality.ORIGINAL)
        allowCellular = Storage.bool("downloadAllowCellular")
        chargingOnly = Storage.bool("downloadChargingOnly")
        removeWatchedAfterDays = Storage.string("removeWatchedAfterDays")?.toIntOrNull() ?: 0
        storageCapGB = Storage.string("storageCapGB")?.toIntOrNull() ?: 0
        freeSpaceWithWatched = Storage.string("downloads.freeWatched")?.toBooleanStrictOrNull() ?: true
    }

    fun setQuality(q: DownloadQuality) { defaultQuality = q; Storage.setString("downloadQuality", q.name) }
    fun updateAllowCellular(v: Boolean) { allowCellular = v; Storage.setBool("downloadAllowCellular", v); pump() }
    fun updateChargingOnly(v: Boolean) { chargingOnly = v; Storage.setBool("downloadChargingOnly", v); pump() }
    fun updateRemoveWatchedAfterDays(v: Int) { removeWatchedAfterDays = v; Storage.setString("removeWatchedAfterDays", "$v") }
    fun updateStorageCapGB(v: Int) { storageCapGB = v; Storage.setString("storageCapGB", "$v"); resumeWaitingForSpace() }
    fun updateFreeSpaceWithWatched(v: Boolean) { freeSpaceWithWatched = v; Storage.setString("downloads.freeWatched", "$v"); resumeWaitingForSpace() }

    private fun save() {
        writes.trySend(records)
    }

    private fun update(id: String, change: (DownloadRecord) -> DownloadRecord) {
        records = records.map { if (it.id == id) change(it.copy()) else it }
        save()
    }

    fun record(serverID: String, ratingKey: String) = records.firstOrNull { it.serverID == serverID && it.ratingKey == ratingKey }
    fun localFile(record: DownloadRecord): File? =
        record.fileName?.let { File(mediaDir, it) }?.takeIf { record.state == DownloadRecord.State.COMPLETED && it.exists() }
    /** Downloads of the episodes or tracks inside a show, season, album or artist. */
    fun recordsUnder(item: PlexMetadata, serverID: String): List<DownloadRecord> = records.filter { r ->
        r.serverID == serverID && (r.metadata.parentRatingKey == item.ratingKey || r.metadata.grandparentRatingKey == item.ratingKey)
    }

    fun artFile(id: String): File = File(artDir, "$id.jpg")
    fun usedBytes(): Long = mediaDir.listFiles()?.sumOf { it.length() } ?: 0
    fun freeBytes(): Long = runCatching { StatFs(mediaDir.path).availableBytes }.getOrDefault(0)

    /** Download an item, or every episode / track inside a show, season, album or artist. */
    fun download(item: PlexMetadata, quality: DownloadQuality = defaultQuality, unwatchedOnly: Boolean = false) {
        val api = AppState.api ?: run { AppState.actionError = "Connect to your server to start a new download."; return }
        val serverID = api.serverID
        if (item.isLeaf) { add(item, serverID, quality); return }
        AppState.scope.launch {
            val leaves = runCatching { api.allLeaves(item.ratingKey) }.getOrElse { AppState.actionError = it.message; return@launch }
            leaves.filter { (it.isPlayableVideo || it.kind == Kind.TRACK) && (!unwatchedOnly || (it.viewCount ?: 0) == 0) }
                .forEach { add(it, serverID, quality) }
        }
    }

    /** Queues items from a given server (Smart Downloads, recordings), skipping ones already downloaded. */
    fun enqueue(items: List<PlexMetadata>, serverID: String, quality: DownloadQuality = defaultQuality) {
        items.filter { it.isPlayableVideo || it.kind == Kind.TRACK }.forEach { add(it, serverID, quality) }
    }

    private fun add(item: PlexMetadata, serverID: String, quality: DownloadQuality) {
        if (record(serverID, item.ratingKey) != null) return
        val json = item.raw?.toString() ?: return
        val rec = DownloadRecord(UUID.randomUUID().toString(), serverID, item.ratingKey, json, quality,
            mediaID = item.primaryMedia?.id, viewers = mapOf(viewerKey(serverID) to ViewerProgress(item.viewOffset ?: 0, item.isWatched, false)))
        records = records + rec
        save()
        pump()
    }

    fun pause(id: String) {
        update(id) { it.state = DownloadRecord.State.PAUSED; it }
        if (current == id) worker?.cancel()
    }

    fun resume(id: String) {
        update(id) { if (it.state == DownloadRecord.State.PAUSED || it.state == DownloadRecord.State.FAILED) { it.state = DownloadRecord.State.QUEUED; it.error = null }; it }
        pump()
    }

    fun delete(id: String) {
        val rec = records.firstOrNull { it.id == id } ?: return
        if (current == id) worker?.cancel()
        records = records.filter { it.id != id }
        save()
        rec.fileName?.let { File(mediaDir, it).delete() }
        artFile(id).delete()
        val api = ServerDirectory.api(rec.serverID)
        if (rec.queueID != null && rec.queueItemID != null && api != null) {
            AppState.scope.launch { runCatching { api.data("/downloadQueue/${rec.queueID}/items/${rec.queueItemID}", method = "DELETE", timeoutSeconds = 8) } }
        }
        resumeWaitingForSpace()
        pump()
    }

    // MARK: Storage limit

    private class ParkedForSpace : Exception()

    private fun committedBytes(excluding: String): Long = records
        .filter { it.id != excluding && it.state != DownloadRecord.State.FAILED }
        .sumOf { it.totalBytes ?: it.receivedBytes }

    private fun isFullyWatched(r: DownloadRecord) = r.watched && (r.viewOffset ?: 0) == 0

    /**
     * Ensures `bytes` fits under the storage limit, removing the oldest watched downloads if allowed (and only when
     * that makes enough room). Returns false, with the download paused and explained, when it can't.
     */
    private fun makeRoom(id: String, bytes: Long): Boolean {
        if (storageCapGB <= 0) return true
        val cap = storageCapGB.toLong() * 1_073_741_824L
        var overBy = committedBytes(id) + bytes - cap
        if (overBy > 0 && freeSpaceWithWatched) {
            val candidates = records
                .filter { it.id != id && it.state == DownloadRecord.State.COMPLETED && !it.pending && isFullyWatched(it) }
                .sortedBy { it.addedAt }
            if (candidates.sumOf { it.totalBytes ?: 0 } >= overBy) {
                val remove = mutableListOf<String>()
                for (r in candidates) {
                    if (overBy <= 0) break
                    overBy -= r.totalBytes ?: 0
                    remove += r.id
                }
                remove.forEach(::deleteQuietly)
            }
        }
        if (overBy <= 0) return true
        update(id) {
            it.state = DownloadRecord.State.PAUSED
            it.waitingForSpace = true
            it.error = "Storage limit reached ($storageCapGB GB). Remove downloads or raise the limit in Settings."
            it
        }
        return false
    }

    /** Removing to make room: no retrying of parked downloads, which would loop. */
    private fun deleteQuietly(id: String) {
        val rec = records.firstOrNull { it.id == id } ?: return
        records = records.filter { it.id != id }
        save()
        rec.fileName?.let { File(mediaDir, it).delete() }
        artFile(id).delete()
    }

    /** Something freed up space or the limit changed: retry parked downloads. */
    private fun resumeWaitingForSpace() {
        val parked = records.filter { it.waitingForSpace }
        if (parked.isEmpty()) return
        records = records.map { if (it.waitingForSpace) it.copy(waitingForSpace = false, state = DownloadRecord.State.QUEUED, error = null) else it }
        save()
        pump()
    }

    fun deleteMany(ids: List<String>) = ids.forEach(::delete)
    fun deleteAll() = records.map { it.id }.forEach(::delete)

    /** Watch position for a download, kept locally and sent to the server when it's reachable. */
    fun saveProgress(serverID: String, ratingKey: String, offsetMs: Int, watched: Boolean, owner: String) {
        val rec = record(serverID, ratingKey) ?: return
        val change = ViewerProgress(if (watched) 0 else offsetMs, watched, true,
            if (watched) rec.viewers[owner]?.completedAt ?: System.currentTimeMillis() else null)
        update(rec.id) { it.copy(viewers = it.viewers + (owner to change)) }
    }

    suspend fun syncOfflineProgress() = syncLock.withLock {
        for (rec in records) {
            val owner = viewerKey(rec.serverID)
            val progress = rec.viewers[owner]?.takeIf { it.pending } ?: continue
            val api = ServerDirectory.api(rec.serverID) ?: continue
            if (owner == "local" || !ServerDirectory.authorizes(api)) continue
            try {
                if (progress.watched) api.scrobble(rec.ratingKey)
                else api.data("/:/progress", listOf("key" to rec.ratingKey, "identifier" to "com.plexapp.plugins.library", "time" to "${progress.offset}", "state" to "stopped"))
                update(rec.id) { it.acknowledge(owner, progress.revision) }
            } catch (e: CancellationException) { throw e } catch (_: Exception) {}
        }
    }

    /** Removes watched videos older than the chosen number of days. */
    fun cleanUpWatched() {
        val days = removeWatchedAfterDays
        if (days <= 0) return
        val cutoff = System.currentTimeMillis() - days * 86_400_000L
        records.filter { it.expiredFor(viewerKey(it.serverID), cutoff) && !it.isAudio }.forEach { delete(it.id) }
    }

    private fun canRunNow(): Boolean {
        if (!AppState.isNetworkConnected) return false
        if (AppState.isCellular && !allowCellular) return false
        if (chargingOnly) {
            val bm = context.getSystemService(BatteryManager::class.java)
            if (bm?.isCharging == false) return false
        }
        return true
    }

    val waitingReason: String?
        get() = when {
            records.none { it.state == DownloadRecord.State.QUEUED } -> null
            !AppState.isNetworkConnected -> "Waiting for a network connection"
            AppState.isCellular && !allowCellular -> "Waiting for Wi-Fi"
            chargingOnly && context.getSystemService(BatteryManager::class.java)?.isCharging == false -> "Waiting to charge"
            else -> null
        }

    /** Starts the next queued download, one at a time, in a foreground service. */
    fun pump() {
        if (worker != null) return
        val next = records.firstOrNull { it.state == DownloadRecord.State.QUEUED } ?: run { DownloadService.stop(context); return }
        if (!canRunNow()) return
        DownloadService.start(context)
        current = next.id
        val job = AppState.scope.launch(start = CoroutineStart.LAZY) {
            try { run(next.id) } catch (e: CancellationException) {
                records.firstOrNull { it.id == next.id }?.let { if (it.state == DownloadRecord.State.DOWNLOADING || it.state == DownloadRecord.State.PREPARING) update(it.id) { r -> r.state = DownloadRecord.State.QUEUED; r } }
            } catch (e: ParkedForSpace) {
                // Already paused with an explanation; it resumes when room is made.
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                update(next.id) { it.state = DownloadRecord.State.FAILED; it.error = e.message ?: "Download failed"; it }
            }
        }
        worker = job
        job.invokeOnCompletion {
            AppState.scope.launch {
                if (worker !== job) return@launch
                current = null
                worker = null
                if (canRunNow()) pump() else DownloadService.stop(context)
            }
        }
        job.start()
    }

    private suspend fun run(id: String) {
        val rec = records.firstOrNull { it.id == id } ?: return
        val api = ServerDirectory.api(rec.serverID)?.let { if (rec.serverID == AppState.selectedServerID) AppState.api ?: it else it } ?: throw PlexError.NoServer
        val item = rec.metadata
        downloadArt(api, item, id)
        currentCoroutineContext().ensureActive()
        val media = item.primaryMedia
        // Jellyfin has no conversion queue: its downloads are always the original file.
        val direct = item.primaryPart?.key != null && (api.isJellyfin ||
            (rec.quality == DownloadQuality.ORIGINAL && media != null && PlaybackDecider.canPlayOnDevice(media, item.kind)))
        val url: String
        val ext: String
        if (direct) {
            url = if (api.isJellyfin) api.url(item.primaryPart!!.key!!, includeToken = true) else api.url(item.primaryPart!!.key!!, PlexClient.queryItems(api.token) + ("download" to "1"))
            ext = item.primaryPart?.container ?: media?.container ?: "mp4"
        } else {
            update(id) { it.state = DownloadRecord.State.PREPARING; it }
            val (queueID, itemID) = rec.queueID?.let { q -> rec.queueItemID?.let { q to it } } ?: enqueueConversion(api, item, rec.quality).also { (q, i) ->
                update(id) { it.queueID = q; it.queueItemID = i; it }
            }
            while (true) {
                val status = api.container("/downloadQueue/$queueID/items/$itemID").downloadQueueItems.firstOrNull()
                when (status?.status) {
                    "available" -> break
                    "error" -> throw PlexError.Unsupported(status.error ?: "The server couldn't convert this item.")
                    "expired" -> { api.data("/downloadQueue/$queueID/items/$itemID/restart", method = "POST") }
                    null -> throw PlexError.InvalidResponse
                }
                update(id) { it.conversionProgress = status?.progress; it }
                delay(3000)
            }
            url = api.url("/downloadQueue/$queueID/item/$itemID/media", PlexClient.queryItems(api.token))
            ext = if (item.kind == Kind.TRACK) "m4a" else "mp4"
        }
        val fileName = records.firstOrNull { it.id == id }?.fileName ?: "$id.$ext"
        update(id) { it.state = DownloadRecord.State.DOWNLOADING; it.fileName = fileName; it }
        transfer(url, api.token, File(mediaDir, fileName), id)
        update(id) { it.state = DownloadRecord.State.COMPLETED; it.conversionProgress = null; it.receivedBytes = it.totalBytes ?: it.receivedBytes; it }
        cleanUpWatched()
    }

    private suspend fun enqueueConversion(api: PlexServerApi, item: PlexMetadata, quality: DownloadQuality): Pair<Int, Int> {
        val queue = api.container("/downloadQueue", method = "POST").downloadQueueIDs.firstOrNull() ?: throw PlexError.Unsupported(
            "This Plex server can't convert downloads. Update Plex Media Server, or choose a file this device plays.")
        val caps = if (quality.bitrate != null) listOf("videoBitrate" to "${quality.bitrate}", "peakBitrate" to "${quality.bitrate}", "videoResolution" to quality.resolution!!)
            else listOf("videoBitrate" to "100000", "peakBitrate" to "100000")
        val mediaIndex = item.media.indexOfFirst { it.id == item.primaryMedia?.id }.coerceAtLeast(0)
        val profile = listOf(
            "add-transcode-target(type=videoProfile&context=static&protocol=http&container=mp4&videoCodec=h264,hevc&audioCodec=aac,ac3,eac3)",
            "add-transcode-target(type=musicProfile&context=static&protocol=http&container=mp4&audioCodec=aac)",
        ).joinToString("+")
        val added = api.container("/downloadQueue/$queue/add", caps + listOf(
            "keys" to "/library/metadata/${item.ratingKey}", "protocol" to "http", "directPlay" to "0", "directStream" to "1",
            "directStreamAudio" to "1", "videoQuality" to "100", "mediaIndex" to "$mediaIndex", "partIndex" to "0",
            "subtitles" to "auto", "location" to "lan",
        ), "POST", mapOf("X-Plex-Client-Profile-Extra" to profile))
        val itemID = added.addedQueueItemIDs.firstOrNull() ?: throw PlexError.InvalidResponse
        return queue to itemID
    }

    internal fun checkedRange(value: String?, start: Long): Pair<Long, Long> {
        val parts = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)").matchEntire(value.orEmpty())?.groupValues ?: throw PlexError.InvalidResponse
        val end = parts[2].toLongOrNull() ?: throw PlexError.InvalidResponse
        val total = parts[3].toLongOrNull() ?: throw PlexError.InvalidResponse
        if (parts[1].toLongOrNull() != start || end < start || end >= total) throw PlexError.InvalidResponse
        return end + 1 to total
    }

    /** Resumable transfer: continues from what's on disk with a Range request. */
    private suspend fun transfer(url: String, token: String?, file: File, id: String) = withContext(Dispatchers.IO) {
        val saved = withContext(Dispatchers.Main) { records.firstOrNull { it.id == id } } ?: throw CancellationException()
        var validator = saved.validator
        var have = if (validator != null && file.exists()) file.length() else 0L
        var expected = saved.totalBytes
        if (have >= (expected ?: Long.MAX_VALUE)) have = 0
        while (true) {
            val b = Request.Builder().url(url)
            PlexClient.headers(token).forEach { (k, v) -> b.header(k, v) }
            b.header("Accept", "*/*")
            if (have > 0) b.header("Range", "bytes=$have-").header("If-Range", requireNotNull(validator))
            val client = Http.client.newBuilder().readTimeout(60, java.util.concurrent.TimeUnit.SECONDS).build()
            client.newCall(b.build()).await().use { r ->
                if (r.code == 503) throw PlexError.Unsupported("The server is busy. The download will try again.")
                if (r.code !in setOf(200, 206)) throw PlexError.Http(r.code, null)
                val resumed = r.code == 206
                val start = if (resumed) have else 0L
                val tag = r.header("ETag")?.takeUnless { it.startsWith("W/") } ?: r.header("Last-Modified")
                val range = if (resumed) checkedRange(r.header("Content-Range"), start) else null
                if (resumed && have > 0 && tag != null && tag != validator) throw PlexError.InvalidResponse
                validator = if (resumed) tag ?: validator else tag
                val total = range?.second ?: r.body?.contentLength()?.takeIf { it > 0 }
                if (resumed && have > 0 && expected != null && expected != total) throw PlexError.InvalidResponse
                expected = total
                withContext(Dispatchers.Main) {
                    update(id) { it.totalBytes = total; it.receivedBytes = start; it.validator = if (resumed) validator else null; it }
                }
                if (total != null && !withContext(Dispatchers.Main) { makeRoom(id, total) }) throw ParkedForSpace()
                val body = r.body ?: throw PlexError.InvalidResponse
                RandomAccessFile(file, "rw").use { out ->
                    if (!resumed) {
                        out.setLength(0)
                        withContext(Dispatchers.Main) { update(id) { it.copy(validator = validator) } }
                    }
                    out.seek(start)
                    val buffer = ByteArray(256 * 1024)
                    var received = start
                    var lastUpdate = 0L
                    body.byteStream().use { input ->
                        while (isActive) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            received += n
                            val now = System.currentTimeMillis()
                            if (now - lastUpdate > 500) {
                                lastUpdate = now
                                val got = received
                                withContext(Dispatchers.Main) {
                                    update(id) { it.receivedBytes = got; it }
                                    DownloadService.progress(context, records.firstOrNull { it.id == id })
                                }
                            }
                        }
                    }
                    if (!isActive) throw CancellationException()
                    if (received == 0L || received != (range?.first ?: total ?: received) || out.length() != received) throw PlexError.InvalidResponse
                    if (total == null || received == total) {
                        withContext(Dispatchers.Main) { update(id) { it.copy(totalBytes = received, receivedBytes = received) } }
                        return@withContext
                    }
                    if (validator == null) throw PlexError.InvalidResponse
                    have = received
                }
            }
        }
    }

    private suspend fun downloadArt(api: PlexServerApi, item: PlexMetadata, id: String) {
        val file = artFile(id)
        if (file.exists()) return
        val url = api.imageUrl(item.posterThumb ?: item.thumb, 400, 600) ?: return
        runCatching {
            val r = Http.client.newCall(Request.Builder().url(url).build()).await()
            r.use { resp -> if (resp.isSuccessful) resp.body?.bytes()?.let { bytes -> withContext(Dispatchers.IO) { file.writeBytes(bytes) } } }
        }
    }
}

/** Keeps downloads going while the app is in the background, with a progress notification. */
class DownloadService : Service() {
    companion object {
        private const val CHANNEL = "downloads"
        private const val ID = 42
        fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, DownloadService::class.java)) }
        }
        fun stop(context: Context) { context.stopService(Intent(context, DownloadService::class.java)) }

        fun progress(context: Context, rec: DownloadRecord?) {
            rec ?: return
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            runCatching { nm.notify(ID, notification(context, rec)) }
        }

        private fun notification(context: Context, rec: DownloadRecord?): Notification {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm?.createNotificationChannel(NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW))
            }
            val waiting = DownloadManager.records.count { it.state == DownloadRecord.State.QUEUED }
            return NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(rec?.metadata?.let { it.displayTitle + (it.subtitleLine?.let { s -> " · $s" } ?: "") } ?: "Downloading")
                .setContentText(if (waiting > 0) "$waiting more waiting" else context.getString(R.string.app_name))
                .setProgress(100, ((rec?.fraction ?: 0.0) * 100).toInt(), rec == null || rec.totalBytes == null)
                .setOngoing(true).setOnlyAlertOnce(true)
                .build()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val n = notification(this, null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(ID, n)
        return START_NOT_STICKY
    }
}
