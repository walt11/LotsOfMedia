package net.jwalter.lotsofmedia.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.app.MediaMode
import net.jwalter.lotsofmedia.plex.Kind
import net.jwalter.lotsofmedia.plex.LenientJson
import net.jwalter.lotsofmedia.plex.PlexDirectory
import net.jwalter.lotsofmedia.plex.PlexHub
import net.jwalter.lotsofmedia.support.Storage

enum class SearchCategory(val title: String) {
    ALL("All"), MOVIES("Movies"), TV("TV"), MUSIC("Music");
    fun includes(kind: Kind) = when (this) {
        ALL -> true
        MOVIES -> kind == Kind.MOVIE || kind == Kind.CLIP
        TV -> kind in setOf(Kind.SHOW, Kind.SEASON, Kind.EPISODE)
        MUSIC -> kind in setOf(Kind.ARTIST, Kind.ALBUM, Kind.TRACK)
    }
}

object SearchHistory {
    fun adding(query: String, history: List<String>): List<String> {
        val text = query.trim()
        if (text.length < 2) return history
        return (listOf(text) + history.filter { !it.equals(text, ignoreCase = true) }).take(8)
    }
}

@Composable
fun SearchScreen() {
    val mode = LocalMediaMode.current
    val nav = LocalNavigator.current
    val focus = LocalFocusManager.current
    var query by rememberSaveable { mutableStateOf("") }
    var hubs by remember { mutableStateOf<List<PlexHub>>(emptyList()) }
    var suggestions by remember { mutableStateOf<List<PlexHub>>(emptyList()) }
    var genres by remember { mutableStateOf<List<Pair<String, PlexDirectory>>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var filter by rememberSaveable { mutableStateOf(SearchCategory.ALL) }
    var retry by remember { mutableIntStateOf(0) }
    val historyKey = "search.history.${mode.name}.${AppState.currentUserID ?: ""}.${AppState.selectedServerID ?: ""}"
    val listSer = ListSerializer(String.serializer())
    var recents by remember(historyKey) {
        mutableStateOf(runCatching { Storage.string(historyKey)?.let { LenientJson.decodeFromString(listSer, it) } }.getOrNull().orEmpty())
    }
    val trimmed = query.trim()
    fun remember() {
        if (trimmed.length < 2) return
        recents = SearchHistory.adding(trimmed, recents)
        Storage.setString(historyKey, LenientJson.encodeToString(listSer, recents))
    }
    val visible = (if (trimmed.isEmpty()) suggestions else hubs).mapNotNull { hub ->
        val items = hub.metadata.filter { mode.includes(it) && filter.includes(it.kind) }
        if (items.isEmpty()) null else hub.copy(metadata = items)
    }

    LaunchedEffect(query, retry, AppState.isOnline, AppState.api?.baseUrl) {
        hubs = emptyList(); error = null; searching = false
        val api = AppState.browseAPI ?: return@LaunchedEffect
        val term = query.trim()
        if (term.isNotEmpty() && term.length < 2) return@LaunchedEffect
        if (!AppState.isOnline) return@LaunchedEffect
        searching = true
        try {
            delay(350)
            if (term.isEmpty() && mode == MediaMode.MUSIC) {
                val libraries = api.sections().filter(mode::includes)
                val all = mutableListOf<PlexHub>()
                val found = mutableListOf<Pair<String, PlexDirectory>>()
                for (l in libraries) {
                    all += api.sectionHubs(l.key)
                    found += api.genres(l.key).map { l.key to it }
                }
                val seenG = mutableSetOf<String>()
                genres = found.filter { seenG.add(it.second.title.lowercase()) }
                val seen = mutableSetOf<String>()
                suggestions = all.filter { seen.add(it.id) }.filter { !it.title.contains("[no ") && !it.title.contains("[unknown") }.take(4)
            } else if (term.isEmpty()) {
                val scoped = mode.filter(api.homeHubs()).filter { !it.title.contains("[no ") && !it.title.contains("[unknown") }
                val recent = scoped.filter { (it.hubIdentifier ?: it.title).lowercase().contains("recent") }
                suggestions = (recent.ifEmpty { scoped }).take(4)
            } else hubs = api.search(term)
        } catch (e: CancellationException) { throw e } catch (e: Exception) { if (visible.isEmpty()) error = e.message }
        searching = false
    }

    Column(Modifier.fillMaxSize()) {
        TabTitle("Search")
        TextField(
            value = query, onValueChange = { query = it },
            placeholder = { Text(if (mode == MediaMode.MUSIC) "Artists, albums, songs…" else "Movies, shows, episodes…", color = Cinema.muted) },
            leadingIcon = { Icon(Icons.Default.Search, null, tint = Cinema.muted) },
            trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Default.Close, "Clear", tint = Cinema.muted) } },
            singleLine = true, shape = RoundedCornerShape(12.dp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { remember(); focus.clearFocus() }),
            colors = TextFieldDefaults.colors(focusedContainerColor = Cinema.surface, unfocusedContainerColor = Cinema.surface,
                focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent, cursorColor = Cinema.accent),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        )
        Spacer(Modifier.height(10.dp))
        if (mode == MediaMode.WATCH) PillPicker(listOf("All", "Movies", "TV"), filter.title) { t -> filter = SearchCategory.entries.first { it.title == t } }
        LazyColumn(contentPadding = PaddingValues(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
            if (trimmed.isEmpty() && recents.isNotEmpty()) item {
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Recent Searches", color = Color.White, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        TextButton(onClick = { recents = emptyList(); Storage.setString(historyKey, null) }) { Text("Clear", color = Cinema.accent) }
                    }
                    recents.forEach { r ->
                        Row(Modifier.fillMaxWidth().clickable { query = r }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.History, null, tint = Cinema.accent, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(10.dp)); Text(r, color = Cinema.accent)
                        }
                    }
                }
            }
            if (!AppState.isOnline && visible.isEmpty()) item {
                EmptyState(if (trimmed.length >= 2) "No Saved Matches" else "You're Offline", Icons.Default.WifiOff,
                    if (trimmed.length >= 2) "Connect to search your full library." else "Search your downloads and saved library items.")
            } else if (error != null) item {
                EmptyState("Search Unavailable", Icons.Default.WifiOff, error!!) { TextButton(onClick = { retry++ }) { Text("Retry", color = Cinema.accent) } }
            } else {
                items(visible, key = { it.id }) { hub -> HubRow(hub.title, hub.metadata, wide = hub.type == "episode") }
                if (trimmed.isEmpty() && mode == MediaMode.MUSIC && genres.isNotEmpty()) item {
                    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("Browse all", color = Color.White, style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold))
                        genres.chunked(2).forEach { row ->
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                row.forEach { (sectionKey, g) ->
                                    Box(Modifier.weight(1f).height(72.dp).clip(RoundedCornerShape(12.dp))
                                        .background(Brush.linearGradient(listOf(Cinema.accent.copy(alpha = 0.55f), Cinema.surface)))
                                        .clickable { nav.push(Route.Genre(PlexDirectory(sectionKey, "", "artist"), g)) }.padding(12.dp),
                                        contentAlignment = Alignment.BottomStart) { Text(g.title, color = Color.White, fontWeight = FontWeight.Bold) }
                                }
                                if (row.size == 1) Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
                if (visible.isEmpty() && !searching && !(trimmed.isEmpty() && genres.isNotEmpty())) item {
                    EmptyState(if (trimmed.length >= 2) "No Results" else "Discover Your Library", Icons.Default.Search,
                        if (trimmed.length >= 2) "Nothing matched “$trimmed” in ${filter.title}." else "Search with at least two characters, or explore recently added titles.")
                }
            }
            if (searching && visible.isEmpty()) item { Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Cinema.accent) } }
        }
    }
}
