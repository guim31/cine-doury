package fr.guim.cinedoury.tv

import android.os.Looper
import fr.guim.cinedoury.core.data.SessionManager
import fr.guim.cinedoury.core.data.di.dataModule
import fr.guim.cinedoury.core.data.home.HomeRepository
import fr.guim.cinedoury.core.data.quick.QuickActions
import fr.guim.cinedoury.core.data.security.TokenCipher
import fr.guim.cinedoury.core.model.EpisodeInfo
import fr.guim.cinedoury.core.model.ItemId
import fr.guim.cinedoury.core.model.ItemKind
import fr.guim.cinedoury.core.model.ItemQuery
import fr.guim.cinedoury.core.model.MediaItem
import fr.guim.cinedoury.core.model.ServerInfo
import fr.guim.cinedoury.core.source.Credentials
import fr.guim.cinedoury.core.source.LibrarySource
import fr.guim.cinedoury.core.source.ServerAddress
import fr.guim.cinedoury.core.source.ServerDiscovery
import fr.guim.cinedoury.core.source.Session
import fr.guim.cinedoury.core.source.SourceConnector
import fr.guim.cinedoury.core.source.SourceException
import fr.guim.cinedoury.core.source.fake.InMemorySource
import fr.guim.cinedoury.feature.details.DetailsState
import fr.guim.cinedoury.feature.details.DetailsViewModel
import fr.guim.cinedoury.feature.library.Jump
import fr.guim.cinedoury.feature.library.LibraryViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.java.KoinJavaComponent.getKoin
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The relecture de l'interface of the 1.0.6 (`SPEC.md` § 4.35), through the view models of the app, the
 * source in memory and its Koin: a series reads the season shown only (U2), « vu » of the details goes
 * through the actions of the app (U5), a season that fails says so (U7), the specials last (U11), and
 * the A–Z jump ends on the last letter asked (U9).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = TV_1080P)
class AuditInterfaceTest {
    /** « Le hors-série », a special that airs before the second season of « Les Marées » (U11). */
    private val special =
        J3Samples.mareesPlayable[0].copy(
            id = ItemId("Les Marées-0-1"),
            title = "Le hors-série",
            episode =
                EpisodeInfo(
                    ItemId("Les Marées"),
                    "Les Marées",
                    ItemId("Les Marées-s0"),
                    seasonNumber = 0,
                    episodeNumber = 1,
                    airsBeforeSeason = 2,
                ),
        )
    private val specials =
        MediaItem(
            ItemId("Les Marées-s0"),
            ItemKind.Season,
            "Specials",
            episode = EpisodeInfo(ItemId("Les Marées"), "Les Marées", null, 0, null),
        )

    private val source =
        InMemorySource(
            server = ServerInfo(id = "home", name = "Maison", version = "12.3.0"),
            accounts = mapOf("admin" to "secret"),
            libraries = listOf(J2Samples.series),
            contents = mapOf(J2Samples.series.id to listOf(J3Samples.marees)),
            extras = J3Samples.mareesPlayable + J3Samples.mareesSeasons + special + specials,
        )

    /** The episodes of a season fail while true (U7). */
    @Volatile private var episodesFail = false

    /** The source of the app: [source], its episodes failing on demand, its A–Z counts slow on « K ». */
    private val connector =
        object : SourceConnector by source {
            override fun open(session: Session): LibrarySource {
                val library = source.open(session)
                return object : LibrarySource by library {
                    override suspend fun episodes(
                        series: ItemId,
                        season: ItemId?,
                    ): List<MediaItem> {
                        if (episodesFail) throw SourceException.Unreachable()
                        return library.episodes(series, season)
                    }

                    override suspend fun count(query: ItemQuery): Int {
                        // « K » answers after « M »: the jump must end on « M » all the same (U9).
                        if (query.titleBelow == "K") kotlinx.coroutines.delay(SLOW_MILLIS)
                        return library.count(query)
                    }
                }
            }
        }

    private object PlainCipher : TokenCipher {
        override fun encrypt(token: String) = token

        override fun decrypt(encrypted: String) = encrypted
    }

    @Before
    fun koin() {
        stopKoin()
        startKoin {
            allowOverride(true)
            androidContext(RuntimeEnvironment.getApplication())
            modules(
                dataModule,
                module {
                    single<SourceConnector> { connector }
                    single<ServerDiscovery> { ServerDiscovery { emptyFlow() } }
                    single<TokenCipher> { PlainCipher }
                },
            )
        }
        runBlocking {
            val sessions = getKoin().get<SessionManager>()
            sessions.addServer(ServerAddress.of("http://192.0.2.10:8096"))
            sessions.signIn(Credentials.Password("admin", "secret"))
        }
    }

    @After
    fun stop() = stopKoin()

    private fun details(): DetailsViewModel {
        val koin = getKoin()
        return DetailsViewModel(
            initial = J3Samples.marees,
            sessions = koin.get(),
            index = koin.get(),
            updates = koin.get(),
            quick = koin.get(),
        )
    }

    /** Runs the main looper (and lets the other threads answer) until [done]. */
    private fun waitFor(
        what: String,
        done: () -> Boolean,
    ) {
        repeat(WAITS) {
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
            Thread.sleep(STEP_MILLIS)
        }
        error("still waiting for $what")
    }

    private fun DetailsViewModel.loaded(): DetailsState {
        waitFor("the episodes") { state.value.loaded && state.value.episodes != null }
        return state.value
    }

    @Test
    fun `a series reads its seasons, its button, then the season shown only (U2)`() {
        val state = details().loaded()
        // « Mortes-eaux » is started: the button resumes it, in the first season, shown.
        assertEquals("Mortes-eaux", state.smartPlay?.episode?.title)
        assertTrue(state.smartPlay?.resume == true)
        assertEquals(ItemId("Les Marées-s1"), state.season)
        assertEquals(
            listOf(1),
            state.episodes
                .orEmpty()
                .map { it.episode?.seasonNumber }
                .distinct(),
        )
        assertEquals(1, source.calls["episodes"], "one season read, not every episode of the series")
        assertEquals(1, source.calls["seriesPlay"])
    }

    @Test
    fun `another season is read once, then shown from memory (U2)`() {
        val model = details()
        model.loaded()
        model.selectSeason(ItemId("Les Marées-s2"))
        waitFor("the second season") {
            model.state.value.episodes
                ?.firstOrNull()
                ?.episode
                ?.seasonNumber == 2
        }
        model.selectSeason(ItemId("Les Marées-s1"))
        assertEquals(
            1,
            model.state.value.episodes
                ?.firstOrNull()
                ?.episode
                ?.seasonNumber,
        )
        assertEquals(2, source.calls["episodes"])
    }

    @Test
    fun `the specials are the last tab (U11)`() {
        val state = details().loaded()
        assertEquals(listOf(1, 2, 0), state.seasons.map { it.episode?.seasonNumber })
    }

    @Test
    fun `a season that fails says so, then « Réessayer » reads it (U7)`() {
        episodesFail = true
        val model = details()
        waitFor("the failure") { model.state.value.episodesError != null }
        assertNull(model.state.value.episodes)
        assertFalse(model.state.value.nothingToPlay, "never « Rien à lire » for a failure")
        episodesFail = false
        model.retry()
        waitFor("the episodes") { model.state.value.episodes != null }
        assertNull(model.state.value.episodesError)
    }

    @Test
    fun `« vu » on the details goes everywhere, and two quick presses end in agreement (U5)`() {
        val model = details()
        val episode =
            model
                .loaded()
                .episodes
                .orEmpty()
                .single { it.title == "Le coefficient" }
        val quick = getKoin().get<QuickActions>()
        model.toggleWatched(episode)
        waitFor("the server's answer") { quick.current(episode).userData?.played == true }
        waitFor("the episode watched on the screen") {
            model.state.value.episodes
                .orEmpty()
                .single { it.id == episode.id }
                .userData
                ?.played == true
        }
        // Pressed twice quickly: whatever each press read, the screen, the memory of the menus and the
        // server end up agreeing (the second waits for the first, the answers never cross).
        model.toggleWatched(episode)
        model.toggleWatched(episode)
        val library =
            getKoin()
                .get<SessionManager>()
                .active.value!!
                .library
        waitFor("the screen, the menus and the server to agree") {
            val shown =
                model.state.value.episodes
                    .orEmpty()
                    .single { it.id == episode.id }
                    .userData
                    ?.played
            val onServer = runBlocking { library.item(episode.id) }.userData?.played
            shown != null && shown == onServer && quick.current(episode).userData?.played == onServer
        }
        // And it stays so once every answer has come back.
        Thread.sleep(SLOW_MILLIS)
        shadowOf(Looper.getMainLooper()).idle()
        val onServer = runBlocking { library.item(episode.id) }.userData?.played
        assertEquals(
            onServer,
            model.state.value.episodes
                .orEmpty()
                .single { it.id == episode.id }
                .userData
                ?.played,
        )
        assertNotNull(getKoin().get<HomeRepository>().changedAt, "the home learns it too")
    }

    @Test
    fun `the A–Z jump ends on the last letter asked (U9)`() {
        val koin = getKoin()
        val model =
            LibraryViewModel(
                J2Samples.series.id,
                koin.get(),
                koin.get(),
                koin.get(),
                koin.get(),
                koin.get(),
            )
        waitFor("the library") { model.state.value.items.total != null }
        val jumps = mutableListOf<Jump>()
        val collector = CoroutineScope(Dispatchers.Unconfined).launch { model.jumps.flow.collect { jumps += it } }
        model.jumpTo("K")
        model.jumpTo("M")
        waitFor("a jump") { jumps.isNotEmpty() }
        Thread.sleep(SLOW_MILLIS * 2)
        shadowOf(Looper.getMainLooper()).idle()
        collector.cancel()
        assertEquals(1, jumps.size, "« K », answered after « M », was cancelled: $jumps")
    }

    private companion object {
        const val WAITS = 500
        const val STEP_MILLIS = 10L
        const val SLOW_MILLIS = 300L
    }
}
