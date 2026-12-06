package fr.guim.cinedoury.core.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import fr.guim.cinedoury.core.data.quick.NotForMeNotice
import fr.guim.cinedoury.core.designsystem.component.UndoNotice
import fr.guim.cinedoury.core.designsystem.component.rememberCineFocus
import fr.guim.cinedoury.core.designsystem.mobile.MobileUndoBar
import fr.guim.cinedoury.core.designsystem.theme.CineMotion
import kotlinx.coroutines.delay

/** Test tag of the message of « Pas pour moi » (F2). */
const val NOT_FOR_ME_UNDO = "not-for-me-undo"

/** The few frames the menu takes to close and give the focus back to its card. */
private const val MENU_FRAMES = 3

/** How many frames the message keeps asking for the focus, about half a second. */
private const val FOCUS_FRAMES = 30

/**
 * The message of the last « Pas pour moi » (F2), with « Annuler », on the TV: it takes the focus once
 * the menu has closed, so that OK cancels; an arrow, or the end of its time, gives the focus back
 * ([onFocusBack]: to the card of the menu, else where the screen says). Nothing without
 * [LocalQuickActions] (screenshots), or [preview] there.
 */
@Composable
fun NotForMeUndo(
    onFocusBack: () -> Unit,
    modifier: Modifier = Modifier,
    preview: NotForMeNotice? = null,
) {
    val actions = LocalQuickActions.current
    val live = actions?.notForMeNotice?.collectAsState()
    val notice = live?.value ?: preview ?: return
    val button = remember(notice) { FocusRequester() }
    var focused by remember(notice) { mutableStateOf(false) }
    val leave = {
        actions?.dismissNotForMe(notice.card)
        if (focused) onFocusBack()
    }
    LaunchedEffect(notice) {
        if (preview != null) return@LaunchedEffect
        repeat(MENU_FRAMES) { withFrameNanos { } }
        // The mosaic recomposes when the title leaves it, a few frames later, and may take the focus
        // back: asked again at each frame until the button holds it, a short while at most.
        repeat(FOCUS_FRAMES) {
            if (!focused) runCatching { button.requestFocus() }
            withFrameNanos { }
        }
        delay(CineMotion.UNDO_NOTICE_MILLIS.toLong())
        leave()
    }
    UndoNotice(
        text = stringResource(R.string.not_for_me_notice, notice.card.cardTitle),
        action = stringResource(R.string.not_for_me_undo),
        onAction = {
            actions?.undoNotForMe()
            if (focused) onFocusBack()
        },
        focusRequester = button,
        focus = rememberCineFocus(NOT_FOR_ME_UNDO),
        modifier =
            modifier
                .testTag(NOT_FOR_ME_UNDO)
                .onFocusChanged { focused = it.hasFocus }
                .onPreviewKeyEvent { event ->
                    val away = event.key in AWAY_KEYS
                    if (away && event.type == KeyEventType.KeyDown) leave()
                    away
                },
    )
}

/** The keys that leave the message: the arrows and « Retour ». */
private val AWAY_KEYS = setOf(Key.DirectionUp, Key.DirectionDown, Key.DirectionLeft, Key.DirectionRight, Key.Back)

/** The message of the last « Pas pour moi » on the phone (F2): a snackbar with « Annuler ». */
@Composable
fun MobileNotForMeUndo(
    modifier: Modifier = Modifier,
    preview: NotForMeNotice? = null,
) {
    val actions = LocalQuickActions.current
    val live = actions?.notForMeNotice?.collectAsState()
    val notice = live?.value ?: preview ?: return
    LaunchedEffect(notice) {
        if (preview != null) return@LaunchedEffect
        delay(CineMotion.UNDO_NOTICE_MILLIS.toLong())
        actions?.dismissNotForMe(notice.card)
    }
    MobileUndoBar(
        text = stringResource(R.string.not_for_me_notice, notice.card.cardTitle),
        action = stringResource(R.string.not_for_me_undo),
        onAction = { actions?.undoNotForMe() },
        modifier = modifier.testTag(NOT_FOR_ME_UNDO),
    )
}
