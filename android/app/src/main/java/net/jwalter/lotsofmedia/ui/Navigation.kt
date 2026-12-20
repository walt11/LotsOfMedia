package net.jwalter.lotsofmedia.ui

import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.staticCompositionLocalOf
import net.jwalter.lotsofmedia.plex.PlexDirectory
import net.jwalter.lotsofmedia.plex.PlexMetadata

/** Pages a tab can push, like the iOS app's `Route`. */
sealed class Route {
    data class Item(val ratingKey: String, val title: String) : Route()
    data class Section(val section: PlexDirectory, val initialMode: String? = null) : Route()
    data class Hub(val key: String, val title: String) : Route()
    data class Genre(val section: PlexDirectory, val genre: PlexDirectory) : Route()
    data class Person(val name: String, val filter: String, val thumb: String?) : Route()
    data class Playlist(val item: PlexMetadata) : Route()
    object Playlists : Route()
    object History : Route()
    object Settings : Route()
    object AddServer : Route()
    object Servers : Route()
    object NowPlaying : Route()
    object Acknowledgements : Route()
    object Favorites : Route()
    object WatchLater : Route()
    object Watchlist : Route()
    object Mixes : Route()
    data class Mix(val mix: net.jwalter.lotsofmedia.support.MusicMix) : Route()
    object HomeCustomize : Route()
    object PlaybackPreferences : Route()
    object StorageCleanup : Route()
    object SmartDownloads : Route()
}

/** One tab's back stack (NavigationPath). */
open class Navigator {
    val stack = mutableStateListOf<Route>()
    fun push(route: Route) { stack.add(route) }
    open fun pop(): Boolean = if (stack.isEmpty()) false else { stack.removeAt(stack.lastIndex); true }
    fun popToRoot() { stack.clear() }
}

val LocalNavigator = staticCompositionLocalOf { Navigator() }

fun PlexMetadata.route(): Route = when {
    kind == net.jwalter.lotsofmedia.plex.Kind.PLAYLIST -> Route.Playlist(this)
    else -> Route.Item(ratingKey, title)
}
