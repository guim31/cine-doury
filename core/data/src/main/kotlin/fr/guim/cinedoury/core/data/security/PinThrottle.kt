package fr.guim.cinedoury.core.data.security

import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * The wait after wrong PINs (S4, `SPEC.md` § 4.33): [FREE_ATTEMPTS] tries, then 30 s, doubled at each
 * new failure, an hour at most. Kept on the device per profile (`AppPreferences.pinFailures`): leaving
 * the screen or restarting the app does not start it over. Ten thousand PINs then take months.
 */
object PinThrottle {
    const val FREE_ATTEMPTS = 5
    private val FIRST_WAIT = 30.seconds
    val LONGEST_WAIT: Duration = 1.hours

    /** The wait after [failures] wrong PINs in a row. */
    fun waitAfter(failures: Int): Duration {
        if (failures < FREE_ATTEMPTS) return Duration.ZERO
        val doublings = (failures - FREE_ATTEMPTS).coerceAtMost(MAX_DOUBLINGS)
        return (FIRST_WAIT * (1L shl doublings).toDouble()).coerceAtMost(LONGEST_WAIT)
    }

    /**
     * When a lock set at [until] ends seen from [now]: never later than the longest wait, so that a
     * clock set back does not lock a profile for good.
     */
    fun lockedUntil(
        until: Instant?,
        now: Instant,
    ): Instant? {
        if (until == null || !now.isBefore(until)) return null
        val latest = now.plusSeconds(LONGEST_WAIT.inWholeSeconds)
        return if (until.isAfter(latest)) latest else until
    }

    private const val MAX_DOUBLINGS = 16
}

/** What a PIN typed gives (S4). */
sealed interface PinCheck {
    data object Right : PinCheck

    /** Wrong; [lockedUntil] when it starts a wait. */
    data class Wrong(
        val lockedUntil: Instant?,
    ) : PinCheck

    /** Not even checked: the profile waits until [until] after too many wrong PINs. */
    data class Locked(
        val until: Instant,
    ) : PinCheck
}
