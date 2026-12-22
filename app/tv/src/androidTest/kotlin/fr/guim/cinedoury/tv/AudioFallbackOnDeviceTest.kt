package fr.guim.cinedoury.tv

import android.graphics.SurfaceTexture
import android.util.Log
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import fr.guim.cinedoury.core.model.DeviceCapabilities
import fr.guim.cinedoury.core.model.ItemKind
import fr.guim.cinedoury.core.model.ItemQuery
import fr.guim.cinedoury.core.model.MediaItem
import fr.guim.cinedoury.core.model.PageRequest
import fr.guim.cinedoury.core.model.PlayMethod
import fr.guim.cinedoury.core.model.PlaybackFailure
import fr.guim.cinedoury.core.model.PlaybackFallback
import fr.guim.cinedoury.core.model.PlaybackInfoRequest
import fr.guim.cinedoury.core.model.PlaybackProfiles
import fr.guim.cinedoury.core.model.PlaybackStream
import fr.guim.cinedoury.core.model.SilenceWatch
import fr.guim.cinedoury.core.playback.AudioLog
import fr.guim.cinedoury.core.playback.DeviceCapabilitiesReader
import fr.guim.cinedoury.core.playback.ExoVideoPlayer
import fr.guim.cinedoury.core.playback.PlayerEvent
import fr.guim.cinedoury.core.playback.PlayerSnapshot
import fr.guim.cinedoury.core.source.Credentials
import fr.guim.cinedoury.core.source.LibrarySource
import fr.guim.cinedoury.core.source.ServerAddress
import fr.guim.cinedoury.source.jellyfin.ClientIdentity
import fr.guim.cinedoury.source.jellyfin.JellyfinConnector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The fallback after an audio error is heard, with the audio stack of Android (`SPEC.md` § 4.38), on the
 * emulator of the CI against the test Jellyfin. As on the Shield (1.1.1): the audio output dies under a
 * first stream (`DEAD_OBJECT`, Media3 tries again, then gives up), then the server sends the film
 * « Ressac » (H.264 25 fps, E-AC3 2.0) without direct play and with the audio encoded again, in fMP4 then
 * in MPEG-TS segments. On the same player, then on a new one (what the app does now), an audio track must
 * be chosen and taken by the output, and the picture never move without sound. Made by
 * `ci/emulator-audio.sh`; skipped without the `jellyfinUrl` argument.
 */
@RunWith(AndroidJUnit4::class)
@OptIn(UnstableApi::class)
class AudioFallbackOnDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val url = InstrumentationRegistry.getArguments().getString("jellyfinUrl").orEmpty()

    @Test
    fun aFallbackInFmp4SegmentsAfterAnAudioErrorIsHeard() = fallback(FMP4)

    @Test
    fun aFallbackInTsSegmentsAfterAnAudioErrorIsHeard() = fallback(TS)

    /**
     * The « noisy » Android sends before it takes an output away, at each change of mode on the Shield
     * (C, `SPEC.md` § 4.38): a PCM film (the audio encoded again in AAC) goes on playing on the TV.
     * The broadcast is protected: `ci/emulator-audio.sh` sends it as root when the test says it is ready
     * (`noisy-test ready`), and passes `noisy` only then.
     */
    @Test
    fun aNoisyBroadcastNeverPausesTheTv() =
        runBlocking {
            assumeTrue("jellyfinUrl is not set", url.isNotBlank())
            assumeTrue("noisy is not set", InstrumentationRegistry.getArguments().getString("noisy") == "true")
            val source = source()
            val device = DeviceCapabilitiesReader(context).read()
            val profile = PlaybackProfiles.build(device).copy(transcodeContainer = FMP4)
            val stream =
                source.playback.playbackInfo(
                    PlaybackInfoRequest(film(source, TITLE).id, profile, allowDirect = false, copyAudio = false),
                )
            val lines = mutableListOf<String>()
            val sink = AudioLog.sink
            AudioLog.sink = { line ->
                synchronized(lines) { lines += line }
                sink(line)
            }
            try {
                withContext(Dispatchers.Main) {
                    val player = player(device) { it }
                    player.load(stream, START, stream.audioIndex, null)
                    withTimeout(TIMEOUT) { while (player.snapshot().position < START + 2.seconds) delay(POLL) }
                    Log.i("CineDoury", "noisy-test ready")
                    val noisy =
                        withTimeout(TIMEOUT) {
                            var line: String? = null
                            while (line == null) {
                                delay(POLL)
                                line = synchronized(lines) { lines.firstOrNull { it.startsWith("audio noisy:") } }
                            }
                            line
                        }
                    val at = player.snapshot().position
                    delay(HEARD / 2)
                    val after = player.snapshot()
                    assertTrue(noisy.startsWith("audio noisy: TV") && noisy.endsWith("ignored"), noisy)
                    assertTrue(player.player.playWhenReady, "paused by the noisy: $after")
                    assertTrue(after.position >= at + 2.seconds, "the film did not go on: $at, then $after")
                    player.release()
                }
            } finally {
                AudioLog.sink = sink
                surfaces.forEach { (texture, surface) ->
                    surface.release()
                    texture.release()
                }
            }
        }

    private fun fallback(container: String) =
        runBlocking {
            assumeTrue("jellyfinUrl is not set", url.isNotBlank())
            val source = source()
            val device = DeviceCapabilitiesReader(context).read()
            val built = PlaybackProfiles.build(device)
            val profile =
                if (container ==
                    TS
                ) {
                    PlaybackFallback.tsProfile(built)
                } else {
                    built.copy(transcodeContainer = FMP4)
                }
            // The first stream, played as it is, whose audio output dies.
            val first = source.playback.playbackInfo(PlaybackInfoRequest(film(source, FIRST).id, profile))
            val ressac = film(source, TITLE)
            val fallback =
                source.playback.playbackInfo(
                    PlaybackInfoRequest(ressac.id, profile, allowDirect = false, copyAudio = false),
                )
            assertEquals(PlayMethod.Transcode, fallback.method, "${fallback.reasons}")
            assertEquals(container, fallback.container)
            withContext(Dispatchers.Main) {
                val player = player(device) { Dying(it) }
                player.load(first, Duration.ZERO, null, null)
                val failed =
                    withTimeout(
                        TIMEOUT,
                    ) { player.events.first { it is PlayerEvent.Failed } } as PlayerEvent.Failed
                assertEquals(PlaybackFailure.AudioOutput, failed.failure, failed.detail)
                // On the same player, as the 1.1.1 did.
                heard(player, fallback, "$container on the same player")
                player.release()
                // On a new player, as the app does now.
                val fresh = player(device) { it }
                heard(fresh, fallback, "$container on a new player")
                fresh.release()
                surfaces.forEach { (texture, surface) ->
                    surface.release()
                    texture.release()
                }
            }
        }

    private val surfaces = mutableListOf<Pair<SurfaceTexture, Surface>>()

    private fun player(
        device: DeviceCapabilities,
        wrap: (AudioSink) -> AudioSink,
    ): ExoVideoPlayer {
        val player = ExoVideoPlayer(context, device, emptySet(), matchFrameRate = false, wrapAudioSink = wrap)
        val texture = SurfaceTexture(0)
        val surface = Surface(texture)
        surfaces += texture to surface
        player.player.setVideoSurface(surface)
        return player
    }

    /** [stream] plays [HEARD] of film with an audio track chosen and taken, never silent for the watch. */
    private suspend fun heard(
        player: ExoVideoPlayer,
        stream: PlaybackStream,
        what: String,
    ) {
        val watch = SilenceWatch(SILENT_AFTER)
        var silent = false
        var failure: PlayerEvent? = null
        var last: PlayerSnapshot? = null
        coroutineScope {
            val watcher = launch { player.events.collect { if (it is PlayerEvent.Failed) failure = it } }
            player.load(stream, START, stream.audioIndex, null)
            withTimeout(TIMEOUT) {
                while (failure == null) {
                    delay(POLL)
                    val snapshot = player.snapshot()
                    last = snapshot
                    silent = silent ||
                        watch.sample(
                            SilenceWatch.Sample(
                                snapshot.position,
                                snapshot.playing,
                                snapshot.audioExpected,
                                snapshot.audioSelected,
                                snapshot.audioRendered,
                            ),
                        )
                    if (snapshot.position >= START + HEARD) break
                }
            }
            watcher.cancel()
        }
        val snapshot = checkNotNull(last)
        assertTrue(snapshot.audioExpected, "$what: no audio track the device plays: $snapshot")
        assertTrue(snapshot.audioSelected, "$what: no audio track chosen: $snapshot")
        assertTrue(snapshot.audioRendered > 0, "$what: the output took no audio: $snapshot")
        assertTrue(!silent, "$what: the picture moved ${watch.silence} without sound: $snapshot")
        assertTrue(failure == null, "$what: $failure")
    }

    private suspend fun source(): LibrarySource {
        val connector = JellyfinConnector(ClientIdentity("0.0.0-test", "cine-doury-emulator-audio", "Emulator"))
        val session = connector.signIn(ServerAddress.of(url), Credentials.Password("admin", "cinedoury-test"))
        return connector.open(session)
    }

    private suspend fun film(
        source: LibrarySource,
        title: String,
    ): MediaItem {
        val films = source.libraries().single { it.name == "Films" }.id
        return source.items(ItemQuery(films, setOf(ItemKind.Movie)), PageRequest(limit = 100)).items.single {
            it.title == title
        }
    }

    /**
     * The output under the first stream: after [WRITES] buffers, its writes fail twice, `DEAD_OBJECT`,
     * as on the Shield when its HDMI goes: Media3 tries again once, then gives up (5002).
     */
    private class Dying(
        sink: AudioSink,
    ) : ForwardingAudioSink(sink) {
        private var format: Format? = null
        private var written = 0
        private var failures = 0

        override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
            format = audioSinkConfig.format
            super.configure(audioSinkConfig)
        }

        override fun handleBuffer(
            buffer: ByteBuffer,
            presentationTimeUs: Long,
            encodedAccessUnitCount: Int,
        ): Boolean {
            val current = format
            if (current != null && ++written > WRITES && failures < 2) {
                failures++
                throw AudioSink.WriteException(DEAD_OBJECT, current, true)
            }
            return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        }
    }

    private companion object {
        const val TITLE = "Ressac"
        const val FIRST = "Le Phare"
        const val FMP4 = "mp4"
        const val TS = "ts"
        const val WRITES = 30
        const val DEAD_OBJECT = -6
        val START = 10.seconds
        val HEARD = 8.seconds
        val SILENT_AFTER = 3.seconds
        val TIMEOUT = 90.seconds
        val POLL = 250.milliseconds
    }
}
