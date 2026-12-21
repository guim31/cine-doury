package fr.guim.cinedoury.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The audio output that goes away under the player, and the picture without sound (`SPEC.md` § 4.38):
 * the same stream played again before any fallback, and a picture that moves for 5 s without sound
 * told as silent.
 */
class AudioOutputLossTest {
    private fun stream(method: PlayMethod) =
        PlaybackStream(
            url = "http://192.0.2.10:8096/Videos/1/stream?static=true",
            method = method,
            reasons = emptySet(),
            playSessionId = "s",
            source =
                MediaSource(
                    id = "1",
                    name = null,
                    container = "mkv",
                    sizeBytes = null,
                    streams =
                        listOf(
                            MediaStream(0, StreamType.Video, "h264"),
                            MediaStream(1, StreamType.Audio, "eac3"),
                        ),
                ),
            container = "mkv",
            isHls = method != PlayMethod.DirectPlay,
            subtitles = emptyList(),
            audioIndex = 1,
            subtitleIndex = null,
            maxBitrate = null,
        )

    @Test
    fun `an audio output that went away plays the same stream again, twice at most, then falls back`() {
        val direct = stream(PlayMethod.DirectPlay)
        val loss = PlaybackFailure.AudioOutput
        assertEquals(FallbackAction.Replay, PlaybackFallback.next(direct, loss, tsTried = false, replaysLeft = 2))
        assertEquals(FallbackAction.Replay, PlaybackFallback.next(direct, loss, tsTried = false, replaysLeft = 1))
        // Gone at each try: then the audio of this file is the problem, encoded again by the server (L5).
        assertEquals(FallbackAction.Transcode, PlaybackFallback.next(direct, loss, tsTried = false, replaysLeft = 0))
        // A transcoded stream whose output went away is played again too; then its error shows.
        val transcoded = stream(PlayMethod.Transcode)
        assertEquals(FallbackAction.Replay, PlaybackFallback.next(transcoded, loss, tsTried = false, replaysLeft = 2))
        assertEquals(
            FallbackAction.ShowError,
            PlaybackFallback.next(transcoded, loss, tsTried = false, replaysLeft = 0),
        )
    }

    @Test
    fun `a decoder that is missing still falls back at once`() {
        val direct = stream(PlayMethod.DirectPlay)
        assertEquals(
            FallbackAction.Transcode,
            PlaybackFallback.next(direct, PlaybackFailure.Decoder, tsTried = false, replaysLeft = 2),
        )
    }

    private val step = 250.milliseconds

    /** [duration] of film playing, one look every [step]. */
    private fun SilenceWatch.play(
        from: Duration,
        duration: Duration,
        selected: Boolean = true,
        rendered: (Int) -> Long,
        expected: Boolean = true,
    ): Boolean {
        var silent = false
        val steps = (duration / step).toInt()
        for (i in 0..steps) {
            silent = sample(SilenceWatch.Sample(from + step * i, true, expected, selected, rendered(i)))
        }
        return silent
    }

    @Test
    fun `sound going out is never silent`() {
        val watch = SilenceWatch()
        assertFalse(watch.play(Duration.ZERO, 60.seconds, rendered = { it * 12L }))
        assertEquals(Duration.ZERO, watch.silence)
    }

    @Test
    fun `no audio track chosen while the stream carries one is silent after 5 s of film`() {
        val watch = SilenceWatch()
        assertFalse(watch.play(Duration.ZERO, 4.seconds, selected = false, rendered = { 0 }))
        assertTrue(watch.play(4.seconds, 2.seconds, selected = false, rendered = { 0 }))
    }

    @Test
    fun `an audio track chosen whose output takes nothing is silent too`() {
        val watch = SilenceWatch()
        assertTrue(watch.play(Duration.ZERO, 6.seconds, rendered = { 0 }))
    }

    @Test
    fun `an output that took the audio ahead and takes nothing for a while is not silent`() {
        // A large output buffer: everything taken at once, then nothing for seconds; the audio is the clock.
        val watch = SilenceWatch()
        assertFalse(watch.play(Duration.ZERO, 20.seconds, rendered = { 300 }))
    }

    @Test
    fun `a pause, a wait or a jump count for nothing`() {
        val watch = SilenceWatch()
        watch.play(Duration.ZERO, 3.seconds, selected = false, rendered = { 0 })
        // Paused for a minute: the position stands still.
        repeat(240) { assertFalse(watch.sample(SilenceWatch.Sample(3.seconds, false, true, false, 0))) }
        // A jump of ten minutes.
        assertFalse(watch.sample(SilenceWatch.Sample(10.seconds * 60, true, true, false, 0)))
        assertTrue(watch.silence < SilenceWatch.SILENT_AFTER)
    }

    @Test
    fun `a stream without an audio track the device plays is never silent here`() {
        val watch = SilenceWatch()
        assertFalse(watch.play(Duration.ZERO, 60.seconds, selected = false, rendered = { 0 }, expected = false))
    }

    @Test
    fun `sound that comes starts the count again, and so does a reset`() {
        val watch = SilenceWatch()
        watch.play(Duration.ZERO, 4.seconds, rendered = { 0 })
        watch.play(4.seconds, 1.seconds, rendered = { 1L + it })
        assertEquals(Duration.ZERO, watch.silence)
        // The audio track no longer chosen: silence again.
        watch.play(5.seconds, 4.seconds, selected = false, rendered = { 0 })
        watch.reset()
        assertFalse(watch.play(9.seconds, 4.seconds, rendered = { 0 }))
    }
}
