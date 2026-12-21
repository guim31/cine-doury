package fr.guim.cinedoury.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The audio output that goes away under the player (`SPEC.md` § 4.38): the same stream played again
 * before any fallback.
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
}
