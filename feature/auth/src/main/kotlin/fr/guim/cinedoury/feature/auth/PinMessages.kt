package fr.guim.cinedoury.feature.auth

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource

/** What the PIN pad says under its dots (TV and phone), or null. */
@Composable
internal fun PinState.messageText(): String? =
    when (message) {
        PinMessage.Wrong -> stringResource(R.string.pin_wrong)
        PinMessage.Mismatch -> stringResource(R.string.pin_mismatch)
        PinMessage.Locked -> lockedText(waitSeconds)
        null -> null
    }

/** « Trop de codes incorrects… » with the wait left, in seconds under a minute, else in minutes (S4). */
@Composable
internal fun lockedText(waitSeconds: Long): String =
    if (waitSeconds < SECONDS_PER_MINUTE) {
        pluralStringResource(R.plurals.pin_locked_seconds, waitSeconds.toInt(), waitSeconds.toInt())
    } else {
        val minutes = ((waitSeconds + SECONDS_PER_MINUTE - 1) / SECONDS_PER_MINUTE).toInt()
        pluralStringResource(R.plurals.pin_locked_minutes, minutes, minutes)
    }

private const val SECONDS_PER_MINUTE = 60L
