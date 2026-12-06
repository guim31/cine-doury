package fr.guim.cinedoury.mobile

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performScrollToNode
import com.github.takahirom.roborazzi.captureScreenRoboImage
import fr.guim.cinedoury.core.data.home.CardStyle
import fr.guim.cinedoury.core.data.home.HomeRowType
import fr.guim.cinedoury.core.data.home.HomeSeasons
import fr.guim.cinedoury.core.data.home.TonightKind
import fr.guim.cinedoury.core.data.home.TonightTile
import fr.guim.cinedoury.core.data.quick.NotForMeNotice
import fr.guim.cinedoury.core.designsystem.mobile.CineMobileTheme
import fr.guim.cinedoury.core.designsystem.theme.ThemeVariant
import fr.guim.cinedoury.core.model.ItemId
import fr.guim.cinedoury.core.ui.LocalClock
import fr.guim.cinedoury.core.ui.mobile.MobileQuickMenu
import fr.guim.cinedoury.feature.home.HomeRow
import fr.guim.cinedoury.feature.home.HomeState
import fr.guim.cinedoury.feature.home.TonightState
import fr.guim.cinedoury.feature.home.mobile.MobileHomeScreen
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

/**
 * The row of the season (F1) and « Pas pour moi » (F2) on the phone, dark theme, numbered from 285
 * (`docs/screenshots/saison-pas-pour-moi/`). Test titles only.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = PHONE)
class MobileSeasonScreenshotTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val samples = MobileSamples

    private val christmas =
        listOf("Le Traîneau perdu", "Minuit à la crèche", "Neige sur Valmont", "Le Sapin du phare", "Douze coups")
            .mapIndexed { index, title ->
                samples.movies[(index + 2) % samples.movies.size].copy(id = ItemId("noel-$index"), title = title)
            }

    private val home: HomeState =
        samples.home.copy(
            rows =
                samples.home.rows!!.toMutableList().apply {
                    add(
                        1,
                        HomeRow(
                            "seasonal:christmas",
                            HomeRowType.Seasonal,
                            null,
                            CardStyle.Poster,
                            christmas,
                            season = HomeSeasons.CHRISTMAS,
                        ),
                    )
                },
        )

    /** The episode of « À suivre » in the mosaic. */
    private val notForMe = home.tonight!!.tiles[1].item

    /** F1: the row « Noël » under « Continuer ». */
    @Test
    fun seasonalRow() {
        set { MobileHomeScreen(home, SampleArt.sources, NoNavigation) }
        compose.onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToNode(hasText("Noël"))
        compose.waitForIdle()
        captureScreenRoboImage("src/test/screenshots/285-accueil-noel-sombre.png")
    }

    /** F2: the menu of a tile of « Ce soir », « Pas pour moi » last. */
    @Test
    fun menu() {
        set {
            val menu = remember { MobileQuickMenu().also { it.open(notForMe) } }
            MobileHomeScreen(home, SampleArt.sources, NoNavigation, menu = menu)
        }
        captureScreenRoboImage("src/test/screenshots/286-mosaique-menu-pas-pour-moi-sombre.png")
    }

    /** F2: the title has left the mosaic, another took its place; « Annuler » for a while. */
    @Test
    fun undo() {
        val tiles =
            home.tonight!!.tiles.filterNot { it.item == notForMe } +
                TonightTile(samples.movies[7], TonightKind.Rediscover)
        set {
            MobileHomeScreen(
                home.copy(tonight = TonightState(tiles)),
                SampleArt.sources,
                NoNavigation,
                previewNotForMe = NotForMeNotice(notForMe),
            )
        }
        captureScreenRoboImage("src/test/screenshots/287-mosaique-pas-pour-moi-annuler-sombre.png")
    }

    private fun set(content: @Composable () -> Unit) {
        compose.setContent {
            CompositionLocalProvider(LocalClock provides CLOCK) {
                CineMobileTheme(variant = ThemeVariant.Dark) { SampleArt.Provide(content) }
            }
        }
        compose.waitForIdle()
    }

    private companion object {
        val CLOCK: Clock = Clock.fixed(Instant.parse("2026-12-06T19:58:10Z"), ZoneId.of("Europe/Paris"))
    }
}
