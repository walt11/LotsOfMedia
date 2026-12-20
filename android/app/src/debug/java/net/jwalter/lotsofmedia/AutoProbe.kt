package net.jwalter.lotsofmedia

import android.content.ComponentName
import android.content.Context
import android.util.Log
import androidx.media3.session.MediaBrowser
import androidx.media3.session.SessionToken
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch

/** Debug only: browses the Android Auto tree like a car would and logs it. */
object AutoProbe {
    @JvmStatic fun start(context: Context) {
        net.jwalter.lotsofmedia.app.AppState.scope.launch { runCatching { run(context) }.onFailure { Log.e("AutoProbe", "failed", it) } }
    }

    suspend fun run(context: Context) {
        val token = SessionToken(context, ComponentName(context, net.jwalter.lotsofmedia.playback.PlaybackService::class.java))
        val browser = MediaBrowser.Builder(context, token).buildAsync().await()
        val root = browser.getLibraryRoot(null).await().value!!
        var lastPlayable: androidx.media3.common.MediaItem? = null
        suspend fun walk(id: String, depth: Int) {
            val kids = browser.getChildren(id, 0, 50, null).await().value ?: return
            for (k in kids.take(6)) {
                val m = k.mediaMetadata
                Log.i("AutoProbe", "  ".repeat(depth) + "${k.mediaId} | ${m.title} | ${m.subtitle} | browsable=${m.isBrowsable} playable=${m.isPlayable}")
                if (m.isPlayable == true) lastPlayable = k
                if (m.isBrowsable == true && depth < 3) walk(k.mediaId, depth + 1)
            }
        }
        walk(root.mediaId, 0)
        val first = lastPlayable
        if (first != null) {
            browser.setMediaItem(first); browser.prepare(); browser.play()
            kotlinx.coroutines.delay(4000)
            Log.i("AutoProbe", "playing=${browser.isPlaying} title=${browser.mediaMetadata.title} queue=${net.jwalter.lotsofmedia.playback.AudioPlayer.queue.size}")
            browser.pause()
        }
        browser.release()
    }
}
