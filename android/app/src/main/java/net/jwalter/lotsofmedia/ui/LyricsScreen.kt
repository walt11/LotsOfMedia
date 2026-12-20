package net.jwalter.lotsofmedia.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FormatQuote
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import net.jwalter.lotsofmedia.playback.AudioPlayer
import net.jwalter.lotsofmedia.plex.PlexMetadata
import net.jwalter.lotsofmedia.plex.ServerDirectory
import net.jwalter.lotsofmedia.app.AppState

/** Song lyrics from the server (a lyrics stream on the track: LRC with timings, or plain text). */
data class Lyrics(val lines: List<Line>) {
    data class Line(val time: Double?, val text: String)
    val isSynced get() = lines.any { it.time != null }

    /** The line being sung at `seconds` (synced lyrics only). */
    fun currentLine(seconds: Double): Int? = if (!isSynced) null else lines.indexOfLast { (it.time ?: Double.MAX_VALUE) <= seconds + 0.2 }.takeIf { it >= 0 }

    sealed class Result { data class Found(val lyrics: Lyrics) : Result(); object Missing : Result(); object Failed : Result() }

    companion object {
        private val stamp = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")

        /** Reads LRC ("[01:23.45] words", possibly several stamps per line) or plain text. */
        fun parse(text: String): Lyrics? {
            val timed = mutableListOf<Pair<Double, String>>()
            val plain = mutableListOf<String>()
            for (raw in text.lines()) {
                val line = raw.trim()
                val stamps = stamp.findAll(line).toList()
                if (stamps.isEmpty()) {
                    // Metadata tags such as [ar:Artist] are skipped.
                    if (line.startsWith("[") && line.endsWith("]") && line.contains(":")) continue
                    plain += line; continue
                }
                val words = line.substring(stamps.last().range.last + 1).trim()
                for (m in stamps) {
                    val (min, sec, frac) = m.destructured
                    timed += (min.toDouble() * 60 + sec.toDouble() + (if (frac.isEmpty()) 0.0 else "0.$frac".toDouble())) to words
                }
            }
            if (timed.isNotEmpty()) return Lyrics(timed.sortedBy { it.first }.map { Line(it.first, it.second) })
            val trimmed = plain.dropWhile { it.isEmpty() }.dropLastWhile { it.isEmpty() }
            return if (trimmed.isEmpty()) null else Lyrics(trimmed.map { Line(null, it) })
        }

        /** A track's lyrics: its full metadata carries the lyrics stream (type 4). */
        suspend fun load(track: PlexMetadata, serverID: String): Result {
            val api = (if (serverID == AppState.selectedServerID) AppState.api else null) ?: ServerDirectory.api(serverID) ?: return Result.Failed
            val full = try { api.metadata(track.ratingKey) } catch (e: Exception) { return Result.Failed }
            val key = full?.media?.firstOrNull()?.parts?.firstOrNull()?.streams?.firstOrNull { it.streamType == 4 && it.key != null }?.key ?: return Result.Missing
            val text = try { api.data(key).body } catch (e: Exception) { return Result.Failed }
            return parse(text)?.let { Result.Found(it) } ?: Result.Missing
        }
    }
}

/** Lyrics for the song playing: synced lyrics follow along (until you scroll away; Follow Lyrics brings it back). */
@Composable
fun LyricsPanel(modifier: Modifier = Modifier) {
    val entry = AudioPlayer.current
    var result by remember { mutableStateOf<Lyrics.Result?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var following by remember { mutableStateOf(true) }
    LaunchedEffect(entry?.uid, attempt) {
        result = null; following = true
        result = entry?.let { Lyrics.load(it.item, it.serverID) } ?: Lyrics.Result.Missing
    }
    Box(modifier) {
        when (val r = result) {
            null -> LoadingBox()
            Lyrics.Result.Missing -> EmptyState("No Lyrics", Icons.Default.FormatQuote, "Your server doesn't have lyrics for this song.")
            Lyrics.Result.Failed -> EmptyState("Couldn't Load Lyrics", Icons.Default.CloudOff, "Your server couldn't be reached.") {
                Button(onClick = { attempt++ }, colors = ButtonDefaults.buttonColors(containerColor = Cinema.accent, contentColor = Color.Black)) { Text("Try Again") }
            }
            is Lyrics.Result.Found -> {
                val lyrics = r.lyrics
                val list = rememberLazyListState()
                val current = lyrics.currentLine(AudioPlayer.position / 1000.0)
                LaunchedEffect(current, following) { if (following && current != null) list.animateScrollToItem((current - 2).coerceAtLeast(0)) }
                LazyColumn(Modifier.fillMaxSize().pointerInput(lyrics) { detectVerticalDragGestures { _, _ -> if (lyrics.isSynced) following = false } },
                    state = list, contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 96.dp)) {
                    itemsIndexed(lyrics.lines) { i, line ->
                        val t = line.time
                        Text(line.text.ifEmpty { "♪" }, style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                            color = if (t == null || i == current) Color.White else Color.White.copy(alpha = 0.45f),
                            modifier = Modifier.fillMaxWidth().padding(vertical = 9.dp)
                                .let { m -> if (t != null) m.clickable { AudioPlayer.seek((t * 1000).toLong()); following = true } else m })
                    }
                }
                if (lyrics.isSynced && !following) Button(onClick = { following = true },
                    colors = ButtonDefaults.buttonColors(containerColor = Cinema.accent, contentColor = Color.Black),
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 24.dp)) { Text("Follow Lyrics") }
            }
        }
    }
}
