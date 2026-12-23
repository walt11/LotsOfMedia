package net.jwalter.lotsofmedia.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import net.jwalter.lotsofmedia.MainActivity
import net.jwalter.lotsofmedia.R
import net.jwalter.lotsofmedia.plex.Fmt
import net.jwalter.lotsofmedia.plex.Http
import net.jwalter.lotsofmedia.plex.Kind
import net.jwalter.lotsofmedia.plex.PlexMetadata
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** What the widget shows: saved by the app whenever Home loads Continue Watching. */
data class WidgetSnapshot(val serverID: String?, val userID: String?, val items: List<Item>) {
    data class Item(val ratingKey: String, val title: String, val subtitle: String?, val imageUrl: String?, val progress: Double?)

    fun toJson(): String = JSONObject().apply {
        put("serverID", serverID); put("userID", userID)
        put("items", JSONArray(items.map { i ->
            JSONObject().put("ratingKey", i.ratingKey).put("title", i.title).put("subtitle", i.subtitle)
                .put("imageUrl", i.imageUrl).put("progress", i.progress)
        }))
    }.toString()

    companion object {
        private fun file(context: Context) = File(context.filesDir, "widget-continue-watching.json")

        fun load(context: Context): WidgetSnapshot? = runCatching {
            val o = JSONObject(file(context).readText())
            val arr = o.getJSONArray("items")
            WidgetSnapshot(o.optString("serverID").ifEmpty { null }, o.optString("userID").ifEmpty { null },
                (0 until arr.length()).map { i ->
                    val it = arr.getJSONObject(i)
                    Item(it.getString("ratingKey"), it.getString("title"), it.optString("subtitle").ifEmpty { null },
                        it.optString("imageUrl").ifEmpty { null }, if (it.has("progress")) it.optDouble("progress") else null)
                })
        }.getOrNull()

        /** Saves the items in progress and refreshes any widgets on the Home Screen. */
        @Synchronized fun save(context: Context, items: List<PlexMetadata>, serverID: String?, userID: String?,
                 imageUrl: (String?) -> String?) {
            val snapshot = WidgetSnapshot(serverID, userID, items.filter { it.progress != null }.take(6).map { m ->
                val episode = m.kind == Kind.EPISODE
                Item(m.ratingKey,
                    if (episode) m.grandparentTitle ?: m.title else m.title,
                    listOfNotNull(if (episode) m.subtitleLine else null, Fmt.remaining(m.duration, m.viewOffset))
                        .joinToString(" · ").ifEmpty { null },
                    imageUrl(if (episode) m.thumb else m.art ?: m.thumb),
                    m.progress)
            })
            if (snapshot == load(context)) return
            runCatching { file(context).writeText(snapshot.toJson()) }
            ContinueWatchingWidget.refresh(context)
        }

        /** Signing out or switching servers: the previous items must not linger. */
        @Synchronized fun clear(context: Context) {
            file(context).delete()
            ContinueWatchingWidget.refresh(context)
        }

        fun link(action: String, ratingKey: String, server: String?, user: String?): Uri =
            Uri.Builder().scheme("lotsofmedia").authority(action).appendPath(ratingKey).apply {
                server?.let { appendQueryParameter("server", it) }
                user?.let { appendQueryParameter("user", it) }
            }.build()
    }
}

/** Home Screen widget: what you're in the middle of. Tapping an item resumes it in LotsOfMedia. */
class ContinueWatchingWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = render(context, manager, ids)

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, newOptions: Bundle) =
        render(context, manager, intArrayOf(id))

    private fun render(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val pending = goAsync()
        scope.launch {
            try {
                val snapshot = WidgetSnapshot.load(context)
                val items = snapshot?.items?.take(4).orEmpty()
                // Posters load concurrently with a short deadline so an unreachable server can't hold the widget up.
                val images = items.map { item ->
                    async { item.imageUrl?.let { url -> withTimeoutOrNull(4000) { runCatching { image(url) }.getOrNull() } } }
                }.awaitAll()
                synchronized(WidgetSnapshot.Companion) {
                    if (snapshot == WidgetSnapshot.load(context)) {
                        for (id in ids) manager.updateAppWidget(id, views(context, manager.getAppWidgetOptions(id), snapshot, items, images))
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }

    private fun image(url: String): Bitmap? {
        Http.client.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) return null
            val bytes = r.body?.bytes() ?: return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= 480) sample *= 2
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        }
    }

    private fun views(context: Context, options: Bundle, snapshot: WidgetSnapshot?, items: List<WidgetSnapshot.Item>,
                      images: List<Bitmap?>): RemoteViews {
        // Portrait sizes: the narrowest width and the tallest height the launcher gives the widget.
        val height = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 110)
        val width = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 110)
        val list = height >= 220 && width >= 250
        val views = RemoteViews(context.packageName, if (list) R.layout.widget_continue_list else R.layout.widget_continue_tiles)
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        views.setOnClickPendingIntent(R.id.widget_root, open)
        if (items.isEmpty()) {
            views.setViewVisibility(R.id.content, View.GONE)
            views.setViewVisibility(R.id.empty, View.VISIBLE)
            return views
        }
        val slots = if (list) listOf(
            Slot(R.id.row0, R.id.row0_image, R.id.row0_title, R.id.row0_subtitle, R.id.row0_progress),
            Slot(R.id.row1, R.id.row1_image, R.id.row1_title, R.id.row1_subtitle, R.id.row1_progress),
            Slot(R.id.row2, R.id.row2_image, R.id.row2_title, R.id.row2_subtitle, R.id.row2_progress),
            Slot(R.id.row3, R.id.row3_image, R.id.row3_title, R.id.row3_subtitle, R.id.row3_progress),
        ) else listOf(
            Slot(R.id.tile0, R.id.tile0_image, R.id.tile0_title, R.id.tile0_subtitle, R.id.tile0_progress),
            Slot(R.id.tile1, R.id.tile1_image, R.id.tile1_title, R.id.tile1_subtitle, R.id.tile1_progress),
        ).take(if (width >= 250) 2 else 1)
        val allSlots = if (list) 4 else 2
        for (i in 0 until allSlots) {
            val slot = slots.getOrNull(i)
            val item = items.getOrNull(i)
            val container = if (list) listOf(R.id.row0, R.id.row1, R.id.row2, R.id.row3)[i] else listOf(R.id.tile0, R.id.tile1)[i]
            if (slot == null || item == null) {
                // Rows keep their space so the list stays top-aligned; tiles collapse.
                views.setViewVisibility(container, if (list) View.INVISIBLE else View.GONE)
                continue
            }
            views.setViewVisibility(slot.container, View.VISIBLE)
            views.setTextViewText(slot.title, item.title)
            views.setTextViewText(slot.subtitle, item.subtitle ?: "")
            views.setViewVisibility(slot.subtitle, if (item.subtitle == null) View.GONE else View.VISIBLE)
            val progress = item.progress
            views.setViewVisibility(slot.progress, if (progress == null) View.GONE else View.VISIBLE)
            if (progress != null) views.setProgressBar(slot.progress, 1000, (progress * 1000).toInt().coerceIn(0, 1000), false)
            val bitmap = images.getOrNull(i)
            if (bitmap != null) views.setImageViewBitmap(slot.image, bitmap) else views.setImageViewResource(slot.image, android.R.color.transparent)
            val intent = Intent(Intent.ACTION_VIEW, WidgetSnapshot.link("play", item.ratingKey, snapshot?.serverID, snapshot?.userID),
                context, MainActivity::class.java)
            views.setOnClickPendingIntent(slot.container,
                PendingIntent.getActivity(context, i + 1, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            views.setContentDescription(slot.container, "Resume ${item.title}")
        }
        return views
    }

    private data class Slot(val container: Int, val image: Int, val title: Int, val subtitle: Int, val progress: Int)

    companion object {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun refresh(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, ContinueWatchingWidget::class.java))
            if (ids.isEmpty()) return
            context.sendBroadcast(Intent(context, ContinueWatchingWidget::class.java)
                .setAction(AppWidgetManager.ACTION_APPWIDGET_UPDATE)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids))
        }
    }
}
