package fr.guim.cinedoury.core.playback

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.ParserException
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer
import androidx.media3.exoplayer.upstream.Loader
import fr.guim.cinedoury.core.model.PlaybackFailure
import fr.guim.cinedoury.core.model.StreamType
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What the player makes of an error of ExoPlayer (G, M2): what fails to be read is not the network. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaybackErrorsTest {
    private fun source(
        error: IOException,
        code: Int = PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
    ) = ExoPlaybackException.createForSource(error, code)

    @Test
    fun `fMP4 segments starting before zero are a format error, not a lost connection`() {
        // Seen on a phone: a remux of an H.264 with B-frames, Jellyfin's -copyts, a negative tfdt.
        val error = source(Loader.UnexpectedLoaderException(IllegalStateException("Top bit not zero: -256")))
        assertEquals(PlaybackFailure.Format, PlaybackErrors.failureOf(error))
        assertTrue("Top bit not zero" in PlaybackErrors.detail(error))
    }

    @Test
    fun `a parser that gives up inside a loader is a format error too`() {
        val error =
            source(Loader.UnexpectedLoaderException(ParserException.createForMalformedContainer("bad box", null)))
        assertEquals(PlaybackFailure.Format, PlaybackErrors.failureOf(error))
    }

    @Test
    fun `the network and the server stay what they are`() {
        val lost =
            source(
                HttpDataSource.HttpDataSourceException(
                    IOException("Connection reset"),
                    androidx.media3.datasource.DataSpec(android.net.Uri.parse("http://192.0.2.10:8096/x")),
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                    HttpDataSource.HttpDataSourceException.TYPE_OPEN,
                ),
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            )
        assertEquals(PlaybackFailure.Network, PlaybackErrors.failureOf(lost))
        val server = source(IOException("500"), PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
        assertEquals(PlaybackFailure.Server, PlaybackErrors.failureOf(server))
    }

    private val eac3 =
        Format
            .Builder()
            .setSampleMimeType(MimeTypes.AUDIO_E_AC3)
            .setChannelCount(2)
            .setSampleRate(48_000)
            .build()

    private fun audioRenderer(
        cause: Throwable,
        code: Int,
    ) = ExoPlaybackException.createForRenderer(
        cause,
        "MediaCodecAudioRenderer",
        1,
        eac3,
        C.FORMAT_HANDLED,
        false,
        code,
    )

    /** What the Shield logged (`SPEC.md` § 4.38): the dead passthrough track, then no decoder at once. */
    private fun deadThenNoDecoder() =
        audioRenderer(
            AudioSink.WriteException(DEAD_OBJECT, eac3, true),
            PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
        ).apply { addSuppressed(noDecoder()) }

    private fun noDecoder() =
        audioRenderer(
            MediaCodecRenderer.DecoderInitializationException(
                eac3,
                null,
                false,
                NO_SUITABLE_DECODER,
            ),
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        )

    @Test
    fun `an audio track that dies with the HDMI output is the output, not a file the device cannot play`() {
        val error = deadThenNoDecoder()
        assertEquals(PlaybackFailure.AudioOutput, PlaybackErrors.failureOf(error))
        assertEquals(StreamType.Audio, PlaybackErrors.trackOf(error))
        // The log says all of it: the code, the dead track, and the decoder Media3 then looked for.
        val detail = PlaybackErrors.detail(error)
        assertTrue("ERROR_CODE_AUDIO_TRACK_WRITE_FAILED (5002)" in detail, detail)
        assertTrue("AudioTrack write failed: -6" in detail, detail)
        assertTrue("-49999" in detail, detail)
    }

    @Test
    fun `a decoder failure with a dead audio track behind it is the output too`() {
        val error = noDecoder().apply { addSuppressed(deadThenNoDecoder()) }
        assertEquals(PlaybackFailure.AudioOutput, PlaybackErrors.failureOf(error))
        val init =
            audioRenderer(
                AudioSink.InitializationException("AudioTrack init failed", 0, eac3, false, null),
                PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
            )
        assertEquals(PlaybackFailure.AudioOutput, PlaybackErrors.failureOf(init))
    }

    @Test
    fun `a decoder that is missing stays a failure of the decoder, for the fallback (L5)`() {
        val error = noDecoder()
        assertEquals(PlaybackFailure.Decoder, PlaybackErrors.failureOf(error))
        assertEquals(StreamType.Audio, PlaybackErrors.trackOf(error))
    }

    private companion object {
        /** `AudioTrack.ERROR_DEAD_OBJECT`. */
        const val DEAD_OBJECT = -6

        /** `DecoderInitializationException.NO_SUITABLE_DECODER_ERROR`, private in Media3. */
        const val NO_SUITABLE_DECODER = -49999
    }
}
