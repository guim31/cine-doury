package fr.guim.cinedoury.tv

import android.os.Looper
import fr.guim.cinedoury.core.data.SessionManager
import fr.guim.cinedoury.core.data.di.dataModule
import fr.guim.cinedoury.core.data.security.TokenCipher
import fr.guim.cinedoury.core.model.ItemId
import fr.guim.cinedoury.core.model.ItemKind
import fr.guim.cinedoury.core.model.MediaItem
import fr.guim.cinedoury.core.model.MediaSource
import fr.guim.cinedoury.core.model.MediaStream
import fr.guim.cinedoury.core.model.PlayMethod
import fr.guim.cinedoury.core.model.PlaybackFailure
import fr.guim.cinedoury.core.model.PlaybackRequest
import fr.guim.cinedoury.core.model.ServerInfo
import fr.guim.cinedoury.core.model.StreamType
import fr.guim.cinedoury.core.playback.AudioLog
import fr.guim.cinedoury.core.playback.DeviceCapabilitiesReader
import fr.guim.cinedoury.core.playback.PlaybackScope
import fr.guim.cinedoury.core.playback.PlayerEvent
import fr.guim.cinedoury.core.playback.VideoPlayerFactory
import fr.guim.cinedoury.core.playback.playbackModule
import fr.guim.cinedoury.core.source.Credentials
import fr.guim.cinedoury.core.source.ServerAddress
import fr.guim.cinedoury.core.source.ServerDiscovery
import fr.guim.cinedoury.core.source.SourceConnector
import fr.guim.cinedoury.core.source.fake.InMemorySource
import fr.guim.cinedoury.feature.player.LivePlayers
import fr.guim.cinedoury.feature.player.PlayerViewModel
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
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/**
 * The audio output that goes away and the picture without sound, through the view model of the player
 * (`SPEC.md` § 4.38): the same stream played again on a new player, without asking the server, twice at
 * most; then the fallback with the audio encoded again, on a new player too; a picture without sound
 * played again, then said on the screen. A missing decoder still falls back at once (L5).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = TV_1080P)
class AudioOutputReplayTest {
    private val film =
        J3Samples.mareesPlayable[0].copy(
            id = ItemId("film"),
            kind = ItemKind.Movie,
            episode = null,
            userData = null,
            mediaSources =
                listOf(
                    MediaSource(
                        id = "src-film",
                        name = null,
                        container = "mkv",
                        sizeBytes = null,
                        streams =
                            listOf(
                                MediaStream(0, StreamType.Video, "h264", width = 1920, frameRate = 25f),
                                MediaStream(1, StreamType.Audio, "eac3", language = "fra", channels = 2),
                            ),
                    ),
                ),
        )

    private val source =
        InMemorySource(
            server = ServerInfo(id = "home", name = "Maison", version = "12.3.0"),
            accounts = mapOf("admin" to "secret"),
            libraries = listOf(J2Samples.series),
            contents = mapOf(J2Samples.series.id to listOf(J3Samples.marees)),
            extras = listOf(film),
        )

    private val players = FakeVideoPlayers(fresh = true)

    /** The player of now: a new one after each loss of the audio output. */
    private val fake get() = players.made.last()
    private val lines = mutableListOf<String>()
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
        AudioLog.sink = { lines += it }
    }

    @After
    fun stop() {
        AudioLog.sink = {}
        stopKoin()
    }

    private fun play(item: MediaItem) {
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
            ).also { it.onScreenStarted() }
        waitUntil("${item.title} playing") {
            val state = model.state.value
            state.stream != null && !state.loading && fake.playing
        }
        fake.duration = 90.minutes
    }

    private fun lost(player: FakeVideoPlayer = fake) {
        player.events.tryEmit(
            PlayerEvent.Failed(
                PlaybackFailure.AudioOutput,
                "ERROR_CODE_AUDIO_TRACK_WRITE_FAILED (5002): AudioTrack write failed: -6",
                StreamType.Audio,
            ),
        )
    }

    @Test
    fun `an audio output that goes away plays the same stream again on a new player`() {
        play(film)
        val first = fake
        val stream = model.state.value.stream
        first.position = 12.minutes
        lost()
        waitUntil("the stream played again") { players.made.size == 2 && fake.loads.size == 1 }
        // The server is not asked again: the file is fine, only the output went.
        assertEquals(1, source.playback.requests.size)
        assertTrue(first.released, "the player whose audio track died is kept")
        assertEquals(1, first.audioWaits, "played again before the output came back")
        val again = fake.loads.single()
        assertSame(stream, again.stream)
        assertEquals(12.minutes, again.start)
        assertEquals(1, again.audioIndex)
        assertNull(model.state.value.error)
        assertEquals(1, model.state.value.audioReplays)
        assertTrue(lines.any { it.startsWith("audio replay 1/2: audio output lost") }, "$lines")
        // What the dead player says no longer counts; what the new one says does.
        first.events.tryEmit(PlayerEvent.Failed(PlaybackFailure.Network, "from the dead player"))
        settle()
        assertNull(model.state.value.error)
        fake.events.tryEmit(PlayerEvent.Failed(PlaybackFailure.Network, "connection lost"))
        waitUntil("the error of the new player") { model.state.value.error != null }
    }

    @Test
    fun `an output that keeps going away falls back with the audio encoded again, on a new player`() {
        play(film)
        lost()
        waitUntil("the first replay") { players.made.size == 2 && fake.loads.size == 1 }
        lost()
        waitUntil("the second replay") { players.made.size == 3 && fake.loads.size == 1 }
        val third = fake
        lost()
        waitUntil("the fallback asked") { source.playback.requests.size == 2 }
        val fallback = source.playback.requests[1]
        assertTrue(!fallback.allowDirect && fallback.copyVideo && !fallback.copyAudio, "$fallback")
        waitUntil("the fallback played on a new player") { players.made.size == 4 && fake.loads.size == 1 }
        assertTrue(third.released)
        assertEquals(
            PlayMethod.Transcode,
            fake.loads
                .single()
                .stream.method,
        )
        assertNull(model.state.value.error)
        assertTrue(lines.any { it.startsWith("audio fallback: transcoding, audio encoded again, on a new player") })
    }

    @Test
    fun `a decoder that is missing still falls back at once, on the same player (L5)`() {
        play(film)
        fake.events.tryEmit(PlayerEvent.Failed(PlaybackFailure.Decoder, "No decoder for audio", StreamType.Audio))
        waitUntil("the fallback asked") { source.playback.requests.size == 2 }
        assertFalse(source.playback.requests[1].copyAudio)
        waitUntil("the fallback played") { fake.loads.size == 2 }
        assertEquals(1, players.made.distinct().size)
        assertEquals(0, model.state.value.audioReplays)
    }

    @Test
    fun `a picture without sound is played again on a new player, then said on the screen`() {
        play(film)
        // The stream carries audio the device plays; none is chosen.
        silent(fake)
        playFor(6.seconds)
        waitUntil("the first replay") { players.made.size == 2 && fake.loads.size == 1 }
        assertTrue(lines.any { "picture without sound" in it && "no audio track chosen" in it }, "$lines")
        silent(fake)
        playFor(6.seconds)
        waitUntil("the second replay") { players.made.size == 3 && fake.loads.size == 1 }
        silent(fake)
        playFor(6.seconds)
        waitUntil("the screen says it") { model.state.value.silent }
        assertEquals(3, players.made.size, "played again past the bound")
        assertTrue(lines.any { it.startsWith("audio silent:") }, "$lines")
        // Sound at last: the notice goes.
        fake.audioSelected = true
        fake.audioRendered = 12
        playFor(1.seconds)
        assertFalse(model.state.value.silent)
    }

    @Test
    fun `sound going out is never silent, and a pause counts for nothing`() {
        play(film)
        fake.audioExpected = true
        fake.audioSelected = true
        fake.audioRendered = 40
        playFor(20.seconds)
        assertEquals(1, players.made.size)
        assertFalse(model.state.value.silent)
        silent(fake)
        fake.playing = false
        repeat(80) { advance(PlayerViewModel.TICK) }
        assertEquals(1, players.made.size)
    }

    private fun silent(player: FakeVideoPlayer) {
        player.audioExpected = true
        player.audioSelected = false
        player.audioRendered = 0
    }

    /** The film plays for [time], one tick of the view model at a time. */
    private fun playFor(time: Duration) {
        repeat((time / PlayerViewModel.TICK).toInt()) {
            val player = fake
            if (player.playing) player.position += PlayerViewModel.TICK
            advance(PlayerViewModel.TICK)
        }
    }

    private fun advance(time: Duration) = shadowOf(Looper.getMainLooper()).idleFor(time.toJavaDuration())

    private fun settle() =
        repeat(SETTLE) {
            advance(PlayerViewModel.TICK)
            Thread.sleep(POLL)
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
        throw AssertionError("Still waiting for $what: $state, players ${players.made.size}, log $lines")
    }

    private companion object {
        const val TIMEOUT = 10_000L
        const val POLL = 10L
        const val SETTLE = 8
    }
}
