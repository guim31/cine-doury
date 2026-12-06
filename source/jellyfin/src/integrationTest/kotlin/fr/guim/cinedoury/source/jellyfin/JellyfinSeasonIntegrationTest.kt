package fr.guim.cinedoury.source.jellyfin

import fr.guim.cinedoury.core.model.ItemFilters
import fr.guim.cinedoury.core.model.ItemKind
import fr.guim.cinedoury.core.model.ItemQuery
import fr.guim.cinedoury.core.model.ItemSort
import fr.guim.cinedoury.core.model.PageRequest
import fr.guim.cinedoury.core.model.SortField
import fr.guim.cinedoury.core.model.WatchStatus
import fr.guim.cinedoury.core.source.Credentials
import fr.guim.cinedoury.core.source.LibrarySource
import fr.guim.cinedoury.core.source.ServerAddress
import kotlinx.coroutines.test.runTest
import org.junit.Assume.assumeTrue
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The row of the season (F1) and « Pas pour moi » (F2) against the Jellyfin 12.3 of `ci/jellyfin`.
 * Skipped when JELLYFIN_URL is not set. Every rating given is taken back.
 */
class JellyfinSeasonIntegrationTest {
    private val url = System.getenv("JELLYFIN_URL").orEmpty()
    private val connector =
        JellyfinConnector(
            ClientIdentity(appVersion = "0.0.0-test", deviceId = "cine-doury-integration-season", deviceName = "CI"),
        )

    @BeforeTest
    fun requireServer() {
        assumeTrue("JELLYFIN_URL is not set", url.isNotBlank())
    }

    private suspend fun source(): LibrarySource =
        connector.open(connector.signIn(ServerAddress.of(url), Credentials.Password("admin", "cinedoury-test")))

    /** The query of the row of the season: every library, films and series, by tag, best rated first. */
    @Test
    fun `tags are looked for in every library, whatever their case, unwatched and best rated first`() =
        runTest {
            val source = source()

            suspend fun titles(tag: String) =
                source
                    .items(
                        ItemQuery(
                            null,
                            setOf(ItemKind.Movie, ItemKind.Series),
                            ItemSort(SortField.Rating),
                            ItemFilters(watch = WatchStatus.Unwatched, tags = setOf(tag)),
                        ),
                        PageRequest(limit = 20),
                    ).items
                    .map { it.title }
            val expected =
                listOf(
                    "L'Odyssée des sables",
                    "L'Arpenteur",
                    "L'Éclipse",
                    "Après la pluie",
                    "La Route du nord",
                    "Le Pont suspendu",
                    "Week-end à la mer",
                )
            assertEquals(expected, titles("Classique"))
            // TMDb writes its keywords in lower case: the server compares without regard to it.
            assertEquals(expected, titles("classique"))
        }

    @Test
    fun `Pas pour moi is kept on the server for the user, and comes back with the items`() =
        runTest {
            val source = source()
            val films = source.libraries().single { it.name == "Films" }.id
            val series = source.libraries().single { it.name == "Séries" }.id
            val film = source.latest(films, 5).first()
            val show = source.items(ItemQuery(series, setOf(ItemKind.Series)), PageRequest(limit = 1)).items.single()
            try {
                assertEquals(false, source.setNotForMe(film.id, excluded = true).likes)
                assertEquals(false, source.setNotForMe(show.id, excluded = true).likes)
                // In every list the mosaic reads: no field to add.
                assertEquals(false, source.item(film.id).userData?.likes)
                assertEquals(
                    false,
                    source
                        .latest(films, 5)
                        .single { it.id == film.id }
                        .userData
                        ?.likes,
                )
                val byIds = source.items(ItemQuery(ids = listOf(film.id, show.id)), PageRequest(limit = 2)).items
                assertEquals(listOf(false, false), byIds.map { it.userData?.likes })
                // An episode does not carry its series' rating: the app asks for the series by id.
                source.nextUp(null, null, 20).forEach { assertNull(it.userData?.likes, it.title) }
                // Taken back: no rating at all, not « liked ».
                assertNull(source.setNotForMe(film.id, excluded = false).likes)
                assertNull(source.item(film.id).userData?.likes)
            } finally {
                source.setNotForMe(film.id, excluded = false)
                source.setNotForMe(show.id, excluded = false)
            }
        }
}
