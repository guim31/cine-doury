package fr.guim.cinedoury.feature.manage

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.tv.material3.Text
import fr.guim.cinedoury.core.data.SessionManager
import fr.guim.cinedoury.core.data.security.PinCheck
import fr.guim.cinedoury.core.data.security.PinHasher
import fr.guim.cinedoury.core.designsystem.component.CineIcons
import fr.guim.cinedoury.core.designsystem.component.InitialFocus
import fr.guim.cinedoury.core.designsystem.component.KeypadKey
import fr.guim.cinedoury.core.designsystem.component.PinDots
import fr.guim.cinedoury.core.designsystem.component.SecondaryButton
import fr.guim.cinedoury.core.designsystem.component.asHeading
import fr.guim.cinedoury.core.designsystem.component.rememberCineFocus
import fr.guim.cinedoury.core.designsystem.theme.CineSizes
import fr.guim.cinedoury.core.designsystem.theme.CineSpacing
import fr.guim.cinedoury.core.designsystem.theme.CineTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant

/**
 * The PIN of the open profile, typed again before files are deleted (S4, `SPEC.md` § 4.33): a child
 * on a profile left open does not empty the library. The app provides it ([LocalDeletionPin]); without
 * it (previews), no PIN is asked here, and [ItemManager.delete] refuses a profile with a PIN anyway.
 */
interface DeletionPin {
    /** Whether the open profile has a PIN to type before a deletion. */
    fun required(): Boolean

    suspend fun check(pin: String): PinCheck

    /** The time the waits after wrong PINs are counted on. */
    fun now(): Instant
}

/** [DeletionPin] by the [SessionManager]: the same PIN, and the same waits, as at the profile picker. */
class SessionDeletionPin(
    private val sessions: SessionManager,
) : DeletionPin {
    override fun required(): Boolean = sessions.deletionNeedsPin()

    override suspend fun check(pin: String): PinCheck = sessions.confirmPin(pin)

    override fun now(): Instant = sessions.now()
}

val LocalDeletionPin = staticCompositionLocalOf<DeletionPin?> { null }

/** Tags of the PIN box, for tests. */
object DeletionPinTags {
    const val DIALOG = "deletion-pin"
    const val MESSAGE = "deletion-pin-message"

    fun key(digit: Char) = "deletion-pin-key-$digit"
}

private val DialogShape = RoundedCornerShape(CineSizes.cardCorner)
private val KeypadRows = listOf("123", "456", "789")
private const val MILLIS_PER_SECOND = 1_000L
private const val SECONDS_PER_MINUTE = 60L

/**
 * Four digits, from the number keys of the remote or the pad on screen; the deletion goes on at the
 * right PIN ([onConfirmed]); « Annuler » stops it. After wrong PINs, the waits of the profile picker.
 */
@Composable
fun DeletionPinDialog(
    pin: DeletionPin,
    onConfirmed: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = CineTheme.colors
    val scope = rememberCoroutineScope()
    var digits by remember { mutableStateOf("") }
    var wrong by remember { mutableStateOf(false) }
    var lockedUntil by remember { mutableStateOf<Instant?>(null) }
    var waitSeconds by remember { mutableLongStateOf(0L) }
    var checking by remember { mutableStateOf(false) }
    val five = remember { FocusRequester() }

    LaunchedEffect(lockedUntil) {
        val until = lockedUntil ?: return@LaunchedEffect
        var left = (Duration.between(pin.now(), until).toMillis() + MILLIS_PER_SECOND - 1) / MILLIS_PER_SECOND
        while (left > 0) {
            waitSeconds = left
            delay(MILLIS_PER_SECOND)
            left--
        }
        waitSeconds = 0
        lockedUntil = null
    }

    fun type(digit: Char) {
        if (checking || lockedUntil != null || digits.length >= PinHasher.PIN_DIGITS) return
        digits += digit
        wrong = false
        if (digits.length < PinHasher.PIN_DIGITS) return
        val typed = digits
        checking = true
        scope.launch {
            val check = pin.check(typed)
            checking = false
            digits = ""
            when (check) {
                PinCheck.Right -> {
                    onConfirmed()
                }

                is PinCheck.Wrong -> {
                    wrong = true
                    lockedUntil = check.lockedUntil
                }

                is PinCheck.Locked -> {
                    lockedUntil = check.until
                }
            }
        }
    }

    fun erase() {
        if (lockedUntil == null) digits = digits.dropLast(1)
    }

    Box(
        modifier =
            modifier
                .fillMaxSize()
                .background(colors.dialogScrim)
                .testTag(DeletionPinTags.DIALOG),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier =
                Modifier
                    // The focus stays in the box: the screen behind it is out of reach.
                    .focusProperties { onExit = { cancelFocusChange() } }
                    .focusGroup()
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        val digit = DigitKeys[event.key]
                        when {
                            digit != null -> {
                                type(digit)
                                true
                            }

                            event.key == Key.Backspace || event.key == Key.Delete -> {
                                erase()
                                true
                            }

                            else -> {
                                false
                            }
                        }
                    }.width(CineSizes.dialogWidth)
                    .background(colors.surface2, DialogShape)
                    .padding(CineSpacing.l),
            verticalArrangement = Arrangement.spacedBy(CineSpacing.s),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = stringResource(R.string.delete_pin_title),
                style = CineTheme.typography.title1,
                color = colors.text,
                modifier = Modifier.asHeading(),
            )
            PinDots(filled = digits.length, error = wrong || lockedUntil != null)
            val message =
                when {
                    lockedUntil != null && waitSeconds >= SECONDS_PER_MINUTE -> {
                        val minutes = ((waitSeconds + SECONDS_PER_MINUTE - 1) / SECONDS_PER_MINUTE).toInt()
                        pluralStringResource(R.plurals.delete_pin_locked_minutes, minutes, minutes)
                    }

                    lockedUntil != null -> {
                        pluralStringResource(
                            R.plurals.delete_pin_locked_seconds,
                            waitSeconds.toInt(),
                            waitSeconds.toInt(),
                        )
                    }

                    wrong -> {
                        stringResource(R.string.delete_pin_wrong)
                    }

                    else -> {
                        stringResource(R.string.delete_pin_message)
                    }
                }
            Text(
                text = message,
                style = CineTheme.typography.caption,
                color = if (wrong || lockedUntil != null) colors.danger else colors.text2,
                modifier = Modifier.testTag(DeletionPinTags.MESSAGE),
            )
            Column(verticalArrangement = Arrangement.spacedBy(CineSpacing.s)) {
                KeypadRows.forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(CineSpacing.s)) {
                        row.forEach { digit ->
                            KeypadKey(
                                onClick = { type(digit) },
                                digit = digit,
                                focusRequester = if (digit == '5') five else null,
                                focus = rememberCineFocus(DeletionPinTags.key(digit)),
                                modifier = Modifier.testTag(DeletionPinTags.key(digit)),
                            )
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(CineSpacing.s)) {
                    Spacer(Modifier.size(CineSizes.keypadKey))
                    KeypadKey(
                        onClick = { type('0') },
                        digit = '0',
                        modifier = Modifier.testTag(DeletionPinTags.key('0')),
                    )
                    KeypadKey(
                        onClick = ::erase,
                        icon = CineIcons.Backspace,
                        contentDescription = stringResource(R.string.delete_pin_erase),
                        modifier = Modifier.testTag(DeletionPinTags.key('<')),
                    )
                }
            }
            SecondaryButton(text = stringResource(R.string.delete_cancel), onClick = onCancel)
        }
    }
    InitialFocus(five)
}

private val DigitKeys =
    mapOf(
        Key.Zero to '0',
        Key.One to '1',
        Key.Two to '2',
        Key.Three to '3',
        Key.Four to '4',
        Key.Five to '5',
        Key.Six to '6',
        Key.Seven to '7',
        Key.Eight to '8',
        Key.Nine to '9',
        Key.NumPad0 to '0',
        Key.NumPad1 to '1',
        Key.NumPad2 to '2',
        Key.NumPad3 to '3',
        Key.NumPad4 to '4',
        Key.NumPad5 to '5',
        Key.NumPad6 to '6',
        Key.NumPad7 to '7',
        Key.NumPad8 to '8',
        Key.NumPad9 to '9',
    )
