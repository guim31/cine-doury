package fr.guim.cinedoury.tv

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import fr.guim.cinedoury.core.designsystem.theme.CineSpacing
import fr.guim.cinedoury.core.designsystem.theme.CineTheme
import fr.guim.cinedoury.core.designsystem.theme.ThemeVariant
import fr.guim.cinedoury.feature.player.PlayerPreview
import fr.guim.cinedoury.feature.player.PlayerScreen
import fr.guim.cinedoury.feature.player.PlayerState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs
import kotlin.test.assertTrue

/**
 * D (`SPEC.md` § 4.11): « Lecture » at the middle of the screen whatever the buttons around it, the
 * episodes against it; the focus on it when the interface shows, on the bar when a jump or a search
 * shows it. The film is paused: the interface stays (it hides 4 s after the last key while it plays).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = TV_1080P)
class CenteredControlsTest {
    @get:Rule
    val compose = createTvComposeRule()

    private var shown by mutableStateOf(J4Samples.playing)

    private fun player(
        state: PlayerState,
        osd: Boolean = false,
    ) {
        shown = state
        compose.setTvContent {
            CineTheme(ThemeVariant.Dark) {
                PlayerScreen(
                    state = shown.copy(playing = false),
                    actions = J4Samples.noActions,
                    sources = SampleArt.sources,
                    onBack = {},
                    previewOsd = osd,
                    video = {},
                )
            }
        }
        compose.waitForIdle()
    }

    private fun press(key: Key) {
        compose.onRoot().performKeyInput { pressKey(key) }
        compose.waitForIdle()
    }

    /** The focusable button under the tag of a button of the design system (on its container). */
    private fun button(tag: String): SemanticsNodeInteraction =
        compose.onNode(hasClickAction() and hasAnyAncestor(hasTestTag(tag)))

    private fun bounds(tag: String): DpRect = compose.onNodeWithTag(tag).getBoundsInRoot()

    private val DpRect.centerX: Dp get() = (left + right) / 2

    private fun assertNear(
        expected: Dp,
        actual: Dp,
        what: String,
    ) = assertTrue(abs((expected - actual).value) < TOLERANCE, "$what: $actual, not $expected")

    @Test
    fun okShowsTheInterfaceWithTheFocusOnPlay() {
        player(R5Samples.episodePlaying)
        press(Key.DirectionCenter)
        button(PlayerPreview.PLAY).assertIsFocused()
        // ↑ the bar, ↓ « Lecture » again.
        press(Key.DirectionUp)
        compose.onNodeWithTag(PlayerPreview.PROGRESS).assertIsFocused()
        press(Key.DirectionDown)
        button(PlayerPreview.PLAY).assertIsFocused()
        // ← → along the row, in its order.
        press(Key.DirectionLeft)
        button(PlayerPreview.PREVIOUS_EPISODE).assertIsFocused()
        press(Key.DirectionRight)
        press(Key.DirectionRight)
        button(PlayerPreview.NEXT_EPISODE).assertIsFocused()
        press(Key.DirectionRight)
        button(PlayerPreview.TRACKS).assertIsFocused()
    }

    @Test
    fun aJumpShowsTheInterfaceWithTheFocusOnTheBar() {
        player(J4Samples.playing)
        press(Key.DirectionRight)
        compose.onNodeWithTag(PlayerPreview.PROGRESS).assertIsFocused()
    }

    @Test
    fun aSearchShowsTheInterfaceWithTheFocusOnTheBar() {
        player(J4Samples.playing)
        press(Key.MediaFastForward)
        compose.onNodeWithTag(PlayerPreview.PROGRESS).assertIsFocused()
    }

    @Test
    fun theVerticalKeysShowTheInterfaceWithTheFocusOnPlay() {
        player(J4Samples.playing)
        press(Key.DirectionDown)
        button(PlayerPreview.PLAY).assertIsFocused()
    }

    @Test
    fun playIsAtTheMiddleWhateverTheButtons() {
        val cases =
            mapOf(
                "an episode between two" to R5Samples.episodePlaying,
                "the first episode" to R5Samples.episodePlaying.copy(previous = null),
                "the last episode" to R5Samples.episodePlaying.copy(next = null),
                "a film" to J4Samples.playing,
                "a trailer" to J4Samples.playing.copy(trailer = true),
            )
        player(J4Samples.playing, osd = true)
        for ((what, state) in cases) {
            compose.runOnIdle { shown = state }
            compose.waitForIdle()
            val screen = bounds("player")
            val play = bounds(PlayerPreview.PLAY)
            assertNear(screen.centerX, play.centerX, "« Lecture » of $what")
            if (state.previous != null) {
                assertNear(play.left - CineSpacing.m, bounds(PlayerPreview.PREVIOUS_EPISODE).right, "previous of $what")
            }
            if (state.next != null) {
                assertNear(play.right + CineSpacing.m, bounds(PlayerPreview.NEXT_EPISODE).left, "next of $what")
            }
            // The options never come before « Lecture ».
            assertTrue(bounds(PlayerPreview.TRACKS).left > play.right, what)
        }
    }

    private companion object {
        /** Half a dp: the rounding of the layout to whole pixels. */
        const val TOLERANCE = 0.5f
    }
}
