package fr.guim.cinedoury.core.data.home

import androidx.room.Room
import fr.guim.cinedoury.core.data.db.CineDatabase
import fr.guim.cinedoury.core.data.home.Samples.film
import fr.guim.cinedoury.core.data.library.LibraryState
import fr.guim.cinedoury.core.data.library.LibraryStateRepository
import fr.guim.cinedoury.core.data.library.LibraryView
import fr.guim.cinedoury.core.model.HomeExclusions
import fr.guim.cinedoury.core.model.ImageRef
import fr.guim.cinedoury.core.model.ImageType
import fr.guim.cinedoury.core.model.ItemFilters
import fr.guim.cinedoury.core.model.ItemId
import fr.guim.cinedoury.core.model.ItemImages
import fr.guim.cinedoury.core.model.ItemSort
import fr.guim.cinedoury.core.model.LibraryId
import fr.guim.cinedoury.core.model.MediaItem
import fr.guim.cinedoury.core.model.SortField
import fr.guim.cinedoury.core.model.WatchStatus
import fr.guim.cinedoury.core.source.LibrarySource
import fr.guim.cinedoury.core.source.ServerAddress
import fr.guim.cinedoury.core.source.Session
import fr.guim.cinedoury.core.source.SourceException
import fr.guim.cinedoury.core.source.fake.InMemorySource
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** The cache of the home and the preferences of the libraries, on an in-memory Room. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HomeRepositoryTest {
    private val database =
        Room
            .inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), CineDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    private val repository = HomeRepository(database.homeCache(), database.preferences())
    private val profile = ProfileKey("home", "id-admin")
    private val poster = ImageRef(ItemId("new"), ImageType.Primary, "tag", blurHash = "L|AB,;:%")
    private val newFilm =
        film("new", 2024, added = Instant.parse("2026-10-20T00:00:00Z"))
            .copy(images = ItemImages(primary = poster), genres = listOf("Drame", "Comédie"))
    private val source =
        InMemorySource(
            libraries = Samples.all,
            contents =
                mapOf(
                    Samples.films.id to listOf(film("started", 2001, 20.minutes, Instant.now()), newFilm),
                    Samples.series.id to emptyList(),
                    Samples.shows.id to listOf(film("hidden", 2025)),
                    Samples.collections.id to emptyList(),
                ),
            exclusions = HomeExclusions(fromHome = setOf(Samples.shows.id)),
        )
    private val session = Session(ServerAddress.of("http://192.0.2.10:8096"), "home", source.user("admin"), "t")

    @AfterTest
    fun close() = database.close()

    @Test
    fun `the cache is empty, then holds every row after a refresh`() =
        runTest {
            assertEquals(emptyMap(), repository.rows(profile).first())
            repository.refresh(profile, source.open(session))
            val rows = repository.rows(profile).first()
            assertEquals(listOf("started"), rows["resume"]?.map { it.title })
            assertEquals(listOf("new", "started"), rows["latest:films"]?.map { it.title })
            assertEquals(null, rows["latest:spectacles"], "excluded from the home")
            // The item comes back from the cache as the source gave it.
            assertEquals(newFilm, rows.getValue("latest:films").first())
            val libraries = repository.libraries(profile).first()
            assertEquals(Samples.all, libraries.libraries)
            assertEquals(setOf(Samples.shows.id), libraries.exclusions.fromHome)
        }

    @Test
    fun `a failed refresh keeps the cache`() =
        runTest {
            repository.refresh(profile, source.open(session))
            source.unreachable += session.server
            assertFailsWith<SourceException.Unreachable> { repository.refresh(profile, source.open(session)) }
            assertEquals(listOf("started"), repository.rows(profile).first()["resume"]?.map { it.title })
        }

    /** [source], the latest additions of [failing] libraries failing, and every list read counted. */
    private class Counted(
        private val source: LibrarySource,
        private val failing: Set<LibraryId> = emptySet(),
    ) : LibrarySource by source {
        val calls = mutableMapOf<String, Int>()

        private fun count(name: String) {
            calls[name] = (calls[name] ?: 0) + 1
        }

        override suspend fun resume(
            library: LibraryId?,
            limit: Int,
        ) = source.resume(library, limit).also { count("resume") }

        override suspend fun nextUp(
            library: LibraryId?,
            since: Instant?,
            limit: Int,
        ) = source.nextUp(library, since, limit).also { count("nextUp") }

        override suspend fun latest(
            library: LibraryId,
            limit: Int,
        ): List<MediaItem> {
            count("latest")
            if (library in failing) throw SourceException.Unreachable()
            return source.latest(library, limit)
        }
    }

    @Test
    fun `the rows and the mosaic read each list once (U2)`() =
        runTest {
            val counted = Counted(source.open(session))
            val written = repository.refresh(profile, counted, tonight = true)
            // « Reprendre » of the row and of the mosaic, the latest of each library for both: once
            // per library (« Spectacles » is excluded from the home), where the 1.0.6 read them twice.
            // « À suivre » twice: the row reads its window of days, the mosaic all.
            assertEquals(mapOf("resume" to 2, "latest" to 2, "nextUp" to 2), counted.calls)
            // Every call is a list no one asked for before (SharedReads counts the distinct ones).
            assertEquals(counted.calls, written.requests)
            assertEquals(listOf("started"), written.rows[HomeRows.TonightKeys.RESUME]?.map { it.title })
            assertEquals(listOf("started"), written.rows["resume"]?.map { it.title })
            assertEquals(emptySet(), written.failed)
        }

    @Test
    fun `a row that fails keeps the cached one, the others are written (U3)`() =
        runTest {
            repository.refresh(profile, source.open(session))
            val failing = Counted(source.open(session), failing = setOf(Samples.films.id))
            val written = repository.refresh(profile, failing)
            assertEquals(setOf("latest:films"), written.failed)
            val rows = repository.rows(profile).first()
            assertEquals(listOf("new", "started"), rows["latest:films"]?.map { it.title }, "the cached row stays")
            assertEquals(listOf("started"), rows["resume"]?.map { it.title })
        }

    @Test
    fun `a film just finished leaves « Reprendre » though the server does not know it yet (U4)`() =
        runTest {
            repository.refresh(profile, source.open(session))
            val started =
                repository
                    .rows(profile)
                    .first()
                    .getValue("resume")
                    .single()
            val finished =
                checkNotNull(started.userData).copy(
                    played = true,
                    playbackPosition = Duration.ZERO,
                    lastPlayed = Instant.now().plusSeconds(60),
                )
            // The end of playback: the cache at once, then a refresh before the last report arrived.
            repository.updateUserData(profile, started.id, finished)
            repository.refresh(profile, source.open(session))
            val rows = repository.rows(profile).first()
            assertEquals(null, rows["resume"], "no « Reprendre » left")
            assertEquals(
                true,
                rows
                    .getValue("latest:films")
                    .single { it.id == started.id }
                    .userData
                    ?.played,
            )
        }

    @Test
    fun `the layout is the default until changed, and per profile`() =
        runTest {
            assertEquals(HomeLayouts.DEFAULT, repository.layout(profile).first())
            val changed = HomeLayouts.remove(HomeLayouts.moveUp(HomeLayouts.DEFAULT, "latest"), "resume")
            repository.saveLayout(profile, changed)
            assertEquals(changed, repository.layout(profile).first())
            assertEquals(HomeLayouts.DEFAULT, repository.layout(ProfileKey("home", "other")).first())
            repository.resetLayout(profile)
            assertEquals(HomeLayouts.DEFAULT, repository.layout(profile).first())
        }

    @Test
    fun `a library can leave the rail and come back`() =
        runTest {
            repository.setShownInRail(profile, Samples.films.id, shown = false)
            assertEquals(setOf(Samples.films.id), repository.railHidden(profile).first())
            repository.setShownInRail(profile, Samples.films.id, shown = true)
            assertEquals(emptySet(), repository.railHidden(profile).first())
        }

    @Test
    fun `signing out forgets the cache, forgetting the server forgets the preferences too`() =
        runTest {
            repository.refresh(profile, source.open(session))
            repository.saveLayout(profile, HomeLayouts.remove(HomeLayouts.DEFAULT, "resume"))
            repository.clear("home", "id-admin")
            assertEquals(emptyMap(), repository.rows(profile).first())
            assertEquals(4, repository.layout(profile).first().size)
            repository.clear("home", null)
            assertEquals(HomeLayouts.DEFAULT, repository.layout(profile).first())
        }

    @Test
    fun `a library remembers its state`() =
        runTest {
            val states = LibraryStateRepository(database.preferences())
            assertEquals(LibraryState(), states.load(profile, Samples.films.id))
            val state =
                LibraryState(
                    view = LibraryView.List,
                    sort = ItemSort(SortField.DateAdded),
                    filters = ItemFilters(watch = WatchStatus.Unwatched, genres = setOf("Drame")),
                    groupCollections = true,
                    position = 31,
                )
            states.save(profile, Samples.films.id, state)
            assertEquals(state, states.load(profile, Samples.films.id))
            assertEquals(LibraryState(), states.load(profile, Samples.series.id))
        }

    @Test
    fun `a library never opened starts in the default view of the profile`() =
        runTest {
            val states = LibraryStateRepository(database.preferences(), defaultView = { LibraryView.Thumbnails })
            assertEquals(LibraryView.Thumbnails, states.load(profile, Samples.films.id).view)
            states.save(profile, Samples.films.id, LibraryState(view = LibraryView.List))
            assertEquals(LibraryView.List, states.load(profile, Samples.films.id).view, "its own choice wins")
        }

    @Test
    fun `the row of the season taken out stays out from one year to the next, an older home gets it`() =
        runTest {
            // A home arranged before the row existed (no line for it): it comes after « Reprendre ».
            database.preferences().replaceLayout(
                "home",
                "id-admin",
                listOf(
                    fr.guim.cinedoury.core.data.db.HomeRowConfigEntity(
                        "home",
                        "id-admin",
                        "latest",
                        0,
                        "Latest",
                        "",
                        "Poster",
                        null,
                    ),
                    fr.guim.cinedoury.core.data.db.HomeRowConfigEntity(
                        "home",
                        "id-admin",
                        "resume",
                        1,
                        "Resume",
                        "",
                        "Thumbnail",
                        null,
                    ),
                ),
            )
            assertEquals(listOf("latest", "resume", "seasonal"), repository.layout(profile).first().map { it.id })
            // Taken out: kept so, whatever the season.
            repository.saveLayout(profile, HomeLayouts.remove(repository.layout(profile).first(), "seasonal"))
            assertEquals(listOf("latest", "resume"), repository.layout(profile).first().map { it.id })
            val moved = HomeLayouts.moveUp(repository.layout(profile).first(), "resume")
            repository.saveLayout(profile, moved)
            assertEquals(listOf("resume", "latest"), repository.layout(profile).first().map { it.id })
            // Added back, where the user puts it.
            repository.saveLayout(profile, HomeLayouts.add(moved, HomeRowType.Seasonal))
            assertEquals(listOf("resume", "latest", "seasonal"), repository.layout(profile).first().map { it.id })
        }

    @Test
    fun `the row of the season is read during its season with the tags of the season`() =
        runTest {
            val clock = java.time.Clock.fixed(Instant.parse("2026-12-20T18:00:00Z"), java.time.ZoneOffset.UTC)
            val christmas = (1..5).map { film("noel-$it", 2000 + it).copy(communityRating = it.toFloat()) }
            val tagged =
                InMemorySource(
                    libraries = Samples.all,
                    contents = mapOf(Samples.films.id to christmas + film("ete")),
                    tags = christmas.associate { it.id to setOf("christmas") },
                )
            val home = HomeRepository(database.homeCache(), database.preferences(), clock)
            val user = Session(ServerAddress.of("http://192.0.2.10:8096"), "home", tagged.user("admin"), "t")
            home.refresh(profile, tagged.open(user))
            assertEquals(
                listOf("noel-5", "noel-4", "noel-3", "noel-2", "noel-1"),
                home.rows(profile).first()["seasonal:christmas"]?.map { it.title },
            )
            // In July, no row: nothing is asked.
            val july = java.time.Clock.fixed(Instant.parse("2026-07-14T18:00:00Z"), java.time.ZoneOffset.UTC)
            val summer = HomeRepository(database.homeCache(), database.preferences(), july)
            summer.refresh(profile, tagged.open(user))
            assertEquals(
                null,
                summer
                    .rows(profile)
                    .first()
                    .keys
                    .firstOrNull { it.startsWith("seasonal") },
            )
        }

    @Test
    fun `Pas pour moi reaches the mosaic at once and stays over an answer that does not know it yet`() =
        runTest {
            val notForMe = HomeRows.TonightKeys.NOT_FOR_ME
            repository.refresh(profile, source.open(session), tonight = true)
            assertEquals(emptyList(), repository.rows(profile).first()[notForMe].orEmpty())
            repository.setNotForMe(profile, newFilm, excluded = true)
            val rows = repository.rows(profile).first()
            assertEquals(listOf("new"), rows[notForMe]?.map { it.title })
            assertEquals(
                false,
                rows
                    .getValue("latest:films")
                    .single { it.title == "new" }
                    .userData
                    ?.likes,
            )
            // The server does not know it yet (the fake was not told): the home keeps it.
            repository.refresh(profile, source.open(session), tonight = true)
            assertEquals(listOf("new"), repository.rows(profile).first()[notForMe]?.map { it.title })
            // An episode: its series, by the id and the title the episode knows.
            val episode =
                MediaItem(
                    ItemId("ep"),
                    fr.guim.cinedoury.core.model.ItemKind.Episode,
                    "Mortes-eaux",
                    episode =
                        fr.guim.cinedoury.core.model
                            .EpisodeInfo(ItemId("marees"), "Les Marées", null, 1, 2),
                )
            repository.setNotForMe(profile, episode, excluded = true)
            val both = repository.rows(profile).first().getValue(notForMe)
            assertEquals(listOf("new", "marees"), both.map { it.id.value })
            assertEquals("Les Marées", both.last().title)
            // « Annuler »: back at once, and after the next answer.
            repository.setNotForMe(profile, newFilm, excluded = false)
            assertEquals(listOf("marees"), repository.rows(profile).first()[notForMe]?.map { it.id.value })
            repository.refresh(profile, source.open(session), tonight = true)
            val after = repository.rows(profile).first()
            assertEquals(listOf("marees"), after[notForMe]?.map { it.id.value })
            assertEquals(
                null,
                after
                    .getValue("latest:films")
                    .single { it.title == "new" }
                    .userData
                    ?.likes,
            )
        }
}
