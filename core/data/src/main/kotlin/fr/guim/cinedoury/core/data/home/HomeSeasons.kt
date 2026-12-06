package fr.guim.cinedoury.core.data.home

import fr.guim.cinedoury.core.data.R
import java.time.LocalDate
import java.time.MonthDay

/**
 * A time of the year with its own row on the home (F1, `SPEC.md` § 4.36): from [start] to [end]
 * included, across the new year when [end] comes before [start]. The row shows the films and series
 * of every video library whose tags (the TMDb keywords) include one of [tags].
 *
 * @param id stable: the row's cache hangs on it.
 * @param name the title of the row, in the strings of `:core:data` (French and English).
 */
data class HomeSeason(
    val id: String,
    val name: Int,
    val start: MonthDay,
    val end: MonthDay,
    val tags: Set<String>,
) {
    fun isOn(date: LocalDate): Boolean {
        val day = MonthDay.from(date)
        return if (start <= end) day in start..end else day >= start || day <= end
    }
}

/**
 * The seasons of the home, the only place to add one: an id, a name in `res/values` and
 * `res/values-en`, the days, the tags to look for. The tags are those TMDb gives (measured on the
 * test server, `ci/jellyfin/season-tags.sh`, CLAUDE.md « Pièges »); Jellyfin compares them without
 * regard to case. Two seasons should not overlap: the first one on wins.
 */
object HomeSeasons {
    val CHRISTMAS =
        HomeSeason(
            id = "christmas",
            name = R.string.season_christmas,
            start = MonthDay.of(12, 1),
            end = MonthDay.of(1, 6),
            // Measured (06/12/2026): « christmas » on 7 of 8 known films; « Die Hard » only has
            // « christmas party » and « christmas spirit ». Not « holiday »: Halloween films have it too.
            tags = setOf("christmas", "christmas party", "christmas spirit", "christmas eve", "santa claus", "xmas"),
        )

    val HALLOWEEN =
        HomeSeason(
            id = "halloween",
            name = R.string.season_halloween,
            start = MonthDay.of(10, 15),
            end = MonthDay.of(11, 2),
            // Measured: « halloween » on 6 of 7 known films (not « Coraline », with no tag of the season).
            tags = setOf("halloween", "trick or treating", "halloween party"),
        )

    val ALL: List<HomeSeason> = listOf(CHRISTMAS, HALLOWEEN)

    /** The season of [date], if any. */
    fun on(date: LocalDate): HomeSeason? = ALL.firstOrNull { it.isOn(date) }
}
