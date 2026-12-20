package net.jwalter.lotsofmedia.plex

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters
import java.util.concurrent.ConcurrentHashMap

/**
 * A holiday with words that mark its titles and optionally a genre to fill the row out (Horror for
 * Halloween). Each shows in the days before it.
 */
data class Holiday(val id: String, val rowTitle: String, val keywords: List<String>, val genres: List<String> = emptyList()) {

    /** Whether the title has one of the holiday's words at the start of a word ("elf" doesn't find "Shelf"). */
    fun matches(item: PlexMetadata): Boolean {
        val title = " " + words(item.title)
        return keywords.any { title.contains(" " + words(it)) }
    }

    companion object {
        val newYear = Holiday("newyear", "New Year's Picks", listOf("new year", "new year's eve"))
        val valentines = Holiday("valentines", "Valentine's Day Picks", listOf("valentine", "love", "romance", "wedding"), listOf("Romance"))
        val stPatricks = Holiday("stpatricks", "St. Patrick's Day Picks", listOf("st. patrick", "saint patrick", "leprechaun", "irish", "ireland"))
        val easter = Holiday("easter", "Easter Picks", listOf("easter", "bunny", "peter rabbit"))
        val july4 = Holiday("july4", "Fourth of July Picks", listOf("independence day", "fourth of july", "4th of july", "fireworks", "patriot"))
        val halloween = Holiday("halloween", "Halloween Picks", listOf("halloween", "haunted", "ghost", "witch", "vampire", "zombie", "monster",
            "pumpkin", "hocus pocus", "scooby", "goosebumps", "frankenstein", "dracula", "trick or treat"), listOf("Horror"))
        val thanksgiving = Holiday("thanksgiving", "Thanksgiving Picks", listOf("thanksgiving", "turkey", "pilgrim", "mayflower"))
        val christmas = Holiday("christmas", "Christmas Picks", listOf("christmas", "xmas", "santa", "grinch", "scrooge", "nutcracker", "elf",
            "reindeer", "snowman", "home alone", "polar express", "noel", "claus"))

        /** The holiday whose run-up `day` is in, if any. */
        fun current(day: LocalDate = LocalDate.now()): Holiday? {
            val year = day.year
            fun on(m: Int, d: Int) = LocalDate.of(year, m, d)
            fun within(a: LocalDate, b: LocalDate) = !day.isBefore(a) && !day.isAfter(b)
            val tg = thanksgivingDay(year)
            val easterDay = easterSunday(year)
            return when {
                within(on(12, 27), on(12, 31)) || day == on(1, 1) -> newYear
                within(on(2, 1), on(2, 14)) -> valentines
                within(on(3, 10), on(3, 17)) -> stPatricks
                within(easterDay.minusDays(10), easterDay) -> easter
                within(on(6, 27), on(7, 4)) -> july4
                within(on(10, 1), on(10, 31)) -> halloween
                within(tg.minusDays(10), tg) -> thanksgiving
                within(tg.plusDays(1), on(12, 26)) -> christmas
                else -> null
            }
        }

        /** The fourth Thursday of November (US). */
        fun thanksgivingDay(year: Int): LocalDate =
            LocalDate.of(year, 11, 1).with(TemporalAdjusters.dayOfWeekInMonth(4, DayOfWeek.THURSDAY))

        /** Western Easter (the anonymous Gregorian algorithm). */
        fun easterSunday(year: Int): LocalDate {
            val a = year % 19; val b = year / 100; val c = year % 100; val d = b / 4; val e = b % 4
            val f = (b + 8) / 25; val g = (b - f + 1) / 3; val h = (19 * a + b - d - g + 15) % 30
            val i = c / 4; val k = c % 4; val l = (32 + 2 * e + 2 * i - h - k) % 7; val m = (a + 11 * h + 22 * l) / 451
            val month = (h + l - 7 * m + 114) / 31
            val dom = (h + l - 7 * m + 114) % 31 + 1
            return LocalDate.of(year, month, dom)
        }

        /** Lowercase words without punctuation: "St. Patrick's" → "st patrick". */
        fun words(text: String): String {
            val lower = text.lowercase().replace("'s", "").replace("’s", "")
            return lower.map { if (it.isLetterOrDigit()) it else ' ' }.joinToString("").split(" ").filter { it.isNotEmpty() }.joinToString(" ")
        }

        private val cache = ConcurrentHashMap<String, List<PlexMetadata>>()

        /** A movie or TV library, not home videos (Plex's Other Videos have no metadata agent). */
        fun isMovieOrTVLibrary(s: PlexDirectory) = (s.type == "movie" || s.type == "show") && !(s.agent ?: "").endsWith(".none")

        /** Movies, shows and episodes for the holiday, unwatched first; kept for the day. */
        suspend fun picks(api: PlexServerApi, holiday: Holiday, limit: Int = 40): List<PlexMetadata> {
            val key = listOf(api.serverID, api.token ?: "", holiday.id, LocalDate.now().toString()).joinToString("|")
            cache[key]?.let { return it }
            val videoKinds = setOf(Kind.MOVIE, Kind.SHOW, Kind.EPISODE)
            val allSections = runCatching { api.sections() }.getOrNull()
            val libraries = allSections.orEmpty().filter(::isMovieOrTVLibrary)
            val ids = libraries.mapNotNull { it.key.toIntOrNull() }.toSet()
            val byWord = coroutineScope {
                holiday.keywords.map { word ->
                    async {
                        runCatching {
                            api.container("/hubs/search", listOf("query" to word, "limit" to "30")).hubs
                                .filter { it.hubIdentifier != "search.video" }.flatMap { it.metadata }
                                .filter { it.kind in videoKinds && holiday.matches(it) && (it.librarySectionID?.let(ids::contains) ?: true) }
                        }.getOrNull()
                    }
                }.awaitAll()
            }
            val seen = mutableSetOf<String>()
            var picks = byWord.flatMap { it.orEmpty() }.filter { seen.add(it.ratingKey) }
            val perShow = mutableMapOf<String, Int>()
            picks = picks.filter { item ->
                if (item.kind != Kind.EPISODE) return@filter true
                val show = item.grandparentRatingKey ?: item.grandparentTitle ?: ""
                perShow[show] = (perShow[show] ?: 0) + 1
                perShow[show]!! <= 3
            }
            if (picks.size < limit && holiday.genres.isNotEmpty()) {
                val wanted = holiday.genres.map { it.lowercase() }.toSet()
                val extra = mutableListOf<PlexMetadata>()
                for (s in libraries) {
                    val genres = runCatching { api.container("/library/sections/${s.key}/genre").directories }.getOrNull() ?: continue
                    for (g in genres.filter { it.title.lowercase() in wanted }) {
                        extra += runCatching { api.page("/library/sections/${s.key}/all", 0, limit - picks.size, listOf("genre" to g.key, "sort" to "random")).metadata }
                            .getOrDefault(emptyList())
                    }
                }
                picks = picks + extra.shuffled().take(limit - picks.size).filter { seen.add(it.ratingKey) }
            }
            val ordered = picks.withIndex().sortedWith(compareBy({ (if (it.value.kind == Kind.EPISODE) 2 else 0) + (if (it.value.isWatched) 1 else 0) }, { it.index }))
                .map { it.value }.take(limit)
            if (byWord.all { it != null } && allSections != null) cache[key] = ordered
            return ordered
        }
    }
}
