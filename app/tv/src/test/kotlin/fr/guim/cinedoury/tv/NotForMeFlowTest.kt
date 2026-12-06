package fr.guim.cinedoury.tv

import android.os.Looper
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import fr.guim.cinedoury.core.data.SessionManager
import fr.guim.cinedoury.core.data.di.dataModule
import fr.guim.cinedoury.core.data.home.CardStyle
import fr.guim.cinedoury.core.data.home.HomeRepository
import fr.guim.cinedoury.core.data.home.ProfileKey
import fr.guim.cinedoury.core.data.home.continues
import fr.guim.cinedoury.core.data.security.TokenCipher
import fr.guim.cinedoury.core.designsystem.theme.CineTheme
import fr.guim.cinedoury.core.designsystem.theme.ThemeVariant
import fr.guim.cinedoury.core.model.QuickOption
import fr.guim.cinedoury.core.model.ServerInfo
import fr.guim.cinedoury.core.playback.playbackModule
import fr.guim.cinedoury.core.source.Credentials
import fr.guim.cinedoury.core.source.ServerAddress
import fr.guim.cinedoury.core.source.ServerDiscovery
import fr.guim.cinedoury.core.source.SourceConnector
import fr.guim.cinedoury.core.source.fake.InMemorySource
import fr.guim.cinedoury.core.ui.NOT_FOR_ME_UNDO
import fr.guim.cinedoury.feature.auth.authModule
import fr.guim.cinedoury.feature.details.detailsModule
import fr.guim.cinedoury.feature.home.HomePreview
import fr.guim.cinedoury.feature.home.homeModule
import fr.guim.cinedoury.feature.library.LibraryPreview
import fr.guim.cinedoury.feature.library.libraryModule
import fr.guim.cinedoury.feature.manage.manageModule
import fr.guim.cinedoury.feature.settings.settingsModule
import fr.guim.cinedoury.feature.update.updateModule
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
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
import java.time.Instant
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * « Pas pour moi » (F2) through the real app (view model, cache, quick actions, source in memory): OK
 * held on a tile of « Ce soir », « Pas pour moi »: the title leaves the mosaic at once, another tile takes
 * its place, the server is told; « Annuler », focused, puts it back.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = TV_1080P)
class NotForMeFlowTest {
    @get:Rule
    val compose = createTvComposeRule()

    private val films =
        J2Samples.movies.mapIndexed { index, film -> film.copy(dateAdded = Instant.ofEpochSecond(1_000_000L - index)) }

    private val source =
        InMemorySource(
            server = ServerInfo(id = "home", name = "Maison", version = "12.3.0"),
            accounts = mapOf("admin" to "secret"),
            libraries = listOf(J2Samples.films),
            contents = mapOf(J2Samples.films.id to films),
        )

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
                    single<SourceConnector> { source }
                    single<ServerDiscovery> { ServerDiscovery { emptyFlow() } }
                    single<TokenCipher> { PlainCipher }
                },
                authModule,
                homeModule,
                libraryModule,
                manageModule,
                detailsModule,
                settingsModule,
                playbackModule,
                updateModule,
            )
        }
        val sessions = getKoin().get<SessionManager>()
        runBlocking {
            sessions.addServer(ServerAddress.of("http://192.0.2.10:8096"))
            sessions.signIn(Credentials.Password("admin", "secret"))
        }
    }

    @After
    fun stop() {
        stopKoin()
    }

    private fun focusable(tag: String) =
        compose.onNode(hasClickAction() and (hasTestTag(tag) or hasAnyAncestor(hasTestTag(tag))))

    private fun shown(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(
        what: String,
        condition: () -> Boolean,
    ) = compose.waitUntil(what, TIMEOUT) {
        shadowOf(Looper.getMainLooper()).idle()
        runCatching(condition).getOrDefault(false).also { if (!it) Thread.sleep(POLL) }
    }

    private fun description(tag: String): String =
        focusable(tag)
            .fetchSemanticsNode()
            .config
            .getOrNull(SemanticsProperties.ContentDescription)
            ?.joinToString()
            .orEmpty()

    private fun mosaic(): List<String> = (0 until TILES).map { description(HomePreview.tonight(it)) }

    @Test
    fun aTitleNotForMeLeavesTheMosaicAndComesBackWithUndo() {
        compose.setTvContent {
            CineTheme(ThemeVariant.Dark) {
                CineApp(ThemeVariant.Dark, onToggleVariant = {}, showCatalog = false, navigator = Navigator(Route.Home))
            }
        }
        waitFor("the mosaic, full") { (0 until TILES).all { shown(HomePreview.tonight(it)) } }
        waitFor("the large tile focused") {
            runCatching { focusable(HomePreview.tonight(0)).assertIsFocused() }.isSuccess
        }
        val before = mosaic()
        // The film of the second tile: never watched, among the latest additions.
        val title = J2Samples.movies.first { it.title in before[1] }.title
        compose.onRoot().performKeyInput { pressKey(Key.DirectionRight) }
        waitFor("the second tile focused") {
            runCatching { focusable(HomePreview.tonight(1)).assertIsFocused() }.isSuccess
        }
        compose.holdOk()
        focusable("quick-${QuickOption.NotForMe.name}").performSemanticsAction(SemanticsActions.OnClick)
        // « Annuler » takes the focus once the menu has closed (checked first: the message lasts 8 s of
        // the test clock, which moves at each frame of the waits).
        waitFor("« Annuler » focused") { runCatching { focusable(NOT_FOR_ME_UNDO).assertIsFocused() }.isSuccess }
        waitFor("the title out of the mosaic, another in its place") {
            (0 until TILES).all { shown(HomePreview.tonight(it)) } && mosaic().none { title in it }
        }
        waitFor("the server told") { source.calls["setNotForMe"] == 1 }
        // OK puts the title back.
        compose.onRoot().performKeyInput { pressKey(Key.DirectionCenter) }
        waitFor("the title back in the mosaic") { mosaic().any { title in it } }
        waitFor("the server told again") { source.calls["setNotForMe"] == 2 }
        assertFalse(shown(NOT_FOR_ME_UNDO), "the message gone")
        // The focus is back on the mosaic, never lost.
        assertTrue(compose.onAllNodes(isFocused()).fetchSemanticsNodes().isNotEmpty())
    }

    private companion object {
        const val TILES = 5
        const val TIMEOUT = 10_000L
        const val POLL = 10L
    }
}
