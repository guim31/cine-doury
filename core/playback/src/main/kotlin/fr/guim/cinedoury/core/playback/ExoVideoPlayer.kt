package fr.guim.cinedoury.core.playback

import android.content.Context
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioOutputProvider
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.hls.HlsManifest
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import fr.guim.cinedoury.core.model.DeviceCapabilities
import fr.guim.cinedoury.core.model.DynamicRange
import fr.guim.cinedoury.core.model.MarginInputs
import fr.guim.cinedoury.core.model.PassthroughFormat
import fr.guim.cinedoury.core.model.PlayMethod
import fr.guim.cinedoury.core.model.PlaybackFailure
import fr.guim.cinedoury.core.model.PlaybackStream
import fr.guim.cinedoury.core.model.StreamType
import fr.guim.cinedoury.core.model.SubtitleMethod
import fr.guim.cinedoury.core.model.carriesSubtitles
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** A film: the focus of the sound, and the attributes the amplifier is asked about. */
internal val AUDIO_ATTRIBUTES: AudioAttributes =
    AudioAttributes
        .Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
        .build()

/**
 * [VideoPlayer] on Media3 ExoPlayer (`SPEC.md` § 4.11):
 * - every request to the server carries the headers of the source (Jellyfin: `Authorization`), and
 *   only those: not a subtitle file elsewhere, nor a redirection to another protocol (L15);
 * - a lost connection is retried, for about 90 s, while the buffer (up to 90 s) keeps playing;
 * - passthrough to the amplifier only for the formats the user allows ([allowedPassthrough]);
 * - without a Dolby Vision screen, a Dolby Vision decoder is never used: profile 8 plays its HDR10
 *   (or HLG, SDR) base layer on the HEVC decoder;
 * - the screen follows the frame rate of the film when the system can do it seamlessly
 *   (`Surface.setFrameRate`); the change of mode, when needed, is the screen's ([DisplayModes]);
 * - a stream whose video or audio no decoder takes is a failure ([PlaybackFailure.Decoder]), for the
 *   fallback to transcoding, rather than a silent black picture;
 * - the focus of the sound, and headphones that go off pause, on the TV as on the phone; never the HDMI
 *   that a change of the mode of the screen takes away a moment ([NoisyWatch]);
 * - a multichannel track decoded to PCM keeps its channels ([DecoderChannels]), two with [forceStereo];
 * - an audio output that goes away (the HDMI of the Shield at each change of mode) is told as such
 *   ([PlaybackFailure.AudioOutput]), with the outputs that came and went ([AudioOutputWatch]), and the
 *   audio actually handed to the output is in [snapshot], for a picture without sound (`SPEC.md` § 4.38).
 */
@OptIn(UnstableApi::class)
class ExoVideoPlayer(
    context: Context,
    capabilities: DeviceCapabilities,
    allowedPassthrough: Set<PassthroughFormat>,
    matchFrameRate: Boolean,
    audioOffsetMillis: Int = 0,
    allowDolbyVision: Boolean = true,
    forceStereo: Boolean = false,
    buffer: PlayerBuffer = PlayerBuffer.tv(Runtime.getRuntime().maxMemory()),
    dataSources: DataSources = DataSources.Direct,
    private val nomad: Nomad? = null,
    /** The clock of ExoPlayer: a fake one where a test runs it (Robolectric). */
    clock: Clock = Clock.DEFAULT,
    /** What the audio goes through: a test puts an output that fails as the HDMI of the Shield does. */
    wrapAudioSink: (AudioSink) -> AudioSink = { it },
) : VideoPlayer {
    private val main = Handler(Looper.getMainLooper())

    /** The audio outputs that come and go, from the start: the HDMI removed just before an error says why. */
    private val outputs = AudioOutputWatch(context.applicationContext).also { it.start() }
    private val httpFactory =
        DefaultHttpDataSource
            .Factory()
            .setConnectTimeoutMs(CONNECT_TIMEOUT_MS)
            .setReadTimeoutMs(READ_TIMEOUT_MS)
            // A redirection from https to http would carry the token in clear (L15). Jellyfin redirects
            // none of its streams; an address that does is not followed by the API either (a POST).
            .setAllowCrossProtocolRedirects(false)

    /** The headers of the source, for the requests to the server only (L15); read on the threads of the loads. */
    @Volatile private var serverHeaders: Map<String, String> = emptyMap()

    /** The address of the stream: the requests to its origin may carry [serverHeaders]. */
    @Volatile private var streamOrigin: String? = null

    /** The requests of the player, the headers of the source added to those for the server (L15). */
    private val serverSources = ResolvingDataSource.Factory(httpFactory) { spec -> spec.withServerHeaders() }

    /** The address of the server when the stream was asked for: the phone swaps it for the current one. */
    private var streamBase: String? = null

    /** The phone's margin (M2), none on the TV. */
    private val margin: MarginLoader? =
        nomad?.let { options ->
            MarginLoader(
                disk = options.cache,
                upstream =
                    ResolvingDataSource.Factory(httpFactory) { spec ->
                        spec.withCurrentAddress(options).withServerHeaders()
                    },
                network = options.network,
                target = options.margin,
                prefix = "p${nextPlayer.incrementAndGet()}|",
            )
        }

    /** The bytes of the buffer, on the Java heap (R, [PlayerSnapshot.bufferBytes]). */
    private val allocator = buffer.allocator()
    private val loadControl = buffer.loadControl(allocator)

    private val exo: ExoPlayer =
        ExoPlayer
            .Builder(
                context,
                Renderers(
                    context,
                    capabilities,
                    allowedPassthrough,
                    audioOffsetMillis,
                    allowDolbyVision,
                    forceStereo,
                    wrapAudioSink,
                ),
            ).setMediaSourceFactory(
                DefaultMediaSourceFactory(
                    margin?.dataSources ?: dataSources.wrap(serverSources),
                ).setLoadErrorHandlingPolicy(
                    if (nomad != null) NomadRetries() else DefaultLoadErrorHandlingPolicy(LOAD_RETRIES),
                ),
            ).setLoadControl(loadControl)
            .setClock(clock)
            .setSeekBackIncrementMs(SEEK_INCREMENT_MS)
            .setSeekForwardIncrementMs(SEEK_INCREMENT_MS)
            .build()
            .apply {
                setVideoChangeFrameRateStrategy(
                    if (matchFrameRate) {
                        C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS
                    } else {
                        C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
                    },
                )
                // A call or another sound pauses, then resumes (M2). Headphones that go pause, by [noisy]
                // rather than by Media3, which paused on the HDMI of each change of mode too (`SPEC.md` § 4.38).
                setAudioAttributes(AUDIO_ATTRIBUTES, true)
                setHandleAudioBecomingNoisy(false)
            }

    /**
     * Headphones unplugged pause (M2), the TV too (improvement 2): Bluetooth headphones that go off pause
     * the film rather than send its sound to the amplifier of the living room. The HDMI does not.
     */
    private val noisy =
        NoisyWatch(context, outputs, playing = { exo.playWhenReady }, pause = { exo.pause() }).also { it.start() }

    /** Which stream the margin follows: one more at each [load]. */
    private var streamId = 0

    /** The film has played since the last [load]: the margin may start. */
    private var started = false
    private var segments: MarginLoader.Source? = null
    private val follow =
        object : Runnable {
            override fun run() {
                followMargin()
                main.postDelayed(this, MARGIN_LOOK_MS)
            }
        }

    override val player: Player get() = exo

    private val eventFlow =
        MutableSharedFlow<PlayerEvent>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val events: Flow<PlayerEvent> = eventFlow

    private var stream: PlaybackStream? = null
    private var pendingAudio: Int? = null
    private var pendingSubtitles: Int? = null
    private var tracksApplied = false

    /** A missing decoder was told for this stream: once per [load], not at each change of tracks (L7). */
    private var decoderReported = false
    private var videoDecoder: String? = null
    private var audioDecoder: String? = null
    private var passthrough = false

    /** The channels the decoder hands to the output, PCM only. */
    private var decodedChannels: Int? = null

    /** The audio format the renderer reads (the track of the file, or of the segments). */
    private var audioInput: Format? = null

    /** The format sent as it is to an amplifier whose output went away; null for PCM, or before any loss. */
    private var lostPassthrough: Format? = null

    /** The format the amplifier took as it is during this stream; null while none was (`SPEC.md` § 4.38). */
    private var amplifierTook: Format? = null

    /**
     * The stream got ready once: its tracks were judged then ([checkDecoders]). A change of tracks later,
     * while the amplifier's output comes and goes, is not a missing decoder (`SPEC.md` § 4.38).
     */
    private var ready = false

    /** The audio track of this stream was written to the log: once per [load], not at each jump. */
    private var audioLogged = false
    private var dropped = 0
    private var bandwidth: Long? = null

    /** The loads of this stream that succeeded, and those that failed since (N, `SPEC.md` § 4.29). */
    private var loadsCompleted = 0
    private var failingLoads = 0
    private var lastLoadError: String? = null

    init {
        exo.addListener(
            object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    val track = PlaybackErrors.trackOf(error)
                    val detail = PlaybackErrors.detail(error)
                    // No decoder for a format the amplifier took during this stream: the output stopped
                    // taking it (Media3 may report the decoder alone, -49999, its 5002 already forgotten).
                    val failure =
                        error.toFailure().let {
                            if (it == PlaybackFailure.Decoder && track == StreamType.Audio && amplifierTook != null) {
                                PlaybackFailure.AudioOutput
                            } else {
                                it
                            }
                        }
                    if (failure == PlaybackFailure.AudioOutput) {
                        val format = amplifierTook ?: (error as? ExoPlaybackException)?.rendererFormat ?: audioInput
                        lostPassthrough = format?.takeIf { passthrough || amplifierTook != null }
                    }
                    if (track == StreamType.Audio) {
                        AudioLog.line(
                            "error: $failure · $detail · ${stream?.describe()} · " +
                                (if (passthrough) "passthrough ${audioInput?.sampleMimeType}" else "decoded") +
                                " · ${outputs.recent()}",
                        )
                    }
                    eventFlow.tryEmit(PlayerEvent.Failed(failure, detail, track = track, stream = stream))
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY) ready = true
                    if (playbackState == Player.STATE_ENDED) eventFlow.tryEmit(PlayerEvent.Ended(stream))
                }

                override fun onTracksChanged(tracks: Tracks) {
                    if (tracks.groups.isEmpty()) return
                    checkDecoders(tracks)
                    if (!tracksApplied) {
                        tracksApplied = true
                        applyAudio(pendingAudio)
                        applySubtitles(pendingSubtitles)
                    }
                }
            },
        )
        exo.addAnalyticsListener(
            object : AnalyticsListener {
                override fun onVideoDecoderInitialized(
                    eventTime: AnalyticsListener.EventTime,
                    decoderName: String,
                    initializedTimestampMs: Long,
                    initializationDurationMs: Long,
                ) {
                    videoDecoder = decoderName
                }

                override fun onAudioDecoderInitialized(
                    eventTime: AnalyticsListener.EventTime,
                    decoderName: String,
                    initializedTimestampMs: Long,
                    initializationDurationMs: Long,
                ) {
                    audioDecoder = decoderName
                }

                override fun onAudioTrackInitialized(
                    eventTime: AnalyticsListener.EventTime,
                    audioTrackConfig: AudioSink.AudioTrackConfig,
                ) {
                    passthrough = audioTrackConfig.encoding !in PCM_ENCODINGS
                    if (passthrough) {
                        audioDecoder = null
                        amplifierTook = audioInput
                    }
                    decodedChannels =
                        if (passthrough) null else DecoderChannels.count(audioTrackConfig.channelConfig)
                    if (!audioLogged) {
                        audioLogged = true
                        val output =
                            if (passthrough) {
                                "passthrough ${audioInput?.sampleMimeType}"
                            } else {
                                "PCM $decodedChannels ch from ${audioInput?.sampleMimeType}, decoder $audioDecoder"
                            }
                        AudioLog.line("track: $output · ${stream?.describe()}")
                    }
                }

                override fun onAudioInputFormatChanged(
                    eventTime: AnalyticsListener.EventTime,
                    format: Format,
                    decoderReuseEvaluation: DecoderReuseEvaluation?,
                ) {
                    audioInput = format
                }

                override fun onDroppedVideoFrames(
                    eventTime: AnalyticsListener.EventTime,
                    droppedFrames: Int,
                    elapsedMs: Long,
                ) {
                    dropped += droppedFrames
                }

                override fun onBandwidthEstimate(
                    eventTime: AnalyticsListener.EventTime,
                    totalLoadTimeMs: Int,
                    totalBytesLoaded: Long,
                    bitrateEstimate: Long,
                ) {
                    bandwidth = bitrateEstimate
                }

                override fun onLoadCompleted(
                    eventTime: AnalyticsListener.EventTime,
                    loadEventInfo: LoadEventInfo,
                    mediaLoadData: MediaLoadData,
                ) {
                    loadsCompleted++
                    failingLoads = 0
                    lastLoadError = null
                }

                override fun onLoadError(
                    eventTime: AnalyticsListener.EventTime,
                    loadEventInfo: LoadEventInfo,
                    mediaLoadData: MediaLoadData,
                    error: IOException,
                    wasCanceled: Boolean,
                ) {
                    failingLoads++
                    lastLoadError = PlaybackErrors.causes(error)
                }
            },
        )
    }

    override fun load(
        stream: PlaybackStream,
        start: Duration,
        audioIndex: Int?,
        subtitleIndex: Int?,
    ) {
        this.stream = stream
        pendingAudio = audioIndex
        pendingSubtitles = subtitleIndex
        tracksApplied = false
        decoderReported = false
        videoDecoder = null
        audioDecoder = null
        passthrough = false
        audioInput = null
        audioLogged = false
        amplifierTook = null
        ready = false
        loadsCompleted = 0
        failingLoads = 0
        lastLoadError = null
        serverHeaders = stream.headers
        streamOrigin = stream.url
        streamId++
        started = false
        segments = null
        streamBase = nomad?.address()?.trimEnd('/')?.takeIf { stream.url.startsWith(it) }
        if (margin != null) {
            if (streamId > 1) margin.newStream()
            main.removeCallbacks(follow)
            main.post(follow)
        }
        val item =
            MediaItem
                .Builder()
                .setUri(stream.url)
                .setMimeType(if (stream.isHls) MimeTypes.APPLICATION_M3U8 else null)
                .setSubtitleConfigurations(externalSubtitles(stream))
                .build()
        // A transcoded stream (HLS) covers the whole film too: the player starts where it was asked.
        exo.setMediaItem(item, start.inWholeMilliseconds)
        exo.trackSelectionParameters =
            exo.trackSelectionParameters
                .buildUpon()
                .clearOverrides()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, subtitleIndex == null)
                .build()
        exo.prepare()
        exo.playWhenReady = true
    }

    private fun externalSubtitles(stream: PlaybackStream): List<MediaItem.SubtitleConfiguration> =
        stream.subtitles
            .filter { it.method == SubtitleMethod.External && it.url != null }
            .map { delivery ->
                val track = stream.source.streams.firstOrNull { it.index == delivery.index }
                MediaItem.SubtitleConfiguration
                    .Builder(Uri.parse(checkNotNull(delivery.url)))
                    .setId(externalId(delivery.index))
                    .setMimeType(subtitleMime(delivery.codec ?: track?.codec))
                    .setLanguage(track?.language)
                    .setLabel(track?.title)
                    .setSelectionFlags(if (track?.isForced == true) C.SELECTION_FLAG_FORCED else 0)
                    .build()
            }

    override fun play() = exo.play()

    override fun pause() = exo.pause()

    /** The error screen is shown: Media3 lets go of the stream, and the margin fetches nothing more. */
    override fun stop() {
        stream = null
        margin?.newStream()
        exo.stop()
    }

    override fun seekTo(position: Duration) = exo.seekTo(position.inWholeMilliseconds.coerceAtLeast(0))

    override fun selectAudio(index: Int): Boolean {
        if (!tracksApplied) {
            pendingAudio = index
            return stream?.let { it.method == PlayMethod.DirectPlay } ?: false
        }
        return applyAudio(index)
    }

    override fun selectSubtitles(index: Int?): Boolean {
        if (!tracksApplied) {
            // Before the tracks are known, only what this stream will carry for sure (L8): a file served
            // apart, a track of the file played as it is, the subtitles drawn into this very stream.
            if (stream?.carriesSubtitles(index) != true) return false
            pendingSubtitles = index
            return true
        }
        return applySubtitles(index)
    }

    /** The audio track of the file (direct play): the nth audio stream is the nth audio group. */
    private fun applyAudio(index: Int?): Boolean {
        val current = stream ?: return false
        if (index == null ||
            current.method != PlayMethod.DirectPlay
        ) {
            return index == null || index == current.audioIndex
        }
        val order =
            current.source.streams
                .filter { it.type == StreamType.Audio && !it.isExternal }
                .indexOfFirst { it.index == index }
        // A track the device cannot play (no decoder, nor the amplifier for it) is not chosen here: the
        // server is asked for a stream it can play (L11), rather than a failure of the decoder.
        val group =
            exo.currentTracks.groups
                .filter { it.type == C.TRACK_TYPE_AUDIO }
                .getOrNull(order)
                ?.takeIf { DecoderCheck.plays(it) }
        group?.let {
            exo.trackSelectionParameters =
                exo.trackSelectionParameters
                    .buildUpon()
                    .setOverrideForType(TrackSelectionOverride(it.mediaTrackGroup, 0))
                    .build()
        }
        return group != null
    }

    /**
     * The subtitles: an external file is found by its id; a track of the file (direct play) is the
     * nth subtitle group of the file. Subtitles drawn by the server are not the player's.
     */
    private fun applySubtitles(index: Int?): Boolean {
        val current = stream ?: return false
        val builder = exo.trackSelectionParameters.buildUpon()
        if (index == null) {
            exo.trackSelectionParameters = builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
            return true
        }
        val method = current.delivery(index)?.method
        // Drawn into the picture by the server: nothing to show here, unless it is this stream's.
        val group = if (method == SubtitleMethod.Encode) null else subtitleGroup(current, index, method)
        group?.let {
            exo.trackSelectionParameters =
                builder
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .setOverrideForType(TrackSelectionOverride(it.mediaTrackGroup, 0))
                    .build()
        }
        return group != null || (method == SubtitleMethod.Encode && current.subtitleIndex == index)
    }

    private fun subtitleGroup(
        current: PlaybackStream,
        index: Int,
        method: SubtitleMethod?,
    ): Tracks.Group? {
        val text = exo.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        return when {
            method == SubtitleMethod.External -> {
                text.firstOrNull { group ->
                    group
                        .getTrackFormat(0)
                        .id
                        .orEmpty()
                        .endsWith(externalId(index))
                }
            }

            method == SubtitleMethod.Embed && current.method == PlayMethod.DirectPlay -> {
                val order =
                    current.source.streams
                        .filter { it.type == StreamType.Subtitle && !it.isExternal }
                        .indexOfFirst { it.index == index }
                text
                    .filterNot {
                        it
                            .getTrackFormat(0)
                            .id
                            .orEmpty()
                            .contains(EXTERNAL)
                    }.getOrNull(order)
            }

            else -> {
                null
            }
        }
    }

    /**
     * No decoder for the video (or for every audio track): the server must transcode ([DecoderCheck]).
     * Judged before the stream gets ready: later, while the amplifier's output comes and goes, a change of
     * tracks is not a missing decoder. An audio format the amplifier took during this stream and no longer
     * takes is its output that went away ([PlaybackFailure.AudioOutput], `SPEC.md` § 4.38): Media3 may have
     * left the track out without an error, and the picture would go on without sound.
     */
    private fun checkDecoders(tracks: Tracks) {
        if (decoderReported) return
        val missing = DecoderCheck.missing(tracks) ?: return
        val took = amplifierTook
        val failure =
            when {
                took != null && missing.track == StreamType.Audio -> PlaybackFailure.AudioOutput
                ready || took != null -> return
                else -> PlaybackFailure.Decoder
            }
        decoderReported = true
        val detail =
            if (failure == PlaybackFailure.AudioOutput) {
                lostPassthrough = took
                "The amplifier no longer takes ${took?.sampleMimeType}: $missing"
            } else {
                "No decoder for $missing"
            }
        if (missing.track == StreamType.Audio) {
            AudioLog.line("error: $failure · $detail · ${stream?.describe()} · ${outputs.recent()}")
        }
        // Told with the stream it is about: posted, it may arrive after another load (L7).
        val current = stream
        main.post {
            eventFlow.tryEmit(PlayerEvent.Failed(failure, detail, missing.track, current))
        }
    }

    override suspend fun awaitAudioOutput(): String = outputs.settle(lostPassthrough, AUDIO_ATTRIBUTES)

    override fun snapshot(): PlayerSnapshot {
        val video = exo.videoFormat
        val audio = exo.audioFormat
        val audioGroups = exo.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        return PlayerSnapshot(
            position = exo.currentPosition.coerceAtLeast(0).milliseconds,
            duration =
                exo.duration
                    .takeIf { it != C.TIME_UNSET }
                    ?.coerceAtLeast(0)
                    ?.milliseconds ?: Duration.ZERO,
            buffered = exo.totalBufferedDuration.milliseconds,
            playing = exo.isPlaying,
            buffering = exo.playbackState == Player.STATE_BUFFERING,
            video = video?.let { videoOutput(it) },
            audio = audio?.let { audioOutput(it) },
            droppedFrames = dropped,
            bandwidth = bandwidth,
            playWhenReady = exo.playWhenReady,
            // In use, and kept for later: both are on the heap.
            bufferBytes = allocator.totalBytesAllocated.toLong() + allocator.unusedBytesAllocated.toLong(),
            loadsCompleted = loadsCompleted,
            failingLoads = failingLoads,
            lastLoadError = lastLoadError,
            // The amplifier took the audio of this stream: it is expected, even once the output no longer takes it.
            audioExpected = audioGroups.any { DecoderCheck.plays(it) } || amplifierTook != null,
            audioSelected = audioGroups.any { it.isSelected },
            audioRendered =
                exo.audioDecoderCounters
                    ?.also { it.ensureUpdated() }
                    ?.renderedOutputBufferCount
                    ?.toLong() ?: 0,
            margin =
                margin?.status(
                    exo.currentPosition.coerceAtLeast(0).milliseconds,
                    exo.bufferedPosition.milliseconds,
                ),
        )
    }

    /** Tells the margin what the player plays and where (M2): the segments of the playlist, or the file. */
    private fun followMargin() {
        val loader = margin ?: return
        val current = stream ?: return
        if (exo.isPlaying) started = true
        val duration = exo.duration.takeIf { it != C.TIME_UNSET && it > 0 }?.milliseconds
        val source =
            if (current.isHls) {
                segments ?: (exo.currentManifest as? HlsManifest)?.mediaPlaylist?.let { playlist ->
                    MarginLoader.segments(streamId, playlist).also { segments = it }
                }
            } else {
                val size = current.source.sizeBytes
                if (duration != null && MarginLoader.hasLength(size)) {
                    segments ?: MarginLoader.file(streamId, Uri.parse(current.url), checkNotNull(size), duration).also {
                        segments = it
                    }
                } else {
                    null
                }
            }
        loader.update(
            source,
            MarginInputs(
                position = exo.currentPosition.coerceAtLeast(0).milliseconds,
                memoryEnd = exo.bufferedPosition.milliseconds,
                playerLoading = exo.isLoading,
                started = started,
            ),
        )
    }

    /** The headers of the source, on a request to the server (where the stream comes from, or its address now). */
    private fun DataSpec.withServerHeaders(): DataSpec {
        val headers = ServerHeaders.of(uri, serverHeaders, listOf(streamOrigin, nomad?.address()))
        return if (headers.isEmpty()) this else withAdditionalHeaders(headers)
    }

    /** The current address of the server in place of the one the stream was asked through. */
    @Suppress("ReturnCount") // Each case where the address stays.
    private fun DataSpec.withCurrentAddress(options: Nomad): DataSpec {
        val from = streamBase ?: return this
        val to = options.address()?.trimEnd('/') ?: return this
        val address = uri.toString()
        if (from == to || !address.startsWith(from)) return this
        return withUri(Uri.parse(to + address.removePrefix(from)))
    }

    private fun videoOutput(format: Format) =
        VideoOutput(
            codec = listOfNotNull(format.sampleMimeType, format.codecs).joinToString(" · "),
            width = format.width,
            height = format.height,
            frameRate = format.frameRate.takeIf { it > 0f },
            range =
                when {
                    format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION -> "Dolby Vision"
                    format.colorInfo?.colorTransfer == C.COLOR_TRANSFER_ST2084 -> "HDR10"
                    format.colorInfo?.colorTransfer == C.COLOR_TRANSFER_HLG -> "HLG"
                    else -> "SDR"
                },
            decoder = videoDecoder,
        )

    private fun audioOutput(format: Format) =
        AudioOutput(
            codec = listOfNotNull(format.sampleMimeType, format.codecs).joinToString(" · "),
            channels = format.channelCount,
            sampleRate = format.sampleRate,
            passthrough = passthrough,
            decoder = audioDecoder,
            decodedChannels = decodedChannels,
        )

    override fun release() {
        noisy.stop()
        outputs.stop()
        main.removeCallbacksAndMessages(null)
        margin?.release()
        exo.release()
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 8_000
        const val READ_TIMEOUT_MS = 15_000
        const val SEEK_INCREMENT_MS = 10_000L

        /** How often the margin learns where the player is (M2). */
        const val MARGIN_LOOK_MS = 500L
        val nextPlayer = AtomicInteger()

        /** Network errors are retried patiently (about 90 s): the buffer keeps playing meanwhile. */
        const val LOAD_RETRIES = 20
        const val EXTERNAL = "external-"

        val PCM_ENCODINGS =
            setOf(
                C.ENCODING_PCM_16BIT,
                C.ENCODING_PCM_8BIT,
                C.ENCODING_PCM_24BIT,
                C.ENCODING_PCM_32BIT,
                C.ENCODING_PCM_FLOAT,
                C.ENCODING_INVALID,
            )

        fun externalId(index: Int) = "$EXTERNAL$index"

        fun subtitleMime(codec: String?): String =
            when (codec?.lowercase()) {
                "ass", "ssa" -> MimeTypes.TEXT_SSA
                "vtt", "webvtt" -> MimeTypes.TEXT_VTT
                "ttml" -> MimeTypes.APPLICATION_TTML
                else -> MimeTypes.APPLICATION_SUBRIP
            }

        fun PlaybackException.toFailure(): PlaybackFailure = PlaybackErrors.failureOf(this)

        /** « DirectPlay mkv », « Transcode ts », for the log. */
        fun PlaybackStream.describe(): String = "$method ${container.orEmpty()}".trim()
    }

    /**
     * The renderers of the device: decoder fallback, the passthrough allowed, no Dolby Vision decoder
     * without the screen for it.
     */
    @Suppress("LongParameterList") // The settings of the player, and the output a test puts in.
    private class Renderers(
        context: Context,
        private val capabilities: DeviceCapabilities,
        private val allowed: Set<PassthroughFormat>,
        private val audioOffsetMillis: Int,
        allowDolbyVision: Boolean,
        private val forceStereo: Boolean,
        private val wrapAudioSink: (AudioSink) -> AudioSink,
    ) : DefaultRenderersFactory(context) {
        init {
            setEnableDecoderFallback(true)
            // « Dolby Vision autorisé » off (`SPEC.md` § 4.17): never the Dolby Vision decoder either.
            val dolbyVision = allowDolbyVision && DynamicRange.DolbyVision in capabilities.display.hdr
            setMediaCodecSelector { mimeType, secure, tunneling ->
                if (mimeType == MimeTypes.VIDEO_DOLBY_VISION && !dolbyVision) {
                    emptyList()
                } else {
                    MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, secure, tunneling)
                }
            }
        }

        override fun buildAudioRenderers(
            context: Context,
            extensionRendererMode: Int,
            mediaCodecSelector: MediaCodecSelector,
            enableDecoderFallback: Boolean,
            audioSink: AudioSink,
            eventHandler: Handler,
            eventListener: AudioRendererEventListener,
            out: ArrayList<Renderer>,
        ) {
            val built = ArrayList<Renderer>()
            super.buildAudioRenderers(
                context,
                extensionRendererMode,
                mediaCodecSelector,
                enableDecoderFallback,
                audioSink,
                eventHandler,
                eventListener,
                built,
            )
            // The renderer of Media3, but for the channels the decoder may give ([DecoderChannels]).
            out +=
                built.map { renderer ->
                    if (renderer is MediaCodecAudioRenderer) {
                        object : MediaCodecAudioRenderer(
                            context,
                            codecAdapterFactory,
                            mediaCodecSelector,
                            enableDecoderFallback,
                            eventHandler,
                            eventListener,
                            audioSink,
                        ) {
                            override fun getMediaFormat(
                                format: Format,
                                codecMimeType: String,
                                codecMaxInputSize: Int,
                                codecOperatingRate: Float,
                            ): MediaFormat =
                                super
                                    .getMediaFormat(format, codecMimeType, codecMaxInputSize, codecOperatingRate)
                                    .also { DecoderChannels.apply(it, Build.VERSION.SDK_INT, forceStereo) }
                        }
                    } else {
                        renderer
                    }
                }
        }

        override fun buildAudioSink(
            context: Context,
            enableFloatOutput: Boolean,
            enableAudioOutputPlaybackParams: Boolean,
        ): AudioSink {
            val blocked = PASSTHROUGH_MIMES.filterKeys { it !in allowed }.values.toSet()
            val output =
                object : ForwardingAudioOutputProvider(AudioTrackAudioOutputProvider.Builder(context).build()) {
                    override fun getFormatSupport(
                        formatConfig: AudioOutputProvider.FormatConfig,
                    ): AudioOutputProvider.FormatSupport =
                        if (formatConfig.format.sampleMimeType?.let { it in blocked } == true) {
                            AudioOutputProvider.FormatSupport.UNSUPPORTED
                        } else {
                            super.getFormatSupport(formatConfig)
                        }
                }
            val sink =
                DefaultAudioSink
                    .Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams)
                    .setAudioOutputProvider(output)
                    .build()
                    .let(wrapAudioSink)
            if (audioOffsetMillis == 0) return sink
            // « Décalage audio »: the picture follows the clock of the sound; a clock ahead of the
            // sound heard shows each picture sooner, so the sound comes later than the picture.
            return object : ForwardingAudioSink(sink) {
                override fun getCurrentPositionUs(sourceEnded: Boolean): Long =
                    AudioOffset.clock(super.getCurrentPositionUs(sourceEnded), audioOffsetMillis)
            }
        }

        private companion object {
            val PASSTHROUGH_MIMES =
                mapOf(
                    PassthroughFormat.Ac3 to MimeTypes.AUDIO_AC3,
                    PassthroughFormat.Eac3 to MimeTypes.AUDIO_E_AC3,
                    PassthroughFormat.Eac3Atmos to MimeTypes.AUDIO_E_AC3_JOC,
                    PassthroughFormat.Dts to MimeTypes.AUDIO_DTS,
                    PassthroughFormat.DtsHd to MimeTypes.AUDIO_DTS_HD,
                    PassthroughFormat.TrueHd to MimeTypes.AUDIO_TRUEHD,
                )
        }
    }
}
