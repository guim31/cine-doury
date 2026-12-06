package fr.guim.cinedoury.tv

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import fr.guim.cinedoury.core.data.home.CardStyle
import fr.guim.cinedoury.core.data.home.HomeLayouts
import fr.guim.cinedoury.core.data.home.HomeRowType
import fr.guim.cinedoury.core.data.home.HomeSeasons
import fr.guim.cinedoury.core.data.home.TonightKind
import fr.guim.cinedoury.core.data.home.TonightTile
import fr.guim.cinedoury.core.data.quick.NotForMeNotice
import fr.guim.cinedoury.core.designsystem.theme.LayoutSize
import fr.guim.cinedoury.core.designsystem.theme.ThemeVariant
import fr.guim.cinedoury.core.model.ItemId
import fr.guim.cinedoury.core.model.MediaItem
import fr.guim.cinedoury.core.model.QuickOption
import fr.guim.cinedoury.core.model.QuickOptions
import fr.guim.cinedoury.core.ui.NOT_FOR_ME_UNDO
import fr.guim.cinedoury.core.ui.QuickMenuHost
import fr.guim.cinedoury.core.ui.rememberQuickMenu
import fr.guim.cinedoury.feature.home.HomePreview
import fr.guim.cinedoury.feature.home.HomeRow
import fr.guim.cinedoury.feature.home.HomeScreen
import fr.guim.cinedoury.feature.home.HomeSettingsScreen
import fr.guim.cinedoury.feature.home.HomeState
import fr.guim.cinedoury.feature.home.TonightState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The row of the season (F1) and « Pas pour moi » (F2), `SPEC.md` § 4.36: a Shield in 4K, dark theme,
 * numbered from 280 (`docs/screenshots/saison-pas-pour-moi/`). Test titles only.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = TV_4K_SHIELD)
class SeasonScreenshotTest {
    @get:Rule
    val compose = createTvComposeRule()

    private fun shoot(
        name: String,
        focused: String?,
        content: @Composable () -> Unit,
    ) = compose.shootJ8(name, ThemeVariant.Dark, 1f, focused, LayoutSize.Default, content)

    /** F1: in December, a title of the season in the mosaic, focused; the row « Noël » under « Continuer ». */
    @Test
    fun seasonalTile() = shoot("280-accueil-noel-mosaique", HomePreview.tonight(3)) { Home(SeasonSamples.home) }

    /** F1: the row « Noël », its first card focused. */
    @Test
    fun seasonalRow() =
        shoot("281-accueil-noel-rangee", HomePreview.card(SeasonSamples.ROW, 0)) {
            Home(SeasonSamples.home.copy(tonight = null))
        }

    /** F1: « Personnaliser l'accueil », the row of the season chosen: when it shows. */
    @Test
    fun customize() =
        shoot("282-personnaliser-rangee-de-saison", null) {
            HomeSettingsScreen(
                R5Samples.customizationWithMosaic,
                actions = null,
                selectedRow = HomeLayouts.SEASONAL_ID,
            )
        }

    /** F2: OK held on a tile of the mosaic, « Pas pour moi » focused. */
    @Test
    fun menu() =
        shoot("283-mosaique-menu-pas-pour-moi", HomePreview.tonight(2)) {
            val card = SeasonSamples.notForMe
            Box(Modifier.fillMaxSize()) {
                Home(SeasonSamples.home)
                val menu = rememberQuickMenu()
                LaunchedEffect(card) { menu.open(card) }
                QuickMenuHost(
                    menu,
                    NoHomeNavigation,
                    previewFocusedIndex = QuickOptions.of(card).indexOf(QuickOption.NotForMe),
                )
            }
        }

    /** F2: the title has left the mosaic, another took its place; « Annuler » focused for a while. */
    @Test
    fun undo() =
        shoot("284-mosaique-pas-pour-moi-annuler", NOT_FOR_ME_UNDO) {
            Home(SeasonSamples.afterNotForMe, NotForMeNotice(SeasonSamples.notForMe))
        }

    @Composable
    private fun Home(
        state: HomeState,
        notice: NotForMeNotice? = null,
    ) = HomeScreen(
        state = state,
        sources = J2Samples.noImages,
        navigation = NoHomeNavigation,
        onRetry = {},
        previewNotForMe = notice,
    )
}

/** Christmas on the home (F1) and « Pas pour moi » (F2): test titles. */
object SeasonSamples {
    const val ROW = "seasonal:christmas"

    private val titles =
        listOf(
            "Le Traîneau perdu",
            "Minuit à la crèche",
            "Neige sur Valmont",
            "Le Sapin du phare",
            "Les Lutins du port",
            "Douze coups",
            "La Veillée",
            "Le Grenier de décembre",
        )

    val christmas: List<MediaItem> =
        titles.mapIndexed { index, title ->
            J2Samples.movies[(index * 3 + 1) % J2Samples.movies.size].copy(
                id = ItemId("noel-$index"),
                title = title,
                year = 1990 + index * 4,
            )
        }

    private val row =
        HomeRow(ROW, HomeRowType.Seasonal, null, CardStyle.Poster, christmas, season = HomeSeasons.CHRISTMAS)

    private val base = R5Samples.tonight

    private val tiles: List<TonightTile> = base.tonight!!.tiles

    /** The episode of « À suivre » the menu is opened on. */
    val notForMe: MediaItem = tiles[2].item

    /** The mosaic of the essai réel 5, a title of the season in fourth. */
    val home: HomeState =
        base.copy(
            tonight =
                TonightState(
                    tiles.take(3) +
                        TonightTile(christmas[0], TonightKind.Seasonal, HomeSeasons.CHRISTMAS) +
                        tiles[3],
                ),
            rows = base.rows!!.toMutableList().apply { add(1, row) },
        )

    /** After « Pas pour moi » on the episode: the next titles move up, one more to rediscover. */
    val afterNotForMe: HomeState =
        home.copy(
            tonight =
                TonightState(
                    home.tonight!!.tiles.filterNot { it.item == notForMe } + tiles[4],
                ),
        )
}
