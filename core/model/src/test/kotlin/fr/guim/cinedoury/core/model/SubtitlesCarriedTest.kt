package fr.guim.cinedoury.core.model

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Subtitles chosen before the tracks of the stream are known (L8): only those it carries for sure. */
class SubtitlesCarriedTest {
    private fun stream(
        method: PlayMethod,
        subtitleIndex: Int? = null,
    ) = PlaybackStream(
        url = "http://192.0.2.10:8096/videos/1/master.m3u8",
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
                        MediaStream(0, StreamType.Video, "hevc"),
                        MediaStream(1, StreamType.Audio, "eac3"),
                        MediaStream(2, StreamType.Subtitle, "subrip"),
                        MediaStream(3, StreamType.Subtitle, "PGSSUB"),
                        MediaStream(4, StreamType.Subtitle, "PGSSUB"),
                    ),
            ),
        container = "mp4",
        isHls = method != PlayMethod.DirectPlay,
        subtitles =
            listOf(
                SubtitleDelivery(2, SubtitleMethod.External, url = "/Videos/1/Subtitles/2/Stream.srt"),
                SubtitleDelivery(
                    3,
                    if (method ==
                        PlayMethod.DirectPlay
                    ) {
                        SubtitleMethod.Embed
                    } else {
                        SubtitleMethod.Encode
                    },
                ),
                SubtitleDelivery(
                    4,
                    if (method ==
                        PlayMethod.DirectPlay
                    ) {
                        SubtitleMethod.Embed
                    } else {
                        SubtitleMethod.Encode
                    },
                ),
            ),
        audioIndex = 1,
        subtitleIndex = subtitleIndex,
        maxBitrate = null,
    )

    @Test
    fun `a transcoded stream carries a file apart and the PGS drawn into it, not another PGS`() {
        val transcoded = stream(PlayMethod.Transcode, subtitleIndex = 3)
        assertTrue(transcoded.carriesSubtitles(null))
        assertTrue(transcoded.carriesSubtitles(2))
        assertTrue(transcoded.carriesSubtitles(3))
        assertFalse(transcoded.carriesSubtitles(4), "a PGS drawn by the server for another stream")
        assertFalse(stream(PlayMethod.Transcode).carriesSubtitles(3), "« incrustés » shown, nothing drawn")
    }

    @Test
    fun `the file played as it is carries its own tracks`() {
        val direct = stream(PlayMethod.DirectPlay)
        assertTrue(direct.carriesSubtitles(3))
        assertTrue(direct.carriesSubtitles(4))
        assertFalse(direct.carriesSubtitles(9))
    }
}
