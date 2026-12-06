package fr.guim.cinedoury.core.data.home

import fr.guim.cinedoury.core.data.home.Samples.film
import fr.guim.cinedoury.core.model.HomeExclusions
import fr.guim.cinedoury.core.model.ItemId
import fr.guim.cinedoury.core.model.MediaItem
import fr.guim.cinedoury.core.source.ServerAddress
import fr.guim.cinedoury.core.source.Session
import fr.guim.cinedoury.core.source.fake.InMemorySource
import kotlinx.coroutines.test.runTest
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The row of the season (F1): its days, its titles, its order. */
class SeasonalRowTest {
    @Test
    fun `Christmas runs from 1 December to 6 January, across the new year, Halloween from 15 October to 2 November`() {
        assertNull(HomeSeasons.on(LocalDate.of(2026, 11, 30)))
        assertEquals(HomeSeasons.CHRISTMAS, HomeSeasons.on(LocalDate.of(2026, 12, 1)))
        assertEquals(HomeSeasons.CHRISTMAS, HomeSeasons.on(LocalDate.of(2026, 12, 31)))
        assertEquals(HomeSeasons.CHRISTMAS, HomeSeasons.on(LocalDate.of(2027, 1, 6)))
        assertNull(HomeSeasons.on(LocalDate.of(2027, 1, 7)))
        assertNull(HomeSeasons.on(LocalDate.of(2026, 10, 14)))
        assertEquals(HomeSeasons.HALLOWEEN, HomeSeasons.on(LocalDate.of(2026, 10, 15)))
        assertEquals(HomeSeasons.HALLOWEEN, HomeSeasons.on(LocalDate.of(2026, 11, 2)))
        assertNull(HomeSeasons.on(LocalDate.of(2026, 11, 3)))
        assertNull(HomeSeasons.on(LocalDate.of(2026, 7, 14)))
    }

    @Test
    fun `the seasons do not overlap and each looks for tags`() {
        val days = generateSequence(LocalDate.of(2028, 1, 1)) { it.plusDays(1) }.takeWhile { it.year == 2028 }
        days.forEach { day -> assertEquals(true, HomeSeasons.ALL.count { it.isOn(day) } <= 1, "$day") }
        HomeSeasons.ALL.forEach { assertEquals(true, it.tags.isNotEmpty(), it.id) }
    }

    @Test
    fun `the row is planned only during a season, under a key of the season`() {
        val layout = HomeLayouts.DEFAULT
        val none = HomeRows.plan(layout, Samples.all, HomeExclusions(), LocalDate.of(2026, 7, 1))
        assertEquals(null, none.firstOrNull { it.config.type == HomeRowType.Seasonal })
        assertEquals(null, HomeRows.plan(layout, Samples.all, HomeExclusions()).firstOrNull { it.season != null })
        val christmas = HomeRows.plan(layout, Samples.all, HomeExclusions(), LocalDate.of(2026, 12, 6))
        val row = christmas.single { it.config.type == HomeRowType.Seasonal }
        assertEquals("seasonal:christmas", row.key)
        assertEquals(HomeSeasons.CHRISTMAS, row.season)
        // The video libraries only: not the collections.
        assertEquals(listOf(Samples.series, Samples.films, Samples.shows), row.scope)
        assertEquals(listOf("resume", "next-up", "seasonal:christmas"), christmas.take(3).map { it.key })
    }

    private fun rated(
        id: String,
        rating: Float,
        played: Boolean = false,
    ): MediaItem = film(id, played = played).copy(communityRating = rating)

    private suspend fun fetch(
        items: List<MediaItem>,
        tags: Map<ItemId, Set<String>>,
    ): List<String> {
        val source = InMemorySource(libraries = Samples.all, contents = mapOf(Samples.films.id to items), tags = tags)
        val library = source.open(Session(ServerAddress.of("http://192.0.2.10:8096"), "s", source.user("admin"), "t"))
        val spec =
            HomeRows
                .plan(HomeLayouts.DEFAULT, Samples.all, HomeExclusions(), LocalDate.of(2026, 12, 6))
                .single { it.season != null }
        return HomeRows.fetch(spec, library).map { it.title }
    }

    @Test
    fun `the titles tagged for the season, unwatched first, then by rating`() =
        runTest {
            val items =
                listOf(
                    rated("watched-best", 9f, played = true),
                    rated("good", 7f),
                    rated("best", 8.5f),
                    rated("watched", 6f, played = true),
                    rated("summer", 9.5f),
                    rated("halloween", 9f),
                )
            val tags =
                mapOf(
                    ItemId("watched-best") to setOf("christmas"),
                    ItemId("good") to setOf("santa claus"),
                    ItemId("best") to setOf("christmas", "family"),
                    ItemId("watched") to setOf("christmas eve"),
                    ItemId("summer") to setOf("beach"),
                    ItemId("halloween") to setOf("halloween"),
                )
            assertEquals(listOf("best", "good", "watched-best", "watched"), fetch(items, tags))
        }

    @Test
    fun `under four titles the row shows nothing, and never more than twenty`() =
        runTest {
            val three = (1..3).map { rated("t$it", it.toFloat()) }
            assertEquals(emptyList(), fetch(three, three.associate { it.id to setOf("christmas") }))
            val many = (1..30).map { rated("t$it", it.toFloat(), played = it % 2 == 0) }
            val shown = fetch(many, many.associate { it.id to setOf("christmas") })
            assertEquals(HomeRows.SEASONAL_LIMIT, shown.size)
            // The 15 unwatched first (the odd ones, best first), then the best watched.
            assertEquals((29 downTo 1 step 2).map { "t$it" }, shown.take(15))
            assertEquals(listOf("t30", "t28", "t26", "t24", "t22"), shown.drop(15))
        }
}
