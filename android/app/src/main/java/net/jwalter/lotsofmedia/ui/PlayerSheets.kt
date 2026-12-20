package net.jwalter.lotsofmedia.ui

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddCircleOutline
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.jwalter.lotsofmedia.playback.PlaybackDiagnostics
import net.jwalter.lotsofmedia.plex.Fmt
import net.jwalter.lotsofmedia.plex.PlexChapter
import net.jwalter.lotsofmedia.plex.PlexMetadata
import net.jwalter.lotsofmedia.plex.PlexStream
import net.jwalter.lotsofmedia.support.MediaPreferences
import java.util.Locale

/** What the video player offers its options sheet. */
interface VideoPlaybackControls {
    val currentItem: PlexMetadata?
    val upNext: List<PlexMetadata>
    val speed: Float
    val fillScreen: Boolean
    val switchingTracks: Boolean
    val canSearchSubtitles: Boolean
    val positionMs: Long
    fun chooseAudio(stream: PlexStream)
    /** null turns subtitles off. */
    fun chooseSubtitle(stream: PlexStream?)
    fun changeSpeed(value: Float)
    fun changeFill(fill: Boolean)
    fun changeSubtitleSize(size: MediaPreferences.SubtitleSize)
    fun jump(chapter: PlexChapter)
    fun playUpNext(index: Int)
    suspend fun searchSubtitles(language: String): List<PlexStream>
    suspend fun addSubtitle(result: PlexStream)
    suspend fun diagnostics(): PlaybackDiagnostics
}

private val SEARCH_LANGUAGES = listOf(
    "en" to "English", "es" to "Spanish", "fr" to "French", "de" to "German", "it" to "Italian",
    "pt" to "Portuguese", "nl" to "Dutch", "sv" to "Swedish", "ja" to "Japanese", "ko" to "Korean",
    "zh" to "Chinese", "ru" to "Russian", "ar" to "Arabic", "hi" to "Hindi", "pl" to "Polish",
)

/** In-player options: audio, subtitles (size and online search), speed, picture, chapters, Up Next and Playback Info. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaybackOptionsSheet(controls: VideoPlaybackControls, speeds: List<Float>, onDismiss: () -> Unit) {
    val item = controls.currentItem ?: return
    val part = item.primaryPart
    var showInfo by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var language by remember { mutableStateOf(Locale.getDefault().language.takeIf { l -> SEARCH_LANGUAGES.any { it.first == l } } ?: "en") }
    var languageMenu by remember { mutableStateOf(false) }
    var searching by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<List<PlexStream>>(emptyList()) }
    var searchError by remember { mutableStateOf<String?>(null) }
    var adding by remember { mutableStateOf<PlexStream?>(null) }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Cinema.surface) {
        LazyColumn(Modifier.fillMaxWidth().navigationBarsPadding(), contentPadding = PaddingValues(bottom = 24.dp)) {
            item { SheetHeader("Playback Options") }

            val audio = part?.audioStreams.orEmpty()
            if (audio.size > 1) {
                item { SheetSection("Audio") }
                items(audio, key = { "a${it.id}" }) { s ->
                    ChoiceRow(s.label, s.title?.takeIf { it != s.label }, s.id == part?.selectedAudio?.id) { controls.chooseAudio(s) }
                }
            }

            val subtitles = part?.subtitleStreams.orEmpty()
            if (subtitles.isNotEmpty()) {
                item { SheetSection("Subtitles") }
                item { ChoiceRow("Off", null, part?.selectedSubtitle == null) { controls.chooseSubtitle(null) } }
                items(subtitles, key = { "s${it.id}" }) { s ->
                    val detail = listOfNotNull(
                        if (s.isSidecarText) "External" else "Embedded",
                        s.codec?.uppercase(), if (s.forced == true) "Forced" else null, if (s.hearingImpaired == true) "SDH" else null,
                    ).joinToString(" · ")
                    ChoiceRow(s.label, detail, s.id == part?.selectedSubtitle?.id) { controls.chooseSubtitle(s) }
                }
                if (controls.switchingTracks) item {
                    Row(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(16.dp), color = Cinema.accent, strokeWidth = 2.dp)
                        Text("  Switching…", color = Cinema.muted)
                    }
                }
            }
            item {
                SheetSection("Subtitle Size")
                Pills(MediaPreferences.SubtitleSize.entries, MediaPreferences.subtitleSize, { it.label }) { controls.changeSubtitleSize(it) }
            }

            if (controls.canSearchSubtitles) {
                item {
                    SheetSection("Find More Subtitles")
                    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box {
                            TextButton(onClick = { languageMenu = true }) {
                                Text(SEARCH_LANGUAGES.first { it.first == language }.second + "  ▾", color = Color.White)
                            }
                            DropdownMenu(languageMenu, { languageMenu = false }) {
                                SEARCH_LANGUAGES.forEach { (code, name) ->
                                    DropdownMenuItem(text = { Text(name) }, onClick = { language = code; languageMenu = false; results = emptyList() })
                                }
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        TextButton(enabled = !searching, onClick = {
                            scope.launch {
                                searching = true; searchError = null
                                try {
                                    results = controls.searchSubtitles(language)
                                    if (results.isEmpty()) searchError = "No subtitles found for this language."
                                } catch (e: Exception) { searchError = e.message ?: "The search didn't work." }
                                searching = false
                            }
                        }) {
                            if (searching) CircularProgressIndicator(Modifier.size(16.dp), color = Cinema.accent, strokeWidth = 2.dp)
                            else Icon(Icons.Default.Search, null, tint = Cinema.accent, modifier = Modifier.size(18.dp))
                            Text("  Search Online", color = Cinema.accent)
                        }
                    }
                    searchError?.let { Text(it, color = Cinema.muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 20.dp)) }
                }
                items(results, key = { "r${it.key}${it.providerTitle}" }) { r ->
                    Row(Modifier.fillMaxWidth().clickable(enabled = adding == null) {
                        scope.launch {
                            adding = r
                            try { controls.addSubtitle(r); results = emptyList() }
                            catch (e: Exception) { searchError = "Couldn't add that subtitle: ${e.message ?: "unknown error"}" }
                            adding = null
                        }
                    }.padding(horizontal = 20.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(r.displayTitle ?: r.title ?: r.language ?: "Subtitle", color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(listOfNotNull(r.providerTitle, r.codec?.uppercase(), if (r.hearingImpaired == true) "SDH" else null).joinToString(" · "),
                                color = Cinema.muted, style = MaterialTheme.typography.bodySmall)
                        }
                        if (adding == r) CircularProgressIndicator(Modifier.size(18.dp), color = Cinema.accent, strokeWidth = 2.dp)
                        else Icon(Icons.Default.AddCircleOutline, "Add", tint = Cinema.accent)
                    }
                }
            }

            item {
                SheetSection("Speed")
                Pills(speeds, controls.speed, { if (it % 1f == 0f) "${it.toInt()}×" else "$it×" }) { controls.changeSpeed(it) }
                SheetSection("Picture")
                Pills(listOf(false, true), controls.fillScreen, { if (it) "Fill Screen" else "Fit" }) { controls.changeFill(it) }
            }

            if (item.chapters.isNotEmpty()) {
                item { SheetSection("Chapters") }
                val current = item.chapters.lastOrNull { it.startTimeOffset <= controls.positionMs }
                itemsIndexed(item.chapters, key = { i, _ -> "c$i" }) { _, c ->
                    ChoiceRow("${Fmt.clock(c.startTimeOffset.toLong())}   ${c.title}", null, c == current) { controls.jump(c) }
                }
            }

            if (controls.upNext.isNotEmpty()) {
                item { SheetSection("Up Next (${controls.upNext.size})") }
                itemsIndexed(controls.upNext, key = { i, it -> "u$i${it.ratingKey}" }) { i, next ->
                    Row(Modifier.fillMaxWidth().clickable { controls.playUpNext(i); onDismiss() }.padding(horizontal = 20.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        PlexImage(next.thumb ?: next.posterThumb, 240, 135, Modifier.width(96.dp).height(54.dp).clip(RoundedCornerShape(6.dp)))
                        Column(Modifier.padding(start = 12.dp).weight(1f)) {
                            Text(next.displayTitle, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            next.subtitleLine?.let { Text(it, color = Cinema.muted, style = MaterialTheme.typography.bodySmall, maxLines = 1) }
                        }
                    }
                }
            }

            item {
                HorizontalDivider(Modifier.padding(top = 12.dp), color = Color.White.copy(alpha = 0.08f))
                ChoiceRow("Playback Info", "Why it plays the way it does", false) { showInfo = true }
            }
        }
    }
    if (showInfo) PlaybackInfoSheet({ controls.diagnostics() }) { showInfo = false }
}

/** Live diagnostics, refreshed while open, with a shareable report that never contains account details. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaybackInfoSheet(build: suspend () -> PlaybackDiagnostics, onDismiss: () -> Unit) {
    var diagnostics by remember { mutableStateOf<PlaybackDiagnostics?>(null) }
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        while (true) {
            diagnostics = runCatching { build() }.getOrNull() ?: diagnostics
            delay(2000)
        }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Cinema.surface) {
        LazyColumn(Modifier.fillMaxWidth().navigationBarsPadding(), contentPadding = PaddingValues(bottom = 24.dp)) {
            item {
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Playback Info", color = Color.White, style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        modifier = Modifier.weight(1f))
                    IconButton(onClick = {
                        val text = diagnostics?.report() ?: return@IconButton
                        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_TEXT, text), "Share report (no account details)"))
                    }) { Icon(Icons.Default.Share, "Share report (no account details)", tint = Cinema.accent) }
                }
            }
            val d = diagnostics
            if (d == null) item {
                Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Cinema.accent) }
            } else d.sections.forEach { section ->
                item(key = section.title) {
                    SheetSection(section.title)
                    Column(Modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Color.White.copy(alpha = 0.05f))) {
                        section.rows.forEachIndexed { i, (label, value) ->
                            if (i > 0) HorizontalDivider(color = Color.White.copy(alpha = 0.06f))
                            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
                                Text(label, color = Cinema.muted, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.width(130.dp))
                                Text(value, color = Color.White, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SheetHeader(title: String) {
    Text(title, color = Color.White, style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp))
}

@Composable
private fun SheetSection(title: String) {
    Text(title.uppercase(), color = Cinema.muted, style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 6.dp))
}

@Composable
private fun ChoiceRow(title: String, detail: String?, selected: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis)
            detail?.takeIf { it.isNotEmpty() }?.let { Text(it, color = Cinema.muted, style = MaterialTheme.typography.bodySmall, maxLines = 1) }
        }
        if (selected) Icon(Icons.Default.Check, "Selected", tint = Cinema.accent)
    }
}

@Composable
private fun <T> Pills(options: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(options.size) { i ->
            val o = options[i]
            val on = o == selected
            Text(label(o), color = if (on) Color.Black else Color.White, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                modifier = Modifier.clip(RoundedCornerShape(50)).background(if (on) Cinema.accent else Color.White.copy(alpha = 0.1f))
                    .clickable { onSelect(o) }.padding(horizontal = 14.dp, vertical = 8.dp))
        }
    }
}
