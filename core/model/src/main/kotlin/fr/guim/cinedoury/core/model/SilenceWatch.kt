package fr.guim.cinedoury.core.model

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A picture without sound (`SPEC.md` § 4.38), sampled at each step of the clock of the player: the
 * stream carries an audio track the device plays ([Sample.expected]), the picture moves on, and for
 * [SILENT_AFTER] of film no audio goes to the output: no audio track is chosen ([Sample.selected]), or
 * the audio renderer has handed nothing to its output since it started ([Sample.rendered]). Once audio
 * went out, the audio is the clock of the player: if it stops, the picture stops with it.
 *
 * Only the film that moves counts: a pause, a wait for the network or a jump (more than [MAX_STEP] at
 * once) count for nothing. A stream with no audio track the device plays is never silent here: it has
 * nothing to play, which the fallback deals with ([PlaybackFallback]).
 */
class SilenceWatch(
    private val silentAfter: Duration = SILENT_AFTER,
) {
    /**
     * One look at the player.
     *
     * @param rendered how many audio buffers the output took since the audio renderer started (each
     * stream starts it again).
     */
    data class Sample(
        val position: Duration,
        val playing: Boolean,
        val expected: Boolean,
        val selected: Boolean,
        val rendered: Long,
    )

    private var lastPosition: Duration? = null
    private var silentFor = Duration.ZERO

    /** How long the picture has moved without sound; [Duration.ZERO] while sound goes out. */
    val silence: Duration get() = silentFor

    /** Whether the picture has moved for [silentAfter] without sound. */
    fun sample(sample: Sample): Boolean {
        val moved = lastPosition?.let { sample.position - it }
        val sounding = sample.selected && sample.rendered > 0
        lastPosition = sample.position
        when {
            !sample.expected || sounding -> silentFor = Duration.ZERO
            !sample.playing || moved == null || !moved.isPositive() || moved > MAX_STEP -> Unit
            else -> silentFor += moved
        }
        return silentFor >= silentAfter
    }

    /** A new stream, a new player, a jump: everything starts again. */
    fun reset() {
        lastPosition = null
        silentFor = Duration.ZERO
    }

    companion object {
        /**
         * Five seconds of film without sound: a decoder starts in well under a second, and the output
         * takes its first buffers before the picture moves (the audio is the clock of the player).
         */
        val SILENT_AFTER = 5.seconds

        /** A step larger than this is a jump, not film that played. */
        val MAX_STEP = 2.seconds
    }
}
