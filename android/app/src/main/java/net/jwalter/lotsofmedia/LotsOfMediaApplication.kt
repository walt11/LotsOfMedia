package net.jwalter.lotsofmedia

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.playback.AudioPlayer
import net.jwalter.lotsofmedia.plex.Http
import net.jwalter.lotsofmedia.plex.LibraryCache
import net.jwalter.lotsofmedia.plex.PlexClient
import net.jwalter.lotsofmedia.support.Storage

class LotsOfMediaApplication : Application(), ImageLoaderFactory {
    override fun onCreate() {
        super.onCreate()
        Storage.init(this)
        LibraryCache.init(cacheDir)
        PlexClient.isTablet = resources.configuration.smallestScreenWidthDp >= 600
        AudioPlayer.init(this)
        net.jwalter.lotsofmedia.downloads.DownloadManager.init(this)
        AppState.init(this)
        // After an update the launcher shows the widget's initial layout until it is redrawn.
        net.jwalter.lotsofmedia.widget.ContinueWatchingWidget.refresh(this)
    }

    /** Artwork is cached on disk, so it still shows offline. */
    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .okHttpClient(Http.client)
        .memoryCache { MemoryCache.Builder(this).maxSizePercent(0.2).build() }
        .diskCache { DiskCache.Builder().directory(cacheDir.resolve("artwork")).maxSizeBytes(400L * 1024 * 1024).build() }
        .respectCacheHeaders(false)
        .crossfade(true)
        .build()
}
