package fr.guim.cinedoury.core.playback

import androidx.annotation.OptIn
import androidx.media3.common.MimeTypes
import androidx.media3.common.ParserException
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.audio.AudioSink
import fr.guim.cinedoury.core.model.PlaybackFailure
import fr.guim.cinedoury.core.model.StreamType

/**
 * What an error of ExoPlayer means for the next step ([fr.guim.cinedoury.core.model.PlaybackFallback]).
 *
 * The family of the code is not enough (G, M2): an extractor that refuses what it reads, inside a
 * loader (« Unexpected IllegalStateException: Top bit not zero », the negative `tfdt` of an H.264
 * copied into fMP4 by Jellyfin), comes as code 2000, an input/output error, and was told as « La
 * connexion au serveur est perdue », which « Réessayer » replayed. A [ParserException] or an
 * [IllegalStateException] in the causes is a [PlaybackFailure.Format]: the fallback follows.
 *
 * An error of the audio track (5xxx) is the audio output going away, not a file the device cannot play
 * (`SPEC.md` § 4.38): the Shield unplugs its HDMI audio at each change of the mode of the screen, and a
 * track sent as it is to the amplifier dies (`AudioTrack write failed: -6`, `DEAD_OBJECT`). Media3 then
 * tries again at once, while the output does not yet take the format, and fails to find a decoder
 * (-49999): the error it reports is the 5002, that failure suppressed in it. Either way, a
 * [PlaybackFailure.AudioOutput]: the same stream is played again before any fallback.
 */
@OptIn(UnstableApi::class)
object PlaybackErrors {
    fun failureOf(error: PlaybackException): PlaybackFailure {
        val causes = generateSequence(error.cause) { it.cause }.take(MAX_CAUSES).toList()
        return when {
            error.isAudioOutput() -> PlaybackFailure.AudioOutput
            error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> PlaybackFailure.Server
            error.errorCode in IO_ERRORS && causes.any { it.isParsing() } -> PlaybackFailure.Format
            error.errorCode in IO_ERRORS -> PlaybackFailure.Network
            error.errorCode in PARSING_ERRORS -> PlaybackFailure.Format
            error.errorCode in DECODING_ERRORS -> PlaybackFailure.Decoder
            else -> PlaybackFailure.Unknown
        }
    }

    /**
     * The stream whose decoding failed (L5): the format of the renderer in error (4xxx), the audio for an
     * error of the audio track (5xxx); null when it is not a decoding error, or when it does not say.
     */
    fun trackOf(error: PlaybackException): StreamType? {
        val mime = (error as? ExoPlaybackException)?.rendererFormat?.sampleMimeType
        return when {
            error.isAudioOutput() -> StreamType.Audio
            error.errorCode !in DECODING_ERRORS || mime == null -> null
            MimeTypes.isVideo(mime) -> StreamType.Video
            MimeTypes.isAudio(mime) -> StreamType.Audio
            else -> null
        }
    }

    /**
     * « ERROR_CODE_IO_UNSPECIFIED: Source error ← IllegalStateException: Top bit not zero », for « Plus
     * d'infos » and the log; the errors Media3 suppressed in it after « (also: … »: the decoder that failed
     * while it tried again after an error of the audio track (-49999).
     */
    fun detail(error: PlaybackException): String {
        val causes = generateSequence(error.cause) { it.cause }.take(MAX_CAUSES)
        val main =
            (
                listOf("${error.errorCodeName} (${error.errorCode}): ${error.message}") +
                    causes.map { "${it.javaClass.simpleName}: ${it.message}" }
            ).joinToString(" ← ")
        val suppressed = error.suppressed.take(MAX_CAUSES)
        if (suppressed.isEmpty()) return main
        return main +
            suppressed.joinToString(prefix = " (also: ", postfix = ")") { also ->
                generateSequence(also) { it.cause }
                    .take(MAX_CAUSES)
                    .joinToString(" ← ") { it.oneLine() }
            }
    }

    private fun Throwable.oneLine(): String =
        when (this) {
            is PlaybackException -> "$errorCodeName (${this.errorCode}): $message"
            else -> "${javaClass.simpleName}: $message"
        }

    /**
     * An error of the audio track (5xxx), or one with such an error among its causes and the errors
     * suppressed in it: the audio output went away (`SPEC.md` § 4.38).
     */
    private fun PlaybackException.isAudioOutput(): Boolean {
        if (errorCode in AUDIO_TRACK_ERRORS) return true
        val related =
            (generateSequence(cause) { it.cause }.take(MAX_CAUSES) + suppressed.asSequence()).flatMap { error ->
                generateSequence(error) { it.cause }.take(MAX_CAUSES)
            }
        return related.any { it.isAudioTrackError() }
    }

    private fun Throwable.isAudioTrackError(): Boolean =
        this is AudioSink.WriteException ||
            this is AudioSink.InitializationException ||
            (this is PlaybackException && errorCode in AUDIO_TRACK_ERRORS)

    /** « HttpDataSourceException: … ← SocketTimeoutException: … »: a failed load, for « Plus d'infos » (N). */
    fun causes(error: Throwable): String =
        generateSequence(error) { it.cause }
            .take(MAX_CAUSES)
            .joinToString(" ← ") { "${it.javaClass.simpleName}: ${it.message}" }

    private fun Throwable.isParsing(): Boolean = this is ParserException || this is IllegalStateException

    private const val MAX_CAUSES = 8

    // The families of error codes of Media3: 2xxx input/output, 3xxx parsing, 4xxx decoding, 5xxx audio track.
    private val IO_ERRORS = 2000..2999
    private val PARSING_ERRORS = 3000..3999
    private val DECODING_ERRORS = 4000..4999
    private val AUDIO_TRACK_ERRORS = 5000..5999
}
