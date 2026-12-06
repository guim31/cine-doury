package fr.guim.cinedoury.tv

import android.os.Looper
import fr.guim.cinedoury.core.data.SessionManager
import fr.guim.cinedoury.core.data.di.dataModule
import fr.guim.cinedoury.core.data.home.ProfileKey
import fr.guim.cinedoury.core.data.playback.PendingStops
import fr.guim.cinedoury.core.data.security.TokenCipher
import fr.guim.cinedoury.core.model.ItemId
import fr.guim.cinedoury.core.model.ItemKind
import fr.guim.cinedoury.core.model.MediaItem
import fr.guim.cinedoury.core.model.MediaSource
import fr.guim.cinedoury.core.model.MediaStream
import fr.guim.cinedoury.core.model.PlaybackFailure
import fr.guim.cinedoury.core.model.PlaybackRequest
import fr.guim.cinedoury.core.model.ServerInfo
import fr.guim.cinedoury.core.model.StreamType
import fr.guim.cinedoury.core.model.TrackSelection
import fr.guim.cinedoury.core.playback.DeviceCapabilitiesReader
import fr.guim.cinedoury.core.playback.PlaybackScope
import fr.guim.cinedoury.core.playback.PlayerEvent
import fr.guim.cinedoury.core.playback.VideoPlayerFactory
import fr.guim.cinedoury.core.playback.playbackModule
import fr.guim.cinedoury.core.source.Credentials
import fr.guim.cinedoury.core.source.ServerAddress
import fr.guim.cinedoury.core.source.ServerDiscovery
import fr.guim.cinedoury.core.source.SourceConnector
import fr.guim.cinedoury.core.source.SourceException
import fr.guim.cinedoury.core.source.fake.InMemorySource
import fr.guim.cinedoury.feature.player.BACKGROUND_RELEASE
import fr.guim.cinedoury.feature.player.LivePlayers
import fr.guim.cinedoury.feature.player.PlayerViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.java.KoinJavaComponent.getKoin
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/**
 * The audit of the player of the 1.0.6 (`SPEC.md` § 4.33), through the view model of the player, the
 * source in memory and fake players: one generation per stream (nothing of a stream since replaced
 * drives the state of the one played now, L1, L7, L9), a stream not given that leaves the stream of now
 * playing (L2), a stop kept without a network (L3), the fallback (L5), what was chosen during playback
 * (L6, L12), and the player in the background and the screen that may sleep (improvements 1 and 3).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = TV_1080P)
class PlayerAuditTest {
    private val episodes =
        J3Samples.mareesPlayable.map { episode ->
            episode.copy(userData = null, mediaSources = listOf(version("src-${episode.id.value}")))
        }
    private val film =
        J3Samples.mareesPlayable[0].copy(
            id = ItemId("film"),
            kind = ItemKind.Movie,
            episode = null,
            userData = null,
            mediaSources = listOf(version("src-film")),
        )

    private val source =
        InMemorySource(
            server = ServerInfo(id = "home", name = "Maison", version = "12.3.0"),
            accounts = mapOf("admin" to "secret"),
            libraries = listOf(J2Samples.series),
            contents = mapOf(J2Samples.series.id to listOf(J3Samples.marees)),
            extras = episodes + J3Samples.mareesSeasons + film,
        )

    private val players = FakeVideoPlayers()
    private val fake get() = players.player
    private lateinit var model: PlayerViewModel

    private object PlainCipher : TokenCipher {
        override fun encrypt(token: String) = token

        override fun decrypt(encrypted: String) = encrypted
    }

    @Before
    fun koin() {
        stopKoin()
        startKoin {
            allowOverride(true)
            androidContext(RuntimeEnvironment.getApplication())
            modules(
                dataModule,
                module {
                    single<SourceConnector> { source }
                    single<ServerDiscovery> { ServerDiscovery { emptyFlow() } }
                    single<TokenCipher> { PlainCipher }
                },
                playbackModule,
                module { single<VideoPlayerFactory> { players } },
            )
        }
        val sessions = getKoin().get<SessionManager>()
        runBlocking {
            sessions.addServer(ServerAddress.of("http://192.0.2.10:8096"))
            sessions.signIn(Credentials.Password("admin", "secret"))
        }
        LivePlayers.forgetAll()
    }

    @After
    fun stop() {
        stopKoin()
    }

    private fun play(
        item: MediaItem,
        backgroundRelease: Duration? = null,
    ) {
        val koin = getKoin()
        model =
            PlayerViewModel(
                request = PlaybackRequest(item),
                sessions = koin.get(),
                settingsStore = koin.get(),
                readCapabilities = koin.get<DeviceCapabilitiesReader>()::read,
                players = players,
                home = koin.get(),
                updates = koin.get(),
                reportScope = koin.get<PlaybackScope>().scope,
                pendingStops = koin.get(),
                backgroundRelease = backgroundRelease,
            ).also { it.onScreenStarted() }
        loaded(item)
    }

    private fun loaded(item: MediaItem) =
        waitUntil("${item.title} playing") {
            val state = model.state.value
            state.item.id == item.id && state.stream != null && !state.loading && fake.playing
        }

    private val reports get() = source.playback.reports.map { it.first }

    // L1. The next episode.

    @Test
    fun aNextEpisodeThatFailsToLoadKeepsNothingOfThePreviousOne() {
        play(episodes[1])
        fake.duration = 45.minutes
        fake.position = 41.minutes + 30.seconds
        source.playback.streamFailure = SourceException.Unreachable()
        model.playNext()
        waitUntil("the error of the next episode") {
            model.state.value.item.id == episodes[2].id &&
                model.state.value.error != null
        }
        assertTrue(!fake.playing, "the previous episode plays on behind the next one")
        settle()
        assertEquals(Duration.ZERO, model.state.value.position, "the position of the previous episode")
        // « Réessayer »: the next episode from its own start, not from 41:30 of the previous one.
        source.playback.streamFailure = null
        model.retry()
        loaded(episodes[2])
        assertEquals(Duration.ZERO, fake.loads.last().start)
        assertEquals(
            episodes[2].id,
            source.playback.requests
                .last()
                .item,
        )
    }

    @Test
    fun aLateEndOfThePreviousEpisodeSkipsNothing() {
        play(episodes[1])
        val previous = model.state.value.stream
        source.playback.gate = CompletableDeferred()
        model.playNext()
        waitUntil("the next episode asked") { source.playback.requests.any { it.item == episodes[2].id } }
        // The end of the previous episode, while the next one loads, and once it plays.
        fake.events.tryEmit(PlayerEvent.Ended())
        settle()
        source.playback.gate?.complete(Unit)
        source.playback.gate = null
        loaded(episodes[2])
        waitUntil("its neighbours") {
            model.state.value.next
                ?.id == episodes[3].id
        }
        fake.events.tryEmit(PlayerEvent.Ended(previous))
        settle()
        assertEquals(episodes[2].id, model.state.value.item.id, "the next episode skipped")
        assertTrue(source.playback.requests.none { it.item == episodes[3].id })
    }

    // L2. Another stream not given.

    @Test
    fun aChangeOfTrackTheServerDoesNotGiveKeepsTheStreamAndItsReports() {
        play(film)
        fake.tracksInStream = false
        source.playback.streamFailure = SourceException.Unreachable()
        model.selectAudio(2)
        settle(STEPS_UNDER_A_RETRY)
        val state = model.state.value
        assertNull(state.error, "an error over a film that plays on")
        assertNotNull(state.stream)
        assertEquals(1, fake.loads.size)
        assertTrue(fake.playing)
        // The reports go on: a pause still reaches the server.
        model.pause()
        settle(1)
        assertEquals("progress", reports.last())
        assertTrue("stopped" !in reports, "the stream of now told as stopped")
        // The network is back: the track is asked again, and played.
        source.playback.streamFailure = null
        model.play()
        advance(PlayerViewModel.RELOAD_RETRY)
        waitUntil("the other track") { fake.loads.size == 2 }
        assertEquals(2, model.state.value.audioIndex)
        assertEquals(listOf("start", "stopped", "start"), reports.filter { it != "progress" })
    }

    @Test
    fun theFallbackTheServerDoesNotGiveShowsTheError() {
        play(film)
        source.playback.streamFailure = SourceException.Unreachable()
        fake.events.tryEmit(PlayerEvent.Failed(PlaybackFailure.Decoder, "no decoder"))
        waitUntil("the error") { model.state.value.error != null }
        assertTrue(!fake.playing)
        assertEquals("stopped", reports.last())
    }

    // L7. A second failure while the fallback loads.

    @Test
    fun aSecondFailureWhileTheFallbackLoadsIsIgnored() {
        play(film)
        source.playback.gate = CompletableDeferred()
        fake.events.tryEmit(PlayerEvent.Failed(PlaybackFailure.Decoder, "no decoder", StreamType.Video))
        waitUntil("the fallback asked") { source.playback.requests.size == 2 }
        // L5: the video the decoder failed on is encoded again, not copied into the segments.
        val fallback = source.playback.requests[1]
        assertTrue(!fallback.allowDirect && !fallback.copyVideo && fallback.copyAudio, "$fallback")
        fake.events.tryEmit(PlayerEvent.Failed(PlaybackFailure.Decoder, "no decoder again", StreamType.Video))
        settle()
        assertNull(model.state.value.error)
        source.playback.gate?.complete(Unit)
        waitUntil("the transcoded stream") { fake.loads.size == 2 }
        assertNull(model.state.value.error)
        assertTrue(fake.playing)
        assertEquals(0, fake.stops)
    }

    @Test
    fun anAudioTrackRefusedIsEncodedAgainAndTheVideoStillCopied() {
        play(film)
        fake.events.tryEmit(PlayerEvent.Failed(PlaybackFailure.Decoder, "AudioTrack init failed", StreamType.Audio))
        waitUntil("the fallback asked") { source.playback.requests.size == 2 }
        val fallback = source.playback.requests[1]
        assertTrue(!fallback.allowDirect && fallback.copyVideo && !fallback.copyAudio, "$fallback")
        // « Réessayer » starts again from the file as it is.
        waitUntil("the fallback played") { fake.loads.size == 2 }
        model.retry()
        waitUntil("asked again") { source.playback.requests.size == 3 }
        assertTrue(source.playback.requests[2].let { it.allowDirect && it.copyAudio })
    }

    @Test
    fun aStreamThatArrivesOverAnErrorPlaysNothing() {
        play(film)
        source.playback.gate = CompletableDeferred()
        model.selectQuality(4_000_000)
        waitUntil("the other quality asked") { source.playback.requests.size == 2 }
        // Nothing moves for 30 s meanwhile: the error screen.
        fake.buffering = true
        waitUntil("the error") {
            advance(PlayerViewModel.TICK)
            model.state.value.error != null
        }
        source.playback.gate?.complete(Unit)
        settle()
        assertEquals(1, fake.loads.size, "the stream played behind the error")
        assertTrue(!fake.playing)
    }

    // L9. Two changes in a row.

    @Test
    fun twoChangesInARowPlayTheLastWithBoth() {
        play(film)
        fake.tracksInStream = false
        source.playback.gate = CompletableDeferred()
        model.selectAudio(2)
        model.selectQuality(4_000_000)
        waitUntil("both asked") { source.playback.requests.size == 3 }
        assertEquals(
            2,
            source.playback.requests
                .last()
                .audioIndex,
            "the second change forgot the first",
        )
        source.playback.gate?.complete(Unit)
        waitUntil("the stream") { fake.loads.size == 2 }
        settle()
        assertEquals(2, fake.loads.size)
        assertEquals(2, fake.loads.last().audioIndex)
        assertEquals(4_000_000, model.state.value.maxBitrate)
        assertEquals(listOf("start", "stopped", "start"), reports.filter { it != "progress" })
    }

    @Test
    fun aTrackAskedThenTheNextEpisodeLoadsOnlyTheNextEpisode() {
        play(episodes[1])
        fake.tracksInStream = false
        source.playback.gate = CompletableDeferred()
        model.selectAudio(2)
        waitUntil("the track asked") { source.playback.requests.size == 2 }
        model.playNext()
        waitUntil("the next episode asked") { source.playback.requests.any { it.item == episodes[2].id } }
        source.playback.gate?.complete(Unit)
        source.playback.gate = null
        loaded(episodes[2])
        settle()
        assertEquals(
            listOf("src-${episodes[1].id.value}", "src-${episodes[2].id.value}"),
            fake.loads.map { it.stream.source.id },
        )
    }

    // L6. « Réessayer » with the tracks played.

    @Test
    fun retryKeepsTheTracksChosenDuringPlayback() {
        val version = episodes[1].mediaSources.single()
        // The details asked French audio, no subtitles.
        val koin = getKoin()
        model =
            PlayerViewModel(
                request = PlaybackRequest(episodes[1], TrackSelection(version.id, 1, null)),
                sessions = koin.get(),
                settingsStore = koin.get(),
                readCapabilities = koin.get<DeviceCapabilitiesReader>()::read,
                players = players,
                home = koin.get(),
                updates = koin.get(),
                reportScope = koin.get<PlaybackScope>().scope,
            ).also { it.onScreenStarted() }
        loaded(episodes[1])
        // English and English subtitles during playback, then the network goes.
        model.selectAudio(2)
        model.selectSubtitles(4)
        settle()
        fake.events.tryEmit(PlayerEvent.Failed(PlaybackFailure.Network, "connection lost"))
        waitUntil("the error") { model.state.value.error != null }
        model.retry()
        waitUntil("playing again") { fake.loads.size >= 2 && model.state.value.error == null && fake.playing }
        val again = source.playback.requests.last()
        assertEquals(2, again.audioIndex, "the audio of the details again")
        assertEquals(4, again.subtitleIndex, "the subtitles of the details again")
        assertEquals(2, model.state.value.audioIndex)
        assertEquals(4, model.state.value.subtitleIndex)
    }

    // L12. A quality chosen by hand, from an episode to the next.

    @Test
    fun aQualityChosenStaysForTheNextEpisode() {
        play(episodes[1])
        model.selectQuality(null)
        model.selectQuality(4_000_000)
        waitUntil("the quality") { model.state.value.maxBitrate == 4_000_000 }
        model.playNext()
        loaded(episodes[2])
        assertEquals(
            4_000_000,
            source.playback.requests
                .last()
                .maxBitrate,
        )
        assertTrue(model.state.value.qualityChosen)
    }

    // L3. « Retour » without a network.

    @Test
    fun aStopWithoutANetworkIsKeptAndThePlaybackResumesFromIt() {
        play(film)
        fake.position = 25.minutes
        source.playback.failure = SourceException.Unreachable()
        model.close()
        val stops = getKoin().get<PendingStops>()
        val sessions = getKoin().get<SessionManager>()
        val profile = checkNotNull(sessions.active.value).profile.let { ProfileKey(it.serverId, it.user.id.value) }
        waitUntil("the stop kept") { runBlocking { stops.shown(profile)[film.id]?.position } == 25.minutes }
        // The film again, the network back: from where the device stopped, and the server learns it.
        source.playback.failure = null
        play(film)
        assertEquals(25.minutes, fake.loads.last().start)
        waitUntil("the stop delivered") {
            source.playback.reports.any { (kind, report) -> kind == "stopped" && report.position == 25.minutes }
        }
        waitUntil("nothing waiting") { runBlocking { stops.shown(profile) }.isEmpty() }
    }

    // Improvement 1. The TV in the background.

    @Test
    fun inTheBackgroundTheTvStopsReportingThenReleasesItsPlayerAndStartsAgainWhereItStood() {
        play(film, backgroundRelease = BACKGROUND_RELEASE)
        fake.position = 12.minutes
        model.onScreenStopped()
        settle(1)
        val before = reports.size
        // Paused with the screen stopped: no report every 10 s.
        advance(BACKGROUND_RELEASE - 10.seconds)
        assertEquals(before, reports.size, "$reports")
        assertTrue(!fake.released)
        // A few minutes on: the player goes, the server learns it stopped.
        advance(20.seconds)
        assertTrue(fake.released)
        assertEquals("stopped", reports.last())
        assertEquals(
            12.minutes,
            source.playback.reports
                .last()
                .second.position,
        )
        // Back to the app: the film again, where it stood.
        model.onScreenStarted()
        waitUntil("playing again") { fake.loads.size == 2 }
        assertEquals(12.minutes, fake.loads.last().start)
    }

    @Test
    fun thePhoneKeepsItsPlayerInTheBackground() {
        play(film, backgroundRelease = null)
        model.onScreenStopped()
        advance(BACKGROUND_RELEASE * 2)
        assertTrue(!fake.released)
    }

    // Improvement 3. The screen that may sleep.

    @Test
    fun theScreenStaysOnWhileTheFilmPlaysAndSleepsOnALongPauseOrAnError() {
        play(film)
        assertTrue(model.state.value.keepsScreenOn)
        model.pause()
        advance(PlayerViewModel.LONG_PAUSE - 1.minutes)
        assertTrue(model.state.value.keepsScreenOn, "a short pause")
        advance(2.minutes)
        assertTrue(!model.state.value.keepsScreenOn, "a long pause")
        model.play()
        advance(PlayerViewModel.TICK * 2)
        assertTrue(model.state.value.keepsScreenOn)
        fake.events.tryEmit(PlayerEvent.Failed(PlaybackFailure.Network, "connection lost"))
        waitUntil("the error") { model.state.value.error != null }
        assertTrue(!model.state.value.keepsScreenOn)
    }

    private fun advance(time: Duration) = shadowOf(Looper.getMainLooper()).idleFor(time.toJavaDuration())

    /** Lets every coroutine that can run, run, for [steps] ticks of the player. */
    private fun settle(steps: Int = SETTLE) {
        repeat(steps) {
            advance(PlayerViewModel.TICK)
            Thread.sleep(POLL)
        }
    }

    private fun waitUntil(
        what: String,
        condition: () -> Boolean,
    ) {
        val end = System.currentTimeMillis() + TIMEOUT
        while (System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(POLL)
        }
        val state = if (::model.isInitialized) model.state.value.toString() else "no player"
        throw AssertionError("Still waiting for $what: $state, loads ${fake.loads.size}, reports $reports")
    }

    private companion object {
        const val TIMEOUT = 10_000L
        const val POLL = 10L
        const val SETTLE = 8

        /** Fewer ticks than [PlayerViewModel.RELOAD_RETRY]. */
        const val STEPS_UNDER_A_RETRY = 4

        /** French and English audio (1, 2), French and English subtitles (3, 4). */
        fun version(id: String): MediaSource {
            val streams =
                listOf(
                    MediaStream(0, StreamType.Video, "h264", width = 1920),
                    MediaStream(0, StreamType.Audio, "eac3", language = "fra", isDefault = true, channels = 6),
                    MediaStream(0, StreamType.Audio, "eac3", language = "eng", channels = 6),
                    MediaStream(0, StreamType.Subtitle, "subrip", language = "fra"),
                    MediaStream(0, StreamType.Subtitle, "subrip", language = "eng"),
                )
            return MediaSource(
                id = id,
                name = null,
                container = "mkv",
                sizeBytes = 1_000_000_000,
                streams = streams.mapIndexed { index, stream -> stream.copy(index = index) },
            )
        }
    }
}
