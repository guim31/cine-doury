package fr.guim.cinedoury.mobile

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performScrollToNode
import com.github.takahirom.roborazzi.captureScreenRoboImage
import fr.guim.cinedoury.core.data.Profile
import fr.guim.cinedoury.core.designsystem.mobile.CineMobileTheme
import fr.guim.cinedoury.core.designsystem.theme.ThemeVariant
import fr.guim.cinedoury.core.model.EpisodeInfo
import fr.guim.cinedoury.core.model.ItemId
import fr.guim.cinedoury.core.model.ItemKind
import fr.guim.cinedoury.core.model.MediaItem
import fr.guim.cinedoury.core.model.SmartPlay
import fr.guim.cinedoury.core.model.User
import fr.guim.cinedoury.core.model.UserId
import fr.guim.cinedoury.core.ui.LocalClock
import fr.guim.cinedoury.feature.auth.ProfilesState
import fr.guim.cinedoury.feature.auth.mobile.MobileProfilesScreen
import fr.guim.cinedoury.feature.details.DetailsState
import fr.guim.cinedoury.feature.details.mobile.MobileDetailsScreen
import fr.guim.cinedoury.feature.details.mobile.MobileDetailsTags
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
 * A special at its place in a season, on the phone (audit de l'interface, U11): « Le hors-série »
 * between the first and the second episode of the second season, « Spéciaux » the last chip. Copied to
 * `docs/screenshots/audit-interface/`.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = PHONE)
class MobileAuditScreenshotTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val samples = MobileSamples

    @Test
    fun specialInSeason() {
        val second = samples.episodes.filter { it.episode?.seasonNumber == 2 }
        val special =
            second.first().copy(
                id = ItemId("special-1"),
                title = "Le hors-série",
                episode =
                    EpisodeInfo(
                        samples.show.id,
                        samples.show.title,
                        ItemId("season-0"),
                        0,
                        1,
                        airsBeforeSeason = 2,
                    ),
            )
        val specials =
            MediaItem(
                ItemId("season-0"),
                ItemKind.Season,
                "Specials",
                episode = EpisodeInfo(samples.show.id, null, null, 0, null),
            )
        val episodes = listOf(second[0], special) + second.drop(1)
        val state =
            DetailsState(
                item = samples.show,
                loaded = true,
                seasons = samples.seasons + specials,
                episodes = episodes,
                season = samples.seasons[1].id,
                smartPlay = SmartPlay(special, resume = false),
            )
        compose.setContent {
            CompositionLocalProvider(LocalClock provides CLOCK) {
                CineMobileTheme(variant = ThemeVariant.Dark) {
                    SampleArt.Provide {
                        MobileDetailsScreen(state, SampleArt.sources, NoDetails, NoNavigation, {})
                    }
                }
            }
        }
        compose.waitForIdle()
        // Down to the episodes, the special in the middle of the screen.
        compose
            .onAllNodes(hasScrollToIndexAction())
            .onFirst()
            .performScrollToNode(hasTestTag(MobileDetailsTags.episode(2)))
        compose.waitForIdle()
        captureScreenRoboImage("src/test/screenshots/272-special-dans-la-saison-sombre.png")
    }

    /** « Qui regarde ? » with two profiles of the same initial: two colours (U12). */
    @Test
    fun profiles() {
        val profiles =
            listOf("Rémi", "Rose", "Léa").mapIndexed { index, name ->
                Profile(
                    "home",
                    User(UserId("user-$index"), name, isAdministrator = false, hasPassword = true),
                    true,
                    false,
                )
            }
        compose.setContent {
            CineMobileTheme(variant = ThemeVariant.Dark) {
                MobileProfilesScreen(ProfilesState(profiles, loading = false), { null }, {}, {}, {}, {})
            }
        }
        compose.waitForIdle()
        captureScreenRoboImage("src/test/screenshots/274-qui-regarde-meme-initiale-sombre.png")
    }

    private companion object {
        val CLOCK: Clock = Clock.fixed(Instant.parse("2026-10-25T19:58:10Z"), ZoneId.of("Europe/Paris"))
    }
}
