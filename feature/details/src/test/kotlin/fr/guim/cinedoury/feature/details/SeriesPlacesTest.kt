package fr.guim.cinedoury.feature.details

import fr.guim.cinedoury.core.model.EpisodeInfo
import fr.guim.cinedoury.core.model.ItemId
import fr.guim.cinedoury.core.model.ItemKind
import fr.guim.cinedoury.core.model.MediaItem
import fr.guim.cinedoury.core.model.SmartPlay
import fr.guim.cinedoury.core.model.UserData
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Where the specials of a series go (audit de l'interface, U11), and the main button after a change
 * comes back from the player or a « vu » (U2), before the server knows it.
 */
class SeriesPlacesTest {
    private val series = ItemId("s")

    private fun season(number: Int) =
        MediaItem(
            ItemId("s$number"),
            ItemKind.Season,
            "Saison $number",
            episode = EpisodeInfo(series, "S", null, number, null),
        )

    private fun episode(
        season: Int,
        number: Int,
        played: Boolean = false,
        airsBefore: Int? = null,
        airsAfter: Int? = null,
    ) = MediaItem(
        ItemId("e$season-$number"),
        ItemKind.Episode,
        "E$season.$number",
        userData = UserData(played, Duration.ZERO, 0, false),
        episode =
            EpisodeInfo(
                series,
                "S",
                ItemId("s$season"),
                season,
                number,
                airsBeforeSeason = airsBefore,
                airsAfterSeason = airsAfter,
            ),
    )

    private val seasons = listOf(season(0), season(1), season(2))

    @Test
    fun `the specials are the last season, the others in their order`() {
        assertEquals(listOf(1, 2, 0), seasons.specialsLast().map { it.episode?.seasonNumber })
    }

    @Test
    fun `a special shows in the season it airs within, else among the specials`() {
        assertEquals(ItemId("s2"), episode(0, 1, airsBefore = 2).seasonShown(seasons))
        assertEquals(ItemId("s1"), episode(0, 2, airsAfter = 1).seasonShown(seasons))
        assertEquals(ItemId("s0"), episode(0, 3).seasonShown(seasons))
        assertEquals(ItemId("s2"), episode(2, 4).seasonShown(seasons))
        // A season the server does not list: among the specials.
        assertEquals(ItemId("s0"), episode(0, 1, airsBefore = 7).seasonShown(seasons))
    }

    @Test
    fun `back from the player, the button resumes the episode started, or goes to the next one`() {
        val list = listOf(episode(1, 1), episode(0, 1, airsBefore = 2), episode(1, 2))
        val state =
            DetailsState(
                item = MediaItem(series, ItemKind.Series, "S"),
                episodes = list,
                smartPlay = SmartPlay(list[0], resume = false),
            )
        val started = UserData(false, 12.minutes, 0, false)
        val resumed = state.withPlayAfter(list[0].id, started)
        assertTrue(resumed.smartPlay?.resume == true)
        assertEquals(list[0].id, resumed.smartPlay?.episode?.id)
        // Watched to the end: the next one of the season as listed, the special placed in it included.
        val watched = state.withPlayAfter(list[0].id, UserData(true, Duration.ZERO, 1, false))
        assertEquals(list[1].id, watched.smartPlay?.episode?.id)
    }
}
