package fr.guim.cinedoury.tv

import androidx.compose.runtime.Composable
import fr.guim.cinedoury.core.designsystem.theme.LayoutSize
import fr.guim.cinedoury.core.designsystem.theme.ThemeVariant
import fr.guim.cinedoury.feature.player.PlayerPreview
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * D (`SPEC.md` § 4.11): the controls of the player as they show, the focus on « Lecture » at the middle
 * of the screen, in the default size, dark theme, numbered from 290 (`docs/screenshots/controles-centre/`).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = TV_1080P)
class CenteredControlsScreenshotTest {
    @get:Rule
    val compose = createTvComposeRule()

    private fun shoot(
        name: String,
        content: @Composable () -> Unit,
    ) = compose.shootJ8(name, ThemeVariant.Dark, 1f, PlayerPreview.PLAY, LayoutSize.Default, content)

    /** An episode between two: « Épisode précédent » and « Épisode suivant » against « Lecture ». */
    @Test
    fun episode() = shoot("290-lecteur-centre-episode") { J4Player(R5Samples.episodePlaying, osd = true) }

    /** A film: « Lecture » alone at the middle, the options at the end of the row. */
    @Test
    fun film() = shoot("291-lecteur-centre-film") { J4Player(J4Samples.playing, osd = true) }

    /** A trailer: no « Qualité », « Lecture » still at the middle. */
    @Test
    fun trailer() =
        shoot("292-lecteur-centre-bande-annonce") {
            J4Player(J4Samples.playing.copy(trailer = true), osd = true)
        }

    /** The first episode of a series: « Épisode suivant » only. */
    @Test
    fun firstEpisode() =
        shoot("293-lecteur-centre-premier-episode") {
            J4Player(R5Samples.episodePlaying.copy(previous = null), osd = true)
        }

    /** The last episode of a series: « Épisode précédent » only. */
    @Test
    fun lastEpisode() =
        shoot("294-lecteur-centre-dernier-episode") {
            J4Player(R5Samples.episodePlaying.copy(next = null), osd = true)
        }
}
