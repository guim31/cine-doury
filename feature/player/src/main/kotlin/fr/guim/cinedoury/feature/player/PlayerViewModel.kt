package fr.guim.cinedoury.feature.player

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.Player
import fr.guim.cinedoury.core.data.ActiveSession
import fr.guim.cinedoury.core.data.ConnectionMode
import fr.guim.cinedoury.core.data.SessionManager
import fr.guim.cinedoury.core.data.UserDataUpdates
import fr.guim.cinedoury.core.data.home.HomeRepository
import fr.guim.cinedoury.core.data.home.ProfileKey
import fr.guim.cinedoury.core.data.playback.PendingStops
import fr.guim.cinedoury.core.data.tracks.SeriesTracksRepository
import fr.guim.cinedoury.core.model.DeviceCapabilities
import fr.guim.cinedoury.core.model.DirectPlayMode
import fr.guim.cinedoury.core.model.FallbackAction
import fr.guim.cinedoury.core.model.ItemId
import fr.guim.cinedoury.core.model.ItemKind
import fr.guim.cinedoury.core.model.MediaItem
import fr.guim.cinedoury.core.model.MediaSegment
import fr.guim.cinedoury.core.model.MediaSource
import fr.guim.cinedoury.core.model.NetworkKind
import fr.guim.cinedoury.core.model.PlayMethod
import fr.guim.cinedoury.core.model.PlaybackFailure
import fr.guim.cinedoury.core.model.PlaybackFallback
import fr.guim.cinedoury.core.model.PlaybackInfoRequest
import fr.guim.cinedoury.core.model.PlaybackProfile
import fr.guim.cinedoury.core.model.PlaybackProfiles
import fr.guim.cinedoury.core.model.PlaybackReport
import fr.guim.cinedoury.core.model.PlaybackRequest
import fr.guim.cinedoury.core.model.PlaybackRules
import fr.guim.cinedoury.core.model.PlaybackStream
import fr.guim.cinedoury.core.model.PlaybackWatch
import fr.guim.cinedoury.core.model.PlayerSettings
import fr.guim.cinedoury.core.model.QualityGovernor
import fr.guim.cinedoury.core.model.SegmentAction
import fr.guim.cinedoury.core.model.SeriesTracks
import fr.guim.cinedoury.core.model.SilenceWatch
import fr.guim.cinedoury.core.model.StillWatching
import fr.guim.cinedoury.core.model.StreamType
import fr.guim.cinedoury.core.model.TrackPreselection
import fr.guim.cinedoury.core.model.TrackSelection
import fr.guim.cinedoury.core.model.TrackTraits
import fr.guim.cinedoury.core.model.UserData
import fr.guim.cinedoury.core.playback.AudioLog
import fr.guim.cinedoury.core.playback.NetworkMonitor
import fr.guim.cinedoury.core.playback.PlaybackReporter
import fr.guim.cinedoury.core.playback.PlayerEvent
import fr.guim.cinedoury.core.playback.PlayerSettingsStore
import fr.guim.cinedoury.core.playback.PlayerSnapshot
import fr.guim.cinedoury.core.playback.VideoPlayer
import fr.guim.cinedoury.core.playback.VideoPlayerFactory
import fr.guim.cinedoury.core.source.FailureLog
import fr.guim.cinedoury.core.source.GestureLog
import fr.guim.cinedoury.core.source.LibrarySource
import fr.guim.cinedoury.core.source.PlaybackLog
import fr.guim.cinedoury.core.source.SourceException
import fr.guim.cinedoury.core.ui.Events
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The player (`SPEC.md` § 4.11): asks the server how to play the item with the profile of the
 * device, plays it, reports to the server, falls back to transcoding when the device cannot read
 * the file, skips the segments, chains the episodes, and on leaving puts the position and « vu »
 * in the cache of the home and of the details screens.
 *
 * @param reportScope outlives the screen: the last report leaves after it.
 * @param network the network of a phone (M2, `SPEC.md` § 4.27): its default quality follows it (Wi-Fi or
 * mobile), and the quality goes down and back up with the margin ([QualityGovernor]); null on the TV.
 * @param tracks the tracks chosen for each series (W, `SPEC.md` § 4.32): an episode starts with them,
 * and a choice made here becomes that of the series.
 * @param backgroundRelease how long a player stays paused with its screen stopped before it is released
 * (improvement 1, `SPEC.md` § 4.33): the TV lets go of its buffer and decoders, the server of the session;
 * it starts again where it stood when the screen comes back. Null: never (the phone keeps its margin).
 * @param pendingStops the last reports that did not reach the server (L3, `SPEC.md` § 4.33): kept on the
 * device, sent again when a report arrives, and the position a playback resumes from meanwhile.
 *
 * No sound without a screen (Y, `SPEC.md` § 4.32): the player is made and plays only once the screen
 * says it is started ([onScreenStarted]); it pauses when the screen stops, and is released when the
 * player closes or the screen goes, even in the middle of a load. One player at a time ([LivePlayers]).
 */
@Suppress("TooManyFunctions", "LargeClass", "LongParameterList") // A gesture each; the services it joins.
class PlayerViewModel(
    request: PlaybackRequest,
    private val sessions: SessionManager,
    private val settingsStore: PlayerSettingsStore,
    private val readCapabilities: () -> DeviceCapabilities,
    private val players: VideoPlayerFactory,
    private val home: HomeRepository,
    private val updates: UserDataUpdates,
    private val reportScope: CoroutineScope,
    private val clock: Clock = Clock.systemUTC(),
    private val network: NetworkMonitor? = null,
    private val tracks: SeriesTracksRepository? = null,
    private val pendingStops: PendingStops? = null,
    private val backgroundRelease: Duration? = null,
) : ViewModel(),
    PlayerActions {
    private val active: ActiveSession? = sessions.active.value
    private val source: LibrarySource? = active?.library
    private val local = MutableStateFlow(PlayerState(request.item, trailer = request.trailer))
    val state: StateFlow<PlayerState> = local.asStateFlow()

    private val surfacePlayer = MutableStateFlow<Player?>(null)

    /** The Media3 player, for the surface of the screen, once made. */
    val surface: StateFlow<Player?> = surfacePlayer.asStateFlow()

    /** The player is done: back to the screen it came from. */
    val closed = Events<Unit>()

    /** The server rejected the token: the profile is signed out. */
    val sessionEnded = Events<Unit>()

    private var request = request
    private var player: VideoPlayer? = null

    /**
     * One more at each start, reload, change of episode, error and close (L1, L7, L9): an answer of the
     * server asked for an older one is dropped, and so is what the player says of a stream since replaced.
     */
    private var generation = 0

    /** The generation whose stream is being asked for: the player's events wait for it (L7); null when none. */
    private var asking: Int? = null

    /** What the stream asked for carries: a second change asked meanwhile keeps the first one's (L9). */
    private data class Choice(
        val audioIndex: Int?,
        val subtitleIndex: Int?,
        val maxBitrate: Int?,
    )

    /** The tracks and quality of the stream being asked for; null when none is. */
    private var choice: Choice? = null

    /** The tracks and quality wanted now: those being asked for, else those played. */
    private fun wanted(): Choice =
        choice ?: local.value.let { Choice(it.audioIndex, it.subtitleIndex, it.maxBitrate) }

    /** What collects the events of [player], cancelled with it (L13). */
    private var watching: Job? = null

    /** The number [LivePlayers] gave [player], for its line in the log. */
    private var playerNumber = 0

    /** The screen is at least started: the player may be made, and play (Y). */
    private var screenStarted = false

    /** What waits for the screen to start: the player made and the stream played (Y). */
    private var pending: (() -> Unit)? = null

    /** Another player was made while this one was alive (Y): this one starts again when its screen comes back. */
    private var evicted = false
    private var reporter: PlaybackReporter? = null
    private var profile: PlaybackProfile? = null

    /** The stream comes in MPEG-TS segments, not fMP4 (G, M2: [PlaybackFallback.wantsTs]). */
    private var tsSegments = false

    /** The profile sent to the server: in MPEG-TS segments once they are needed. */
    private val streamProfile: PlaybackProfile?
        get() = profile?.let { if (tsSegments) PlaybackFallback.tsProfile(it) else it }
    private var stillWatching = StillWatching()
    private var ticker: Job? = null
    private var fellBack = false

    /** The streams the decoder failed on: the server encodes them again, from the fallback on (L5). */
    private var encoded = emptySet<StreamType>()
    private var lastSkipped: Int? = null
    private var nextDismissed = false
    private var countdown = Duration.ZERO

    /** The lost connection (N) and the playback that no longer moves (Q), `SPEC.md` § 4.29. */
    private val watch = PlaybackWatch()

    /** A picture that moves without sound (`SPEC.md` § 4.38). */
    private val silence = SilenceWatch()

    /** How many times the stream was played again on a new player after its audio output went away. */
    private var replays = 0

    /** When the last of [replays] was ([elapsed]): a loss long after it has its own replays again. */
    private var replayedAt = Duration.ZERO
    private var infoVisible = false
    private var finished = false

    /** The quality was chosen in the panel: nothing changes it any more (M2). */
    private var qualityChosen = false
    private var governor: QualityGovernor? = null
    private var networkKind: NetworkKind? = network?.state?.value?.kind
    private var sampledAt = Duration.ZERO
    private var noticeUntil = Duration.ZERO
    private var elapsed = Duration.ZERO

    init {
        viewModelScope.launch { start(request) }
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod") // The steps of a start, the phone's quality among them.
    private suspend fun start(
        request: PlaybackRequest,
        at: Duration? = null,
    ) {
        val source = source ?: return
        val asked = ++generation
        asking = asked
        choice = null
        guarded(asked) {
            val settings = settingsStore.current()
            val capabilities = readCapabilities()
            val remote = remote
            networkKind = network?.state?.value?.kind
            val profile = profileFor(settings, capabilities)
            this.profile = profile
            stillWatching = StillWatching(settings.stillWatchingAfter).also { it.restoreFrom(stillWatching) }
            val item = if (request.trailer) request.item else source.item(request.item.id)
            val selection = selection(source, request, item)
            // Another episode, a retry or « Retour » meanwhile: this start is no longer wanted (L1).
            if (asked != generation) return@guarded
            // The position of the device while its last report waits (L3): the server's is older. Not when
            // the start of an item the server says begun was asked (« Lire depuis le début »).
            val waiting =
                profileKey()
                    ?.let { pendingStops?.shown(it)?.get(item.id) }
                    ?.takeIf { request.resume || request.item.progress == null }
            val start =
                at ?: waiting?.position?.takeIf { it.isPositive() }
                    ?: item.userData?.playbackPosition?.takeIf { request.resume && item.progress != null }
                    ?: Duration.ZERO
            local.update {
                it.copy(
                    item = item,
                    settings = settings,
                    capabilities = capabilities,
                    profile = profile,
                    audioIndex = selection?.audioIndex,
                    subtitleIndex = selection?.subtitleIndex,
                    duration = item.runtime ?: it.duration,
                    // The default quality of the settings (`SPEC.md` § 4.17), unless one was chosen
                    // (« Original » included: null, L12).
                    maxBitrate =
                        if (qualityChosen) {
                            it.maxBitrate
                        } else {
                            it.maxBitrate
                                ?: settings.defaultQuality(remote, networkKind)
                        },
                )
            }
            if (network != null && !qualityChosen && !request.trailer) {
                governor =
                    QualityGovernor(
                        ceiling = settings.defaultQuality(remote, networkKind),
                        sourceBitrate = item.mediaSources.firstOrNull()?.bitrate,
                        current = local.value.maxBitrate,
                    )
            }
            if (!request.trailer) {
                viewModelScope.launch { loadSegments(source, item) }
                viewModelScope.launch { loadNeighbours(source, item) }
            }
            val stream = source.firstStream(item, settings, selection, start)
            if (finished || asked != generation) return@guarded
            val open = { if (asked == generation) open(source, request, item, stream, start, selection) }
            // Not before the screen is there: a load that ends after « Accueil » plays nothing (Y).
            if (screenStarted) open() else pending = open
        }
    }

    /** Through the remote address now: the session follows the network of a phone (M1), not this screen. */
    private val remote: Boolean get() =
        sessions.active.value
            ?.connection
            ?.mode == ConnectionMode.Remote

    /**
     * The profile sent to the server, for the network and the address of now (L4): the most it may send
     * is that of this network, and a phone on a mobile network takes two channels (improvement 4: no 5.1
     * for headphones, and less to download).
     */
    private fun profileFor(
        settings: PlayerSettings,
        capabilities: DeviceCapabilities,
    ): PlaybackProfile {
        val kind = network?.state?.value?.kind
        val options = settings.profileOptions(remote, kind)
        return PlaybackProfiles.build(
            capabilities,
            if (kind == NetworkKind.Mobile) options.copy(stereo = true) else options,
        )
    }

    /** Makes the player if there is none, and plays [stream]: only with the screen started (Y). */
    private fun open(
        source: LibrarySource,
        request: PlaybackRequest,
        item: MediaItem,
        stream: PlaybackStream,
        start: Duration,
        selection: TrackSelection?,
    ) {
        val state = local.value
        val player = player ?: makePlayer(item, stream)
        surfacePlayer.value = player.player
        local.update { it.copy(stream = stream, loading = false, error = null) }
        asking = null
        choice = null
        watch.reset()
        silence.reset()
        logDecision(item, stream, fallback = false, state.settings.directPlay == DirectPlayMode.Forced)
        player.load(stream, start, selection?.audioIndex, selection?.subtitleIndex)
        if (!request.trailer) {
            // One left behind (a stream not given, L2) goes before: its queue is closed (L13).
            reporter?.stop()
            reporter =
                PlaybackReporter(source.playback, reportScope, delivered = { stopped -> delivered(source, stopped) }) {
                    report()
                }.also { it.start() }
        }
        startTicker()
    }

    /** A report reached the server: the one kept for the same item is no longer wanted, the others leave (L3). */
    private suspend fun delivered(
        source: LibrarySource,
        stopped: PlaybackReport?,
    ) {
        val pending = pendingStops ?: return
        val profile = profileKey() ?: return
        stopped?.let { pending.forget(profile, it.item) }
        pending.deliver(profile, source)
    }

    private fun makePlayer(
        item: MediaItem,
        stream: PlaybackStream,
    ): VideoPlayer {
        val state = local.value
        val created = players.create(checkNotNull(state.capabilities), state.settings)
        watch(created)
        player = created
        playerNumber =
            LivePlayers.created(created, "item ${item.id.value}, ${stream.method}") {
                // Another player was made: this one goes, and starts again if its screen comes back.
                releaseForLater("another player was made")
            }
        return created
    }

    /**
     * Releases the player where it stands, the server told it stopped; it starts again there when its
     * screen comes back (Y, improvement 1).
     */
    private fun releaseForLater(why: String) {
        val position = player?.snapshot()?.position?.takeIf { it.isPositive() }
        position?.let { at -> local.update { it.copy(position = at) } }
        evicted = true
        generation++
        asking = null
        choice = null
        ticker?.cancel()
        reporter?.stop(report())
        reporter = null
        releasePlayer(why)
    }

    private fun releasePlayer(why: String) {
        val player = player ?: return
        this.player = null
        watching?.cancel()
        watching = null
        surfacePlayer.value = null
        player.release()
        LivePlayers.released(playerNumber, why)
    }

    /**
     * The screen of the player is started (Y): what waited for it plays now. A player released for
     * another one starts again where it stood.
     */
    fun onScreenStarted() {
        screenStarted = true
        backgroundTimer?.cancel()
        if (finished) return
        // The reports every 10 s again, held while the screen was stopped.
        reporter?.progress()
        if (evicted) {
            evicted = false
            pending = null
            restart()
            return
        }
        pending?.let { open ->
            pending = null
            open()
        }
    }

    /**
     * The screen of the player stopped (« Accueil », another app, gone): no more sound (Y), no report
     * every 10 s, and on the TV the player released after [backgroundRelease] (improvement 1).
     */
    fun onScreenStopped() {
        screenStarted = false
        if (player != null) pause()
        reporter?.hold()
        val after = backgroundRelease ?: return
        backgroundTimer?.cancel()
        backgroundTimer =
            viewModelScope.launch {
                delay(after)
                if (!screenStarted && !finished && player != null) releaseForLater("in the background for $after")
            }
    }

    /** What releases the player left in the background (improvement 1). */
    private var backgroundTimer: Job? = null

    /** The version and tracks chosen on the details screen, else those of the profile (`SPEC.md` § 4.10). */
    private suspend fun selection(
        source: LibrarySource,
        request: PlaybackRequest,
        item: MediaItem,
    ): TrackSelection? {
        request.selection?.let { return it }
        val version = item.mediaSources.firstOrNull() ?: return null
        return TrackPreselection.choose(version, source.playbackPreferences(), remembered(item))
    }

    /** The tracks last chosen for the series of [item] (W); null for a film, or when none were. */
    private suspend fun remembered(item: MediaItem): SeriesTracks? {
        val series = item.seriesId() ?: return null
        val profile = profileKey() ?: return null
        return tracks?.get(profile, series)
    }

    private fun MediaItem.seriesId(): ItemId? = episode?.seriesId?.takeIf { kind == ItemKind.Episode }

    private fun profileKey(): ProfileKey? = active?.let { ProfileKey(it.profile.serverId, it.profile.user.id.value) }

    /** A track chosen by hand during an episode becomes the choice of its series (W). */
    private fun keepAudioForSeries(index: Int) {
        val stream = currentVersion()?.audio?.firstOrNull { it.index == index } ?: return
        rememberForSeries { profile, series -> rememberAudio(profile, series, TrackTraits.of(stream)) }
    }

    /** [index] null: « Sans sous-titres », a choice too. */
    private fun keepSubtitlesForSeries(index: Int?) {
        val version = currentVersion() ?: return
        val stream = index?.let { wanted -> version.subtitles.firstOrNull { it.index == wanted } ?: return }
        rememberForSeries { profile, series -> rememberSubtitles(profile, series, stream?.let(TrackTraits::of)) }
    }

    private fun currentVersion(): MediaSource? =
        local.value.stream?.source ?: local.value.item.mediaSources
            .firstOrNull()

    /** Writes for the series of the episode played, where it outlives the screen; nothing for a film. */
    private fun rememberForSeries(write: suspend SeriesTracksRepository.(ProfileKey, ItemId) -> Unit) {
        val state = local.value
        val series = state.item.seriesId()?.takeIf { !state.trailer } ?: return
        val profile = profileKey() ?: return
        val repository = tracks ?: return
        reportScope.launch { repository.write(profile, series) }
    }

    private fun StillWatching.restoreFrom(previous: StillWatching) {
        repeat(previous.inARow - 1) { mayAutoplayNext() }
    }

    private suspend fun loadSegments(
        source: LibrarySource,
        item: MediaItem,
    ) {
        val segments = optional { source.playback.segments(item.id) }.orEmpty()
        local.update { it.copy(segments = segments) }
    }

    /**
     * The episodes before and after this one, in the order of the series, from a season to the next;
     * the specials only around a special, or where the server places them in a season (U11).
     */
    private suspend fun loadNeighbours(
        source: LibrarySource,
        item: MediaItem,
    ) {
        if (item.kind != ItemKind.Episode) return
        val series = item.episode?.seriesId ?: return
        val episodes = optional { source.episodes(series) }.orEmpty()
        val special = item.episode?.seasonNumber == 0
        val list = episodes.filter { special || it.episode?.seasonNumber != 0 || it.episode?.airsWithin != null }
        val index = list.indexOfFirst { it.id == item.id }
        if (index < 0) return
        local.update { it.copy(previous = list.getOrNull(index - 1), next = list.getOrNull(index + 1)) }
    }

    private fun watch(player: VideoPlayer) {
        watching?.cancel()
        watching =
            viewModelScope.launch {
                player.events.collect { event ->
                    if (!current(player, event)) return@collect
                    when (event) {
                        is PlayerEvent.Failed -> failed(event.failure, event.detail, event.track)
                        is PlayerEvent.Ended -> ended()
                    }
                }
            }
    }

    /**
     * Whether [event] is about the stream played now (L1, L7, L9): not while another stream is asked for
     * (a reload, the next episode), not once an error shows, not from a stream since replaced.
     */
    private fun current(
        player: VideoPlayer,
        event: PlayerEvent,
    ): Boolean {
        val stream = local.value.stream ?: return false
        return player === this.player &&
            asking == null &&
            local.value.error == null &&
            (event.stream == null || event.stream === stream)
    }

    /**
     * The fallback (`SPEC.md` § 4.11): once, to transcoding, at the same position, without a screen. An
     * audio output that went away plays the same stream again first, on a new player ([replay], § 4.38);
     * when it keeps going away, the fallback has the audio encoded again, on a new player too: never the
     * player whose audio track died.
     */
    private fun failed(
        failure: PlaybackFailure,
        detail: String,
        track: StreamType? = null,
    ) {
        val stream = local.value.stream ?: return
        if (elapsed - replayedAt > REPLAY_WINDOW) replays = 0
        val action =
            PlaybackFallback.next(
                stream,
                failure,
                tsTried = tsSegments,
                replaysLeft =
                    PlaybackFallback.REPLAYS - replays,
            )
        val lost = failure == PlaybackFailure.AudioOutput
        if (action == FallbackAction.Replay) {
            replay("audio output lost: $detail")
        } else if (action == FallbackAction.TsSegments) {
            // fMP4 segments the player cannot read (G, M2): the same stream in MPEG-TS segments.
            tsSegments = true
            local.update { it.copy(fallback = detail) }
            reload(keepOnFailure = false)
        } else if (!fellBack && action == FallbackAction.Transcode) {
            fellBack = true
            // The decoder failed on this stream: copied into the segments, it would fail again (L5).
            encoded = setOfNotNull(track?.takeIf { failure == PlaybackFailure.Decoder || lost })
            if (track == StreamType.Audio) {
                AudioLog.line(
                    "fallback: transcoding, audio encoded again${if (lost) ", on a new player" else ""} · " +
                        "${stream.method} ${stream.container.orEmpty()} · $failure",
                )
            }
            local.update { it.copy(fallback = detail) }
            reload(allowDirect = false, keepOnFailure = false, renew = lost)
        } else {
            showError(PlayerError.Playback(failure, detail))
        }
    }

    /**
     * The same stream again, at the same position, on a new player, once the audio output is back
     * (`SPEC.md` § 4.38): the HDMI of the Shield goes away at each change of mode of the screen, and the
     * track sent as it is to the amplifier dies with it; the file is fine. A new player, not the same one
     * prepared again: nothing of the one whose audio track died is kept (its sink, its renderers, the
     * outputs it knew).
     */
    private fun replay(reason: String) {
        val player = player ?: return
        val state = local.value
        val stream = state.stream ?: return
        replays++
        replayedAt = elapsed
        val at = player.snapshot().position.takeIf { it.isPositive() } ?: state.position
        // What the dead player still says is no longer this stream's (L7).
        val asked = ++generation
        asking = asked
        choice = null
        silence.reset()
        local.update { it.copy(audioReplays = replays, silent = false) }
        AudioLog.line(
            "replay $replays/${PlaybackFallback.REPLAYS}: $reason · same stream " +
                "${stream.method} ${stream.container.orEmpty()} at $at, on a new player",
        )
        viewModelScope.launch {
            val seen = player.awaitAudioOutput()
            if (!stillWanted(asked, player) || local.value.error != null) return@launch
            AudioLog.line("replay $replays: $seen")
            val fresh = renewPlayer(local.value.item, stream, "audio output lost")
            asking = null
            watch.reset()
            fresh.load(stream, at, local.value.audioIndex, local.value.subtitleIndex)
            if (!screenStarted) fresh.pause()
        }
    }

    /** A new player in place of the one there is (released), on the screen at once. */
    private fun renewPlayer(
        item: MediaItem,
        stream: PlaybackStream,
        why: String,
    ): VideoPlayer {
        releasePlayer(why)
        return makePlayer(item, stream).also { surfacePlayer.value = it.player }
    }

    /**
     * No sound nor image behind the message: the player stops where it stands, which « Réessayer »
     * starts from again. What was asked before is no longer wanted: its answer plays nothing behind it (L7).
     */
    private fun showError(error: PlayerError) {
        val position = player?.snapshot()?.position?.takeIf { it.isPositive() }
        generation++
        asking = null
        choice = null
        reporter?.stop(report(failed = true))
        reporter = null
        ticker?.cancel()
        player?.stop()
        local.update {
            it.copy(
                error = error,
                loading = false,
                playing = false,
                position = position ?: it.position,
            )
        }
    }

    private fun ended() {
        val state = local.value
        val next = state.next
        if (next != null && state.settings.autoplayNext && !nextDismissed) {
            autoplay()
        } else {
            close()
        }
    }

    /** The countdown ran out, or the episode ended: the next one, unless it is time to ask. */
    private fun autoplay() {
        if (local.value.stillWatching) return
        if (stillWatching.mayAutoplayNext()) {
            startNext()
        } else {
            player?.pause()
            local.update { it.copy(stillWatching = true, nextShown = false) }
        }
    }

    private fun startNext() {
        startEpisode(local.value.next ?: return)
    }

    /** Leaves this episode where it stands (its position saved as on « Retour ») for [next]. */
    private fun startEpisode(next: MediaItem) {
        leave()
        encoded = emptySet()
        // This episode stops here: its picture, its sound, its ticks and its end no longer drive the
        // state of the next one, even if the next one fails to load (L1).
        ticker?.cancel()
        player?.stop()
        watch.reset()
        val settings = local.value.settings
        fellBack = false
        tsSegments = false
        replays = 0
        silence.reset()
        lastSkipped = null
        nextDismissed = false
        countdown = Duration.ZERO
        // A quality chosen by hand stays for the next episode (L12); else that of the network, again.
        val chosen = local.value.maxBitrate.takeIf { qualityChosen }
        local.value =
            PlayerState(
                item = next,
                settings = settings,
                capabilities = local.value.capabilities,
                profile = profile,
                maxBitrate = chosen,
                qualityChosen = qualityChosen,
            )
        request = PlaybackRequest(next, resume = next.progress != null)
        viewModelScope.launch { start(request) }
    }

    private fun startTicker() {
        ticker?.cancel()
        ticker =
            viewModelScope.launch {
                while (isActive) {
                    tick()
                    delay(TICK)
                }
            }
    }

    /** How long the player has stood paused, for the screen that may sleep (improvement 3). */
    private var pausedFor = Duration.ZERO

    private fun notePause(snapshot: PlayerSnapshot) {
        val moving = snapshot.playing || snapshot.buffering
        pausedFor = if (moving) Duration.ZERO else pausedFor + TICK
    }

    /** What the [GestureLog] was told last: playing, paused or buffering. */
    private var announced: String? = null

    /** A jump asked, not yet playing at its new place ([GestureLog]). */
    private var jumping = false

    /**
     * Playing, paused or loading, as it changes, and a jump played at its new place: the ends of
     * « Lire », a pause, a jump for `ci/couch-gestures.sh` ([GestureLog]).
     */
    private fun announce(snapshot: PlayerSnapshot) {
        val motion =
            when {
                snapshot.buffering -> "buffering"
                snapshot.playing -> "playing"
                else -> "paused"
            }
        if (motion != announced) {
            announced = motion
            GestureLog.mark(motion)
        }
        if (jumping && motion == "playing") {
            jumping = false
            GestureLog.mark("jumped")
        }
    }

    private fun tick() {
        val player = player ?: return
        // No stream of the current item yet (the next episode loading): nothing of the player is its (L1).
        if (local.value.stream == null) return
        val snapshot = player.snapshot()
        val state = local.value
        val duration = snapshot.duration.takeIf { it.isPositive() } ?: state.duration
        val position = snapshot.position
        announce(snapshot)
        val verdict = look(snapshot, state)
        val skip = segmentButton(player, state, position)
        val shows = showsNext(state, position, duration)
        if (shows && snapshot.playing) countdown += TICK
        if (!shows) countdown = Duration.ZERO
        notePause(snapshot)
        val total = state.settings.nextCountdownSeconds.seconds
        val left = countdownLeft(state, shows, position, duration)
        local.update {
            it.copy(
                position = position,
                duration = duration,
                buffered = snapshot.buffered,
                playing = snapshot.playing,
                buffering = snapshot.buffering,
                reconnecting = verdict.reconnecting,
                margin = snapshot.margin,
                offline = snapshot.margin?.offline == true,
                qualityReduced = elapsed < noticeUntil,
                skip = skip,
                nextShown = shows && !it.stillWatching,
                pausedLong = pausedFor >= LONG_PAUSE,
                nextCountdown = left?.div(total)?.toFloat(),
                nextSeconds = left?.wholeSecondsUp(),
                info = if (infoVisible) snapshot else null,
            )
        }
        if (left != null && !left.isPositive() && PlaybackRules.countdownStartsNext(state.segments)) autoplay()
        adaptQuality(snapshot)
        if (verdict.stalled && state.error == null) stalled(snapshot, verdict)
        listen(snapshot)
    }

    /**
     * A picture that moves without sound (`SPEC.md` § 4.38): played again on a new player, as after an
     * audio output that went away; when it stays silent, the screen says so (and « Informations »),
     * rather than a picture without sound that nothing explains.
     */
    private fun listen(snapshot: PlayerSnapshot) {
        val state = local.value
        val silent =
            silence.sample(
                SilenceWatch.Sample(
                    position = snapshot.position,
                    playing = snapshot.playing,
                    expected = snapshot.audioExpected,
                    selected = snapshot.audioSelected,
                    rendered = snapshot.audioRendered,
                ),
            )
        if (!silent) {
            if (state.silent && !silence.silence.isPositive()) local.update { it.copy(silent = false) }
            return
        }
        if (state.error != null || asking != null || state.silent) return
        val stream = state.stream ?: return
        val audio = snapshot.audio
        val chosen =
            if (snapshot.audioSelected) {
                "audio track chosen, ${snapshot.audioRendered} buffers out"
            } else {
                "no audio track chosen"
            }
        val detail =
            "no sound for ${silence.silence.inWholeSeconds} s of film: $chosen" +
                " · ${audio?.codec ?: "no audio format"}, decoder ${audio?.decoder}" +
                " · ${stream.method} ${stream.container.orEmpty()} at ${snapshot.position}"
        if (elapsed - replayedAt > REPLAY_WINDOW) replays = 0
        if (replays < PlaybackFallback.REPLAYS) {
            replay("picture without sound, $detail")
        } else {
            AudioLog.line("silent: $detail · told on the screen")
            FailureLog.warn("Player: $detail")
            local.update { it.copy(silent = true) }
        }
    }

    /** One step of [watch]: a phone without a network waits for it on purpose (M2). */
    private fun look(
        snapshot: PlayerSnapshot,
        state: PlayerState,
    ): PlaybackWatch.Verdict =
        watch.sample(
            TICK,
            PlaybackWatch.Sample(
                position = snapshot.position,
                buffering = snapshot.buffering && state.stream != null,
                playWhenReady = snapshot.playWhenReady,
                loadsCompleted = snapshot.loadsCompleted,
                failingLoads = snapshot.failingLoads,
                // On the phone, loads that fail are the network, waited for without a limit (M2).
                offline =
                    network != null &&
                        (
                            snapshot.margin?.offline == true ||
                                network.state.value.online
                                    .not() ||
                                snapshot.failingLoads > 0
                        ),
            ),
        )

    /**
     * Nothing has moved for [PlaybackWatch.STALL] (Q, `SPEC.md` § 4.29): the error screen, with
     * « Réessayer », and what the player saw in « Plus d'infos ». Loads that kept failing are a lost
     * connection ([PlaybackFailure.Network]); else the player stood still without an error
     * ([PlaybackFailure.Stalled]).
     */
    private fun stalled(
        snapshot: PlayerSnapshot,
        verdict: PlaybackWatch.Verdict,
    ) {
        val stream = local.value.stream
        val video = snapshot.video
        val detail =
            listOfNotNull(
                "Playback stalled: no progress for ${verdict.stalledFor.inWholeSeconds} s at ${snapshot.position}",
                "buffering, ${snapshot.buffered} buffered",
                "${snapshot.loadsCompleted} loads completed" +
                    (verdict.sinceLastLoad?.let { ", the last ${it.inWholeSeconds} s ago" } ?: ", none"),
                stream?.let { "${it.method} in ${it.container}, ${it.maxBitrate ?: "auto"} b/s" },
                video?.let { "video ${it.codec} ${it.width}×${it.height}, decoder ${it.decoder}" },
                stream?.reasons?.takeIf { it.isNotEmpty() }?.joinToString(prefix = "reasons ") { it.name },
                snapshot.lastLoadError?.let { "${snapshot.failingLoads} loads failed, the last: $it" },
            ).joinToString(" · ")
        GestureLog.mark("stalled")
        failed(if (verdict.failing) PlaybackFailure.Network else PlaybackFailure.Stalled, detail)
    }

    /**
     * The phone's quality (M2, `SPEC.md` § 4.27), once a second: the default of the new network when
     * the phone changes network, one step down when the margin melts, back up when it is full again.
     * Never when the user chose a quality.
     */
    @Suppress("ReturnCount") // Nothing to adapt: on the TV, without a margin, a chosen quality, loading.
    private fun adaptQuality(snapshot: PlayerSnapshot) {
        elapsed += TICK
        val monitor = network ?: return
        val margin = snapshot.margin ?: return
        if (!adapting || elapsed - sampledAt < QUALITY_LOOK) return
        sampledAt = elapsed
        val kind = monitor.state.value.kind
        if (kind != networkKind && monitor.state.value.online) {
            networkKind = kind
            val ceiling = local.value.settings.defaultQuality(remote, kind)
            val current = local.value.maxBitrate
            governor =
                QualityGovernor(
                    ceiling,
                    local.value.item.mediaSources
                        .firstOrNull()
                        ?.bitrate,
                    current,
                )
            if (ceiling != null && (current == null || current > ceiling)) afterAddressMoved { changeQuality(ceiling) }
            return
        }
        val change = governor?.sample(elapsed, margin, snapshot.playing, margin.bandwidth) ?: return
        if (change.down) {
            noticeUntil = elapsed + NOTICE
            local.update { it.copy(qualityReduced = true) }
        }
        GestureLog.mark("quality ${change.maxBitrate ?: "original"}")
        changeQuality(change.maxBitrate)
    }

    /**
     * Runs [then] once the session follows the network of now (L2): the address of the house left for
     * the remote one, or back. Asked at once, the stream would go to the address of before.
     */
    private fun afterAddressMoved(then: () -> Unit) {
        val asked = generation
        viewModelScope.launch {
            delay(NETWORK_SETTLE)
            sessions.followNetwork()
            if (asked == generation && !finished) then()
        }
    }

    /** The quality may change by itself: not chosen by hand, nothing loading nor asked for. */
    private val adapting: Boolean get() = !qualityChosen && !local.value.loading && asking == null

    private fun changeQuality(maxBitrate: Int?) {
        if (maxBitrate == wanted().maxBitrate) return
        reload(maxBitrate = maxBitrate)
    }

    /**
     * What is left of the countdown of « Épisode suivant », null without one. Without an Outro
     * segment, it ends with the episode, never before (essai réel 5).
     */
    private fun countdownLeft(
        state: PlayerState,
        shows: Boolean,
        position: Duration,
        duration: Duration,
    ): Duration? {
        val total = state.settings.nextCountdownSeconds.seconds
        if (!shows || !state.settings.autoplayNext || !total.isPositive()) return null
        return PlaybackRules.countdownLeft(position, duration, state.segments, countdown, total)
    }

    /** The seconds left, rounded up: « dans 10 s » until the last tenth. */
    private fun Duration.wholeSecondsUp(): Int = ((inWholeMilliseconds + MILLIS - 1) / MILLIS).toInt()

    private fun showsNext(
        state: PlayerState,
        position: Duration,
        duration: Duration,
    ): Boolean =
        !state.trailer && !nextDismissed &&
            PlaybackRules.showsNext(position, duration, state.segments, state.next != null)

    /** The segment « Passer » shows for; or the jump over it, once, when the setting says so. */
    private fun segmentButton(
        player: VideoPlayer,
        state: PlayerState,
        position: Duration,
    ): MediaSegment? {
        val segment = PlaybackRules.skippableAt(position, state.segments)?.takeIf { !state.trailer } ?: return null
        return when (state.settings.segments) {
            SegmentAction.Button -> {
                segment
            }

            SegmentAction.Skip -> {
                val index = state.segments.indexOf(segment)
                if (lastSkipped != index) {
                    lastSkipped = index
                    player.seekTo(segment.end)
                }
                null
            }

            SegmentAction.Nothing -> {
                null
            }
        }
    }

    private fun report(
        failed: Boolean = false,
        position: Duration? = null,
    ): PlaybackReport {
        val state = local.value
        val stream = state.stream
        return PlaybackReport(
            item = state.item.id,
            sourceId =
                stream?.source?.id ?: state.item.mediaSources
                    .firstOrNull()
                    ?.id
                    .orEmpty(),
            playSessionId = stream?.playSessionId,
            position = position ?: player?.snapshot()?.position ?: state.position,
            paused = player?.snapshot()?.playing == false,
            method = state.method ?: PlayMethod.DirectPlay,
            audioIndex = state.audioIndex,
            subtitleIndex = state.subtitleIndex,
            failed = failed,
        )
    }

    /**
     * Asks the server again, at the same position: another track, another quality, the fallback.
     *
     * The stream of now plays on while the server answers. If it cannot answer (L2: the network of a
     * phone changing, the address not moved yet), a change of track or quality keeps the stream of now,
     * without an error over it and with its reports, and is asked again [RELOAD_RETRY] later, up to
     * [RELOAD_ATTEMPTS] times. A fallback ([keepOnFailure] false) has no stream to keep: its failure shows.
     */
    @Suppress("LongParameterList") // What a new stream may change, and how hard to try.
    private fun reload(
        audioIndex: Int? = wanted().audioIndex,
        subtitleIndex: Int? = wanted().subtitleIndex,
        maxBitrate: Int? = wanted().maxBitrate,
        allowDirect: Boolean = !fellBack && local.value.settings.directPlay != DirectPlayMode.Never,
        keepOnFailure: Boolean = true,
        attempt: Int = 1,
        renew: Boolean = false,
    ) = reload(Reload(Choice(audioIndex, subtitleIndex, maxBitrate), allowDirect, keepOnFailure, attempt, renew))

    /**
     * A stream asked again: its tracks and quality, whether direct play is allowed, how hard to try (L2),
     * and whether it plays on a new player (after an audio output that went away, `SPEC.md` § 4.38).
     */
    private data class Reload(
        val choice: Choice,
        val allowDirect: Boolean,
        val keepOnFailure: Boolean,
        val attempt: Int,
        val renew: Boolean = false,
    )

    private fun reload(asked: Reload) {
        val source = source ?: return
        val player = player ?: return
        val state = local.value
        // The profile of now, not that of the start (L4): « Original » at home is no longer the 4 Mb/s of the road.
        state.capabilities?.let { profile = profileFor(state.settings, it) }
        val profile = streamProfile ?: return
        val at = player.snapshot().position.takeIf { it.isPositive() } ?: state.position
        val generation = ++generation
        asking = generation
        choice = asked.choice
        val request =
            PlaybackInfoRequest(
                item = state.item.id,
                profile = profile,
                sourceId = state.stream?.source?.id,
                audioIndex = asked.choice.audioIndex,
                subtitleIndex = asked.choice.subtitleIndex,
                start = at,
                maxBitrate = asked.choice.maxBitrate,
                allowDirect = asked.allowDirect,
                forceDirect = asked.allowDirect && state.settings.directPlay == DirectPlayMode.Forced,
                copyVideo = StreamType.Video !in encoded,
                copyAudio = StreamType.Audio !in encoded,
            )
        viewModelScope.launch {
            val stream =
                try {
                    source.playback.playbackInfo(request)
                } catch (_: SourceException.Unauthorized) {
                    sessions.sessionRejected()
                    sessionEnded.send(Unit)
                    return@launch
                } catch (error: SourceException) {
                    notGiven(asked, generation, player, error)
                    return@launch
                }
            given(asked.choice, generation, player, stream, at, asked.renew)
        }
    }

    /** Still wanted: nothing newer was asked, the player is the same, the screen is not closed. */
    private fun stillWanted(
        asked: Int,
        player: VideoPlayer,
    ): Boolean = asked == generation && this.player === player && !finished

    /** The server did not give the stream asked (L2): the stream of now plays on, and it is asked again later. */
    private suspend fun notGiven(
        asked: Reload,
        generation: Int,
        player: VideoPlayer,
        error: SourceException,
    ) {
        if (!stillWanted(generation, player)) return
        asking = null
        choice = null
        if (!asked.keepOnFailure) {
            showError(PlayerError.Source(error))
            return
        }
        FailureLog.warn(
            "Player: another stream not given (attempt ${asked.attempt}), the stream of now plays on",
            error,
        )
        if (asked.attempt >= RELOAD_ATTEMPTS) return
        delay(RELOAD_RETRY)
        // Asked again unless something else was asked meanwhile, or the player went.
        if (stillWanted(generation, player)) reload(asked.copy(attempt = asked.attempt + 1))
    }

    /** The stream asked, given: played from where the stream of before stands now. */
    @Suppress("LongParameterList") // The stream given, what it was asked for, and on which player.
    private fun given(
        choice: Choice,
        generation: Int,
        player: VideoPlayer,
        stream: PlaybackStream,
        at: Duration,
        renew: Boolean = false,
    ) {
        // The player went while the server answered (closed, released for another), another stream
        // was asked since, or an error shows: nothing to play (L7, L9).
        if (!stillWanted(generation, player) || local.value.error != null) return
        asking = null
        this.choice = null
        logDecision(local.value.item, stream, fallback = fellBack, forced = false)
        // « Stopped » for the stream of before, where it stands now; « started » for the new one.
        reporter?.restart()
        val now = player.snapshot().position.takeIf { it.isPositive() } ?: at
        local.update {
            it.copy(
                stream = stream,
                audioIndex = choice.audioIndex,
                subtitleIndex = choice.subtitleIndex,
                maxBitrate = choice.maxBitrate,
                profile = profile,
            )
        }
        watch.reset()
        silence.reset()
        val target = if (renew) renewPlayer(local.value.item, stream, "audio output lost, fallback") else player
        target.load(stream, now, choice.audioIndex, choice.subtitleIndex)
        // A new stream asked while the screen is stopped (the network of a phone) stays paused (Y).
        if (!screenStarted) target.pause()
        reporter?.start()
    }

    /**
     * What the server is first asked: the choices of the details screen, the settings of the device. An
     * H.264 the server would copy into fMP4 segments may start before zero, which Media3 refuses: it is
     * asked again at once in MPEG-TS segments (G, M2, [PlaybackFallback.wantsTs]).
     */
    private suspend fun LibrarySource.firstStream(
        item: MediaItem,
        settings: PlayerSettings,
        selection: TrackSelection?,
        start: Duration,
    ): PlaybackStream {
        val offered = playback.playbackInfo(firstRequest(item, checkNotNull(streamProfile), settings, selection, start))
        if (tsSegments || !PlaybackFallback.wantsTs(offered)) return offered
        tsSegments = true
        return playback.playbackInfo(firstRequest(item, checkNotNull(streamProfile), settings, selection, start))
    }

    private fun firstRequest(
        item: MediaItem,
        profile: PlaybackProfile,
        settings: PlayerSettings,
        selection: TrackSelection?,
        start: Duration,
    ) = PlaybackInfoRequest(
        item = item.id,
        profile = profile,
        sourceId = selection?.sourceId,
        audioIndex = selection?.audioIndex,
        subtitleIndex = selection?.subtitleIndex,
        start = start,
        maxBitrate = local.value.maxBitrate,
        allowDirect = !fellBack && settings.directPlay != DirectPlayMode.Never,
        forceDirect = !fellBack && settings.directPlay == DirectPlayMode.Forced,
        copyVideo = StreamType.Video !in encoded,
        copyAudio = StreamType.Audio !in encoded,
    )

    /** What was played and how, for the diagnostic report (`SPEC.md` § 4.19). */
    private fun logDecision(
        item: MediaItem,
        stream: PlaybackStream,
        fallback: Boolean,
        forced: Boolean,
    ) {
        PlaybackLog.record(
            PlaybackLog.Entry(
                at = clock.instant(),
                title = item.title,
                method = stream.method,
                reasons = stream.reasons,
                container = stream.container,
                video = stream.source.video?.codec,
                audio =
                    stream.source.audio
                        .firstOrNull { it.index == stream.audioIndex }
                        ?.codec,
                bitrate = stream.maxBitrate,
                fallback = fallback,
                forced = forced && stream.reasons.isNotEmpty(),
            ),
        )
    }

    override fun interacted() = stillWatching.onInteraction()

    override fun togglePlay() {
        val player = player ?: return
        if (player.snapshot().playing) pause() else play()
    }

    override fun play() {
        player?.play()
        local.update { it.copy(playing = true) }
        reporter?.progress()
    }

    override fun pause() {
        player?.pause()
        local.update { it.copy(playing = false) }
        reporter?.progress()
    }

    override fun jump(forward: Boolean) {
        jumping = true
        val state = local.value
        val step = (if (forward) state.settings.seekForwardSeconds else -state.settings.seekBackSeconds).seconds
        seekTo((state.position + step).coerceIn(Duration.ZERO, state.duration))
    }

    override fun seekTo(position: Duration) {
        player?.seekTo(position)
        local.update { it.copy(position = position, scrub = null) }
        reporter?.progress()
    }

    /** Steps of 10 s, then 30 s, 1 min, 2 min, 5 min as the key stays down (`UI.md` § 8). */
    override fun scrub(
        forward: Boolean,
        repeat: Int,
    ) {
        val state = local.value
        val step = SCRUB_STEPS[(repeat / SCRUB_SPEED_UP).coerceAtMost(SCRUB_STEPS.lastIndex)]
        val from = state.scrub ?: state.position
        val to = (if (forward) from + step else from - step).coerceIn(Duration.ZERO, state.duration)
        local.update { it.copy(scrub = to) }
    }

    override fun commitScrub() {
        local.value.scrub?.let(::seekTo)
    }

    override fun cancelScrub() = local.update { it.copy(scrub = null) }

    override fun chapter(forward: Boolean) {
        val state = local.value
        val chapters = state.chapters
        if (chapters.isEmpty()) return
        val current = state.chapterIndex
        val target =
            if (forward) {
                chapters.getOrNull(current + 1)?.start ?: return
            } else {
                // Back to the start of this chapter, or the one before when just past its start.
                val start = chapters.getOrNull(current)?.start ?: Duration.ZERO
                if (state.position - start >
                    CHAPTER_GRACE
                ) {
                    start
                } else {
                    chapters.getOrNull(current - 1)?.start ?: Duration.ZERO
                }
            }
        seekTo(target)
    }

    override fun skipSegment() {
        val segment = local.value.skip ?: return
        lastSkipped = local.value.segments.indexOf(segment)
        seekTo(segment.end)
        local.update { it.copy(skip = null) }
    }

    override fun playNext() {
        stillWatching.onInteraction()
        startNext()
    }

    override fun playPrevious() {
        val previous = local.value.previous ?: return
        stillWatching.onInteraction()
        startEpisode(previous)
    }

    override fun dismissNext() {
        nextDismissed = true
        local.update { it.copy(nextShown = false, nextCountdown = null) }
    }

    override fun keepWatching() {
        stillWatching.onInteraction()
        local.update { it.copy(stillWatching = false) }
        startNext()
    }

    override fun selectAudio(index: Int) {
        if (index == wanted().audioIndex) return
        keepAudioForSeries(index)
        if (player?.selectAudio(index) == true && local.value.method == PlayMethod.DirectPlay) {
            local.update { it.copy(audioIndex = index) }
            reporter?.progress()
        } else {
            reload(audioIndex = index)
        }
    }

    override fun selectSubtitles(index: Int?) {
        if (index == wanted().subtitleIndex) return
        GestureLog.mark("subtitles ${index ?: "none"}")
        keepSubtitlesForSeries(index)
        if (player?.selectSubtitles(index) == true) {
            local.update { it.copy(subtitleIndex = index) }
            reporter?.progress()
        } else {
            reload(subtitleIndex = index)
        }
    }

    override fun selectQuality(maxBitrate: Int?) {
        qualityChosen = true
        governor = null
        local.update { it.copy(qualityChosen = true) }
        if (maxBitrate == wanted().maxBitrate) return
        reload(maxBitrate = maxBitrate)
    }

    override fun updateSettings(change: (PlayerSettings) -> PlayerSettings) {
        local.update { it.copy(settings = change(it.settings)) }
        viewModelScope.launch { settingsStore.update(change) }
    }

    override fun toggleInfo() {
        infoVisible = !infoVisible
        local.update { it.copy(info = if (infoVisible) player?.snapshot() else null) }
    }

    override fun retry() {
        fellBack = false
        encoded = emptySet()
        restart()
    }

    /** Starts the item again where it stood: after an error, or a player released for another (Y). */
    private fun restart() {
        local.update { it.copy(error = null, loading = true) }
        viewModelScope.launch {
            // Where the player stopped: the server may not have learnt it (the stopped report fails
            // with the network), and the item it gives may say an older position. With the tracks
            // played, not those of the details screen (L6).
            start(
                request.copy(
                    resume = true,
                    item = local.value.item.withPosition(local.value.position),
                    selection = playedTracks() ?: request.selection,
                ),
                at = local.value.position.takeIf { it.isPositive() },
            )
        }
    }

    /** The version and tracks played (or being asked for), once a stream played; null before. */
    private fun playedTracks(): TrackSelection? {
        val source = local.value.stream?.source ?: return null
        val wanted = wanted()
        return TrackSelection(source.id, wanted.audioIndex, wanted.subtitleIndex)
    }

    private fun MediaItem.withPosition(position: Duration): MediaItem =
        copy(userData = (userData ?: UserData(false, Duration.ZERO, 0, false)).copy(playbackPosition = position))

    override fun trickplayUrl(tile: Int): String? {
        val state = local.value
        val info = state.trickplay ?: return null
        val sourceId =
            state.stream?.source?.id ?: state.item.mediaSources
                .firstOrNull()
                ?.id ?: return null
        return source?.playback?.trickplayTileUrl(state.item.id, sourceId, info.width, tile)
    }

    override val streamHeaders: Map<String, String> get() = source?.playback?.streamHeaders.orEmpty()

    /** « Retour »: the player stops, the server and the cache learn where. */
    fun close() {
        leave()
        finished = true
        generation++
        pending = null
        ticker?.cancel()
        // Released now, not when the screen goes: no sound after « Retour », whatever the screens do (Y).
        releasePlayer("closed")
        closed.send(Unit)
    }

    /**
     * Leaves the item played: the last report (at the end of the runtime when it is watched, so that
     * the server marks it too), then its new data in the cache of the home and of the details.
     */
    private fun leave() {
        val state = local.value
        val reporter = reporter ?: return
        this.reporter = null
        val position = player?.snapshot()?.position ?: state.position
        val watched =
            PlaybackRules.isWatched(position, state.duration, state.segments, state.settings.watchedThreshold)
        val final = report(position = if (watched) state.duration else position)
        // Without a network, the device keeps it for later, and shows its own position meanwhile (L3).
        val shown = PendingStops.Shown(played = watched, position = if (watched) Duration.ZERO else position)
        val key = profileKey()
        val keep = pendingStops?.takeIf { !state.trailer && key != null }
        reporter.stop(final, lost = keep?.let { store -> { store.keep(checkNotNull(key), final, shown) } })
        if (state.trailer) return
        val before = state.item.userData ?: UserData(false, Duration.ZERO, 0, false)
        val data =
            before.copy(
                played = watched || before.played,
                playbackPosition = if (watched) Duration.ZERO else position,
                playCount = before.playCount + if (watched) 1 else 0,
                lastPlayed = clock.instant(),
            )
        updates.publish(state.item.id, data)
        val profile = key ?: return
        reportScope.launch { home.updateUserData(profile, state.item.id, data) }
    }

    override fun onCleared() {
        if (!finished) leave()
        finished = true
        generation++
        pending = null
        ticker?.cancel()
        releasePlayer("screen gone")
    }

    /** Runs a request of [asked]: a failure shows only if nothing newer was asked since (L1, L9). */
    private suspend fun guarded(
        asked: Int,
        block: suspend () -> Unit,
    ) {
        try {
            block()
        } catch (_: SourceException.Unauthorized) {
            sessions.sessionRejected()
            sessionEnded.send(Unit)
        } catch (error: SourceException) {
            if (asked != generation) return
            asking = null
            choice = null
            local.update { it.copy(error = PlayerError.Source(error), loading = false) }
        }
    }

    private suspend fun <T> optional(block: suspend () -> T): T? =
        try {
            block()
        } catch (_: SourceException) {
            null
        }

    companion object {
        val TICK = 250.milliseconds

        /** A loss of the audio output that long after the last replay has its own replays again. */
        val REPLAY_WINDOW = 2.minutes
        private val QUALITY_LOOK = 1.seconds

        /** How long « Qualité réduite : réseau faible » stays. */
        val NOTICE = 5.seconds
        val CHAPTER_GRACE = 3.seconds

        /** A pause longer than this lets the screen sleep (improvement 3). */
        val LONG_PAUSE = 5.minutes

        /** A stream not given by the server (L2) is asked again this much later, this many times at most. */
        val RELOAD_RETRY = 5.seconds
        const val RELOAD_ATTEMPTS = 4

        /** How long a changed network may take to move the session to the address that answers (L2). */
        val NETWORK_SETTLE = 2.seconds

        /** The steps of a search, each held for [SCRUB_SPEED_UP] repeats of the key. */
        val SCRUB_STEPS = listOf(10.seconds, 30.seconds, 1.minutes, 2.minutes, 5.minutes)
        const val SCRUB_SPEED_UP = 6
        private const val MILLIS = 1_000
    }
}
