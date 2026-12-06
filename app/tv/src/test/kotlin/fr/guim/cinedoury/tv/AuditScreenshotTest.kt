package fr.guim.cinedoury.tv

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import fr.guim.cinedoury.core.data.Profile
import fr.guim.cinedoury.core.designsystem.component.LocalPreviewFocus
import fr.guim.cinedoury.core.designsystem.theme.CineTheme
import fr.guim.cinedoury.core.designsystem.theme.ThemeVariant
import fr.guim.cinedoury.core.model.EpisodeInfo
import fr.guim.cinedoury.core.model.ImageType
import fr.guim.cinedoury.core.model.ItemId
import fr.guim.cinedoury.core.model.ItemImages
import fr.guim.cinedoury.core.model.ItemKind
import fr.guim.cinedoury.core.model.MediaItem
import fr.guim.cinedoury.core.model.SmartPlay
import fr.guim.cinedoury.core.model.User
import fr.guim.cinedoury.core.model.UserData
import fr.guim.cinedoury.core.model.UserId
import fr.guim.cinedoury.core.ui.LocalClock
import fr.guim.cinedoury.feature.auth.AuthPreview
import fr.guim.cinedoury.feature.auth.ProfilesScreen
import fr.guim.cinedoury.feature.auth.ProfilesState
import fr.guim.cinedoury.feature.details.DetailsPreview
import fr.guim.cinedoury.feature.details.DetailsScreen
import fr.guim.cinedoury.feature.details.DetailsState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Screenshots of the relecture de l'interface (`SPEC.md` § 4.35), dark theme, 1920 × 1080: a series of
 * 30 seasons, the tabs scrolled to the 28th (U6), a special at its place in a season (U11), and
 * « Qui regarde ? » with two profiles of the same initial (U12).
 * Copied to `docs/screenshots/audit-interface/` with the « avant » of the 1.0.6.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = TV_1080P)
class AuditScreenshotTest {
    @get:Rule
    val compose = createTvComposeRule()

    private val series = ItemId("Longue")

    private fun season(number: Int) =
        MediaItem(
            ItemId("Longue-s$number"),
            ItemKind.Season,
            if (number == 0) "Specials" else "Saison $number",
            userData = UserData(false, Duration.ZERO, 0, false, unplayedCount = 3),
            episode = EpisodeInfo(series, "La Longue Saga", null, number, null),
        )

    private fun episode(
        season: Int,
        number: Int,
        title: String,
        played: Boolean = false,
        airsBefore: Int? = null,
    ) = MediaItem(
        id = ItemId("Longue-$season-$number"),
        kind = ItemKind.Episode,
        title = title,
        overview = "Épisode $number. La caravane reprend la route au petit matin.",
        runtime = 24.minutes,
        premiereDate = LocalDate.of(1990 + season, 1, number),
        images = ItemImages(primary = SampleArt.image("$title $number", ImageType.Thumb)),
        userData = UserData(played, Duration.ZERO, if (played) 1 else 0, false),
        episode =
            EpisodeInfo(
                series,
                "La Longue Saga",
                ItemId("Longue-s$season"),
                season,
                number,
                airsBeforeSeason = airsBefore,
            ),
    )

    private val longue =
        J3Samples.marees.copy(
            id = series,
            title = "La Longue Saga",
            childCount = 30,
            overview = "Trente saisons sur les routes : une caravane, ses familles, ses haltes.",
        )

    /** 30 seasons, the 28th shown: its tab and « Marquer la saison comme vue » within reach (U6). */
    private val thirty: DetailsState
        get() {
            val episodes = (1..3).map { episode(28, it, listOf("Le col", "La halte", "Le gué")[it - 1]) }
            return DetailsState(
                item = longue,
                loaded = true,
                seasons = (1..30).map(::season),
                episodes = episodes,
                season = ItemId("Longue-s28"),
                smartPlay = SmartPlay(episodes.first(), resume = false),
            )
        }

    /** The second season, « Le hors-série » between its first and second episodes (U11). */
    private val special: DetailsState
        get() {
            val episodes =
                listOf(
                    episode(2, 1, "Le départ", played = true),
                    episode(0, 1, "Le hors-série", airsBefore = 2),
                    episode(2, 2, "La traversée"),
                    episode(2, 3, "L'arrivée"),
                )
            return DetailsState(
                item = longue,
                loaded = true,
                seasons = listOf(season(1), season(2), season(0)),
                episodes = episodes,
                season = ItemId("Longue-s2"),
                smartPlay = SmartPlay(episodes[1], resume = false),
            )
        }

    @Test
    fun thirtySeasons() = shoot("270-trente-saisons", DetailsPreview.season(27)) { Details(thirty) }

    @Test
    fun specialInSeason() = shoot("271-special-dans-la-saison", DetailsPreview.episode(1)) { Details(special) }

    /** « Qui regarde ? » with two profiles of the same initial: two colours (U12). */
    @Test
    fun profiles() =
        shoot("273-qui-regarde-meme-initiale", AuthPreview.PROFILE) {
            ProfilesScreen(ProfilesState(sameInitial, loading = false), { null }, {}, {}, {}, {})
        }

    private val sameInitial =
        listOf("Rémi", "Rose", "Léa").mapIndexed { index, name ->
            Profile("home", User(UserId("user-$index"), name, isAdministrator = false, hasPassword = true), true, false)
        }

    @Composable
    private fun Details(state: DetailsState) {
        DetailsScreen(
            state = state,
            sources = SampleArt.sources,
            actions = NoDetailsActions,
            navigation = NoDetailsNavigation,
            previewFirstItem = 1,
        )
    }

    private fun shoot(
        name: String,
        focused: String,
        content: @Composable () -> Unit,
    ) {
        compose.setContent {
            CineTheme(variant = ThemeVariant.Dark) {
                CompositionLocalProvider(LocalPreviewFocus provides focused, LocalClock provides J3Samples.clock) {
                    SampleArt.Provide(content)
                }
            }
        }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(SETTLE_MILLIS)
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("src/test/screenshots/$name-sombre.png")
    }

    private companion object {
        const val SETTLE_MILLIS = 1_000L
    }
}
