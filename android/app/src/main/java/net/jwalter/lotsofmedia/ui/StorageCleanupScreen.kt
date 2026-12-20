package net.jwalter.lotsofmedia.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import net.jwalter.lotsofmedia.downloads.DownloadManager
import net.jwalter.lotsofmedia.downloads.DownloadRecord
import net.jwalter.lotsofmedia.plex.Fmt
import net.jwalter.lotsofmedia.plex.Kind

/** Suggestions for freeing space, grouped by reason. */
object CleanupSuggestions {
    enum class Group(val title: String, val detail: String) {
        WATCHED_VIDEOS("Watched Movies & Videos", "Already watched to the end."),
        FINISHED_SHOWS("Finished Shows", "Every downloaded episode has been watched."),
        LARGEST("Largest Downloads", "The biggest files on this device."),
        RARELY_PLAYED_MUSIC("Rarely Played Music", "Downloaded over a month ago and not played in three months."),
    }

    data class Suggestion(val group: Group, val title: String, val ids: List<String>, val bytes: Long)

    private fun watched(r: DownloadRecord) = r.watched || ((r.metadata.viewCount ?: 0) > 0 && (r.viewOffset ?: 0) == 0)

    fun make(records: List<DownloadRecord>, now: Long = System.currentTimeMillis()): Map<Group, List<Suggestion>> {
        val done = records.filter { it.state == DownloadRecord.State.COMPLETED && it.unsyncedOffset == null }
        fun size(rs: List<DownloadRecord>) = rs.sumOf { it.totalBytes ?: 0 }
        val out = mutableMapOf<Group, List<Suggestion>>()
        out[Group.WATCHED_VIDEOS] = done.filter { !it.isAudio && it.metadata.kind != Kind.EPISODE && watched(it) }
            .map { Suggestion(Group.WATCHED_VIDEOS, it.metadata.title, listOf(it.id), it.totalBytes ?: 0) }
        out[Group.FINISHED_SHOWS] = done.filter { it.metadata.kind == Kind.EPISODE }.groupBy { it.metadata.grandparentRatingKey ?: it.metadata.grandparentTitle }
            .values.filter { g -> g.all(::watched) }.map { g ->
                Suggestion(Group.FINISHED_SHOWS, "${g[0].metadata.grandparentTitle ?: "Show"} · ${g.size} episode${if (g.size == 1) "" else "s"}", g.map { it.id }, size(g))
            }.sortedByDescending { it.bytes }
        out[Group.LARGEST] = done.sortedByDescending { it.totalBytes ?: 0 }.take(10).map {
            Suggestion(Group.LARGEST, if (it.metadata.kind == Kind.EPISODE) "${it.metadata.grandparentTitle ?: ""} · ${it.metadata.subtitleLine ?: it.metadata.title}"
                else it.metadata.title, listOf(it.id), it.totalBytes ?: 0)
        }
        val monthAgo = now - 30 * 86_400_000L
        val quarterAgo = now / 1000 - 90 * 86_400L
        out[Group.RARELY_PLAYED_MUSIC] = done.filter { it.isAudio && it.addedAt < monthAgo && (it.metadata.lastViewedAt?.let { t -> t < quarterAgo } ?: true) }
            .groupBy { it.metadata.parentRatingKey ?: it.metadata.parentTitle }.values.map { g ->
                Suggestion(Group.RARELY_PLAYED_MUSIC, "${g[0].metadata.parentTitle ?: "Album"} · ${g.size} song${if (g.size == 1) "" else "s"}", g.map { it.id }, size(g))
            }.sortedByDescending { it.bytes }
        return out
    }
}

@Composable
fun StorageCleanupScreen() {
    var selected by remember { mutableStateOf(setOf<String>()) }
    var confirm by remember { mutableStateOf(false) }
    val records = DownloadManager.records
    val groups = CleanupSuggestions.make(records)
    val freed = records.filter { it.id in selected }.sumOf { it.totalBytes ?: 0 }
    Column(Modifier.fillMaxSize()) {
        PageBar("Free Up Space") {
            TextButton(onClick = { confirm = true }, enabled = selected.isNotEmpty()) {
                Text("Delete", color = if (selected.isNotEmpty()) MaterialTheme.colorScheme.error else Cinema.muted)
            }
        }
        if (groups.values.all { it.isEmpty() }) EmptyState("Nothing to Clean Up", Icons.Default.CheckCircle, "Suggestions appear here as downloads are watched or played.")
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            Text("${Fmt.bytes(DownloadManager.usedBytes())} used · ${Fmt.bytes(DownloadManager.freeBytes())} free" +
                if (selected.isNotEmpty()) " · ${Fmt.bytes(freed)} selected" else "", color = Cinema.muted, modifier = Modifier.padding(horizontal = 28.dp, vertical = 8.dp))
            CleanupSuggestions.Group.entries.forEach { g ->
                val list = groups[g].orEmpty()
                if (list.isEmpty()) return@forEach
                FormSection(g.title, g.detail) {
                    list.forEachIndexed { i, s ->
                        if (i > 0) FormDivider()
                        val on = s.ids.all { it in selected }
                        Row(Modifier.fillMaxWidth().clickable { selected = if (on) selected - s.ids.toSet() else selected + s.ids }.padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(on, { selected = if (on) selected - s.ids.toSet() else selected + s.ids }, colors = CheckboxDefaults.colors(checkedColor = Cinema.accent))
                            Text(s.title, color = Color.White, modifier = Modifier.weight(1f), maxLines = 2)
                            Text(Fmt.bytes(s.bytes), color = Cinema.muted, modifier = Modifier.padding(end = 8.dp))
                        }
                    }
                }
            }
        }
    }
    if (confirm) ConfirmDialog("Delete ${selected.size} download${if (selected.size == 1) "" else "s"}?", "This frees ${Fmt.bytes(freed)}.", "Delete", true,
        onDismiss = { confirm = false }) { DownloadManager.deleteMany(selected.toList()); selected = emptySet() }
}
