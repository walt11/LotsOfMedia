package net.jwalter.lotsofmedia.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.automirrored.filled.Notes
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.playback.AudioPlayer
import net.jwalter.lotsofmedia.plex.Fmt

/** The bar above the tabs while music plays: art, title, play/pause, next. Swipe to change song. */
@Composable
fun MiniPlayerBar(open: () -> Unit) {
    val entry = AudioPlayer.current ?: return
    val item = entry.item
    Column(Modifier.fillMaxWidth().background(Cinema.surface)) {
        val progress = if (AudioPlayer.duration > 0) AudioPlayer.position.toFloat() / AudioPlayer.duration else 0f
        Box(Modifier.fillMaxWidth().height(2.dp).background(Color.White.copy(alpha = 0.1f))) {
            Box(Modifier.fillMaxWidth(progress.coerceIn(0f, 1f)).height(2.dp).background(Cinema.accent))
        }
        Row(
            Modifier.fillMaxWidth().clickable(onClick = open).pointerInput(Unit) {
                var total = 0f
                detectHorizontalDragGestures(onDragStart = { total = 0f }, onDragEnd = {
                    if (total < -50) AudioPlayer.next() else if (total > 50) AudioPlayer.previous()
                }) { _, d -> total += d }
            }.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PlexImage(item.posterThumb, 120, 120, Modifier.size(42.dp).clip(RoundedCornerShape(6.dp)), icon = Icons.Default.MusicNote)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(item.title, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(item.grandparentTitle ?: item.parentTitle ?: "", color = Cinema.muted, style = MaterialTheme.typography.bodySmall, maxLines = 1)
            }
            IconButton(onClick = { AudioPlayer.toggle() }) {
                Icon(if (AudioPlayer.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, if (AudioPlayer.isPlaying) "Pause" else "Play", tint = Color.White)
            }
            IconButton(onClick = { AudioPlayer.next() }) { Icon(Icons.Default.SkipNext, "Next Song", tint = Color.White) }
        }
    }
}

@Composable
fun NowPlayingScreen() {
    val nav = LocalNavigator.current
    val entry = AudioPlayer.current
    var showQueue by remember { mutableStateOf(false) }
    var showLyrics by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    var handoff by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf(false) }
    if (entry == null) { nav.pop(); return }
    val item = entry.item
    val tint = rememberArtworkTint(AppState.imageUrl(item.posterThumb, 120, 120), music = true)
    var scrubbing by remember { mutableStateOf(false) }
    var scrub by remember { mutableFloatStateOf(0f) }
    Column(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(tint, Cinema.background))).navigationBarsPadding()) {
        PageBar("Now Playing") {
            SleepTimerButton(net.jwalter.lotsofmedia.support.SleepTimer.Target.MUSIC, "End of Current Song") { AudioPlayer.pause() }
            IconButton(onClick = { showLyrics = !showLyrics; showQueue = false }) {
                Icon(Icons.AutoMirrored.Filled.Notes, "Lyrics", tint = if (showLyrics) Cinema.accent else Color.White)
            }
            IconButton(onClick = { showQueue = !showQueue; showLyrics = false }) {
                Icon(Icons.AutoMirrored.Filled.QueueMusic, "Up Next", tint = if (showQueue) Cinema.accent else Color.White)
            }
            androidx.compose.foundation.layout.Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "More actions", tint = Color.White) }
                ItemMenu(item, menu, extra = { dismiss ->
                    androidx.compose.material3.DropdownMenuItem(text = { Text("Add to Playlist…") }, onClick = { dismiss(); adding = true })
                    androidx.compose.material3.DropdownMenuItem(text = { Text("Play on Another Device…") }, onClick = { dismiss(); handoff = true })
                    androidx.compose.material3.DropdownMenuItem(text = { Text("Playback Info") }, onClick = { dismiss(); info = true })
                }) { menu = false }
            }
        }
        if (adding) AddToPlaylistDialog(item) { adding = false }
        if (handoff) HandoffDialog(item, entry.serverID, { AudioPlayer.position }, { AudioPlayer.pause() }) { handoff = false }
        if (info) PlaybackInfoSheet({ AudioPlayer.diagnostics() }) { info = false }
        if (showLyrics) {
            LyricsPanel(Modifier.weight(1f).fillMaxWidth())
        } else if (showQueue) {
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 16.dp)) {
                itemsIndexed(AudioPlayer.queue, key = { _, e -> e.uid }) { i, e ->
                    Row(Modifier.fillMaxWidth().clickable { AudioPlayer.jump(i) }.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        PlexImage(e.item.posterThumb, 100, 100, Modifier.size(40.dp).clip(RoundedCornerShape(4.dp)), icon = Icons.Default.MusicNote)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(e.item.title, color = if (i == AudioPlayer.index) Cinema.accent else Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(e.item.grandparentTitle ?: "", color = Cinema.muted, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                        }
                        if (i > AudioPlayer.index) {
                            IconButton(onClick = { AudioPlayer.move(i, i - 1) }, enabled = i - 1 > AudioPlayer.index) {
                                Icon(Icons.Default.KeyboardArrowUp, "Move up", tint = if (i - 1 > AudioPlayer.index) Cinema.muted else Cinema.muted.copy(alpha = 0.3f))
                            }
                            IconButton(onClick = { AudioPlayer.move(i, i + 1) }, enabled = i < AudioPlayer.queue.size - 1) {
                                Icon(Icons.Default.KeyboardArrowDown, "Move down", tint = if (i < AudioPlayer.queue.size - 1) Cinema.muted else Cinema.muted.copy(alpha = 0.3f))
                            }
                        }
                        if (i != AudioPlayer.index) IconButton(onClick = { AudioPlayer.remove(i) }) { Icon(Icons.Default.Close, "Remove", tint = Cinema.muted) }
                    }
                }
            }
        } else {
            androidx.compose.foundation.layout.BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 28.dp, vertical = 12.dp),
                contentAlignment = Alignment.Center) {
                val side = minOf(maxWidth, maxHeight, 420.dp)
                PlexImage(item.posterThumb, 900, 900, Modifier.size(side).clip(RoundedCornerShape(10.dp)), icon = Icons.Default.MusicNote)
            }
        }
        Column(Modifier.padding(horizontal = 28.dp, vertical = 12.dp)) {
            Text(item.title, color = Color.White, style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(listOfNotNull(item.grandparentTitle ?: item.originalTitle, item.parentTitle).joinToString(" — "), color = Color.White.copy(alpha = 0.7f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clickable(enabled = item.parentRatingKey != null) { item.parentRatingKey?.let { nav.pop(); nav.push(Route.Item(it, item.parentTitle ?: "")) } })
            val dur = AudioPlayer.duration.coerceAtLeast(1)
            Slider(value = if (scrubbing) scrub else AudioPlayer.position.toFloat() / dur, onValueChange = { scrubbing = true; scrub = it },
                onValueChangeFinished = { AudioPlayer.seek((scrub * dur).toLong()); scrubbing = false },
                colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White, inactiveTrackColor = Color.White.copy(alpha = 0.25f)))
            Row {
                Text(Fmt.clock(if (scrubbing) (scrub * dur).toLong() else AudioPlayer.position), color = Cinema.muted, style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
                Text("-" + Fmt.clock(dur - (if (scrubbing) (scrub * dur).toLong() else AudioPlayer.position)), color = Cinema.muted, style = MaterialTheme.typography.labelSmall)
            }
            Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { AudioPlayer.toggleShuffle() }) { Icon(Icons.Default.Shuffle, "Shuffle", tint = if (AudioPlayer.shuffle) Cinema.accent else Color.White.copy(alpha = 0.7f)) }
                IconButton(onClick = { AudioPlayer.previous() }, modifier = Modifier.size(56.dp)) { Icon(Icons.Default.SkipPrevious, "Previous", tint = Color.White, modifier = Modifier.size(40.dp)) }
                IconButton(onClick = { AudioPlayer.toggle() }, modifier = Modifier.size(72.dp)) {
                    Icon(if (AudioPlayer.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, if (AudioPlayer.isPlaying) "Pause" else "Play", tint = Color.White, modifier = Modifier.size(56.dp))
                }
                IconButton(onClick = { AudioPlayer.next() }, modifier = Modifier.size(56.dp)) { Icon(Icons.Default.SkipNext, "Next", tint = Color.White, modifier = Modifier.size(40.dp)) }
                IconButton(onClick = { AudioPlayer.cycleRepeat() }) {
                    Icon(if (AudioPlayer.repeat == AudioPlayer.Repeat.ONE) Icons.Default.RepeatOne else Icons.Default.Repeat, "Repeat",
                        tint = if (AudioPlayer.repeat != AudioPlayer.Repeat.OFF) Cinema.accent else Color.White.copy(alpha = 0.7f))
                }
            }
        }
    }
}
