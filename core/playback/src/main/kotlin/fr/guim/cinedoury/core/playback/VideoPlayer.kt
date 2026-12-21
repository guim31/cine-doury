package fr.guim.cinedoury.core.playback

import androidx.media3.common.Player
import fr.guim.cinedoury.core.model.MarginStatus
import fr.guim.cinedoury.core.model.PlaybackFailure
import fr.guim.cinedoury.core.model.PlaybackStream
import fr.guim.cinedoury.core.model.StreamType
import kotlinx.coroutines.flow.Flow
import kotlin.time.Duration

/**
 * The player of a screen, behind which ExoPlayer stays (`SPEC.md` § 4.11): it reads a
 * [PlaybackStream], plays, jumps, changes tracks within the stream, and says where it is. The
 * screens and their tests only see this.
 */
interface VideoPlayer {
    /** The Media3 player, for the surface of the screen; null in tests. */
    val player: Player?

    /** Failures and the end of the stream. */
    val events: Flow<PlayerEvent>

    /**
     * Reads [stream] from [start], with its audio and subtitle tracks chosen (by stream index; null
     * for none), and plays.
     */
    fun load(
        stream: PlaybackStream,
        start: Duration,
        audioIndex: Int?,
        subtitleIndex: Int?,
    )

    fun play()

    fun pause()

    fun seekTo(position: Duration)

    /**
     * Stops reading the stream, where it stands: no more sound nor image, nothing more asked of the
     * server, the position kept. A [load] starts again.
     */
    fun stop() = pause()

    /** Chooses an audio track within the stream; false when the stream does not carry it. */
    fun selectAudio(index: Int): Boolean

    /** Chooses a subtitle track within the stream (null: none); false when the stream does not carry it. */
    fun selectSubtitles(index: Int?): Boolean

    /** Where playback is, what it reads, and how well (for the information screen). */
    fun snapshot(): PlayerSnapshot

    /**
     * After the audio output went away ([fr.guim.cinedoury.core.model.PlaybackFailure.AudioOutput]):
     * waits until the outputs of the device stay as they are and the amplifier takes again the format it
     * was sent, a few seconds at most (`SPEC.md` § 4.38). Says what it saw, for the log. Still answers
     * once the player is released.
     */
    suspend fun awaitAudioOutput(): String = "no wait"

    fun release()
}

sealed interface PlayerEvent {
    /**
     * The stream the player read when it happened (the very object given to [VideoPlayer.load]); null
     * for « the current one » (tests). What comes from a stream since replaced is dropped (L1, L7).
     */
    val stream: PlaybackStream?

    /**
     * The stream cannot be played: [failure] says what to do next, [detail] goes to « Plus d'infos »,
     * [track] is the stream whose decoding failed (video or audio), when known: the fallback has the
     * server encode that one again rather than copy it (L5).
     */
    data class Failed(
        val failure: PlaybackFailure,
        val detail: String,
        val track: StreamType? = null,
        override val stream: PlaybackStream? = null,
    ) : PlayerEvent

    data class Ended(
        override val stream: PlaybackStream? = null,
    ) : PlayerEvent
}

/** What the player reads now (`FONCTIONNALITES.md` § 5, « Écran d'informations technique »). */
data class PlayerSnapshot(
    val position: Duration = Duration.ZERO,
    val duration: Duration = Duration.ZERO,
    val buffered: Duration = Duration.ZERO,
    val playing: Boolean = false,
    val buffering: Boolean = false,
    val video: VideoOutput? = null,
    val audio: AudioOutput? = null,
    val droppedFrames: Int = 0,
    /** The bandwidth the player measured, in bits per second. */
    val bandwidth: Long? = null,
    /** The margin of the phone (M2, `SPEC.md` § 4.27); null on the TV. */
    val margin: MarginStatus? = null,
    /** What the buffer holds on the Java heap, in bytes (R, `SPEC.md` § 4.29); 0 in tests. */
    val bufferBytes: Long = 0,
    /** The player means to play: not paused by the user, nor stopped (`SPEC.md` § 4.29). */
    val playWhenReady: Boolean = true,
    /** The loads of the stream that succeeded since [VideoPlayer.load] (segments, playlists, file). */
    val loadsCompleted: Int = 0,
    /** The loads that failed since the last one that succeeded: the connection is really lost (N). */
    val failingLoads: Int = 0,
    /** Why the last load failed, for « Plus d'infos »; null while loads succeed. */
    val lastLoadError: String? = null,
    /** The stream carries an audio track the device plays, decoded or sent to the amplifier (`SPEC.md` § 4.38). */
    val audioExpected: Boolean = false,
    /** An audio track of the stream is chosen. */
    val audioSelected: Boolean = false,
    /** The audio buffers the output took since the audio renderer started (each stream starts it again). */
    val audioRendered: Long = 0,
)

/**
 * @param codec the MIME type and codec string (« video/hevc · hvc1.2.4.L153 »).
 * @param range « HDR10 », « HLG », « Dolby Vision », « SDR », as the stream says it.
 */
data class VideoOutput(
    val codec: String,
    val width: Int,
    val height: Int,
    val frameRate: Float?,
    val range: String,
    val decoder: String?,
)

/**
 * @param channels the channels of the track.
 * @param passthrough the audio goes to the amplifier as it is (no decoder, no PCM).
 * @param decodedChannels the channels the decoder hands to the output (PCM), null in passthrough.
 */
data class AudioOutput(
    val codec: String,
    val channels: Int,
    val sampleRate: Int,
    val passthrough: Boolean,
    val decoder: String?,
    val decodedChannels: Int? = null,
)
