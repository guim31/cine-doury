package fr.guim.cinedoury.core.playback

import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.test.utils.FakeClock
import androidx.media3.test.utils.robolectric.RobolectricUtil
import androidx.media3.test.utils.robolectric.ShadowMediaCodecConfig
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper
import androidx.test.core.app.ApplicationProvider
import fr.guim.cinedoury.core.model.MediaSource
import fr.guim.cinedoury.core.model.MediaStream
import fr.guim.cinedoury.core.model.PassthroughFormat
import fr.guim.cinedoury.core.model.PlayMethod
import fr.guim.cinedoury.core.model.PlaybackFailure
import fr.guim.cinedoury.core.model.PlaybackStream
import fr.guim.cinedoury.core.model.SilenceWatch
import fr.guim.cinedoury.core.model.StreamType
import fr.guim.cinedoury.core.source.fake.SampleDevices
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.AudioProfileBuilder
import org.robolectric.shadows.ShadowAudioTrack
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * The audio output that goes away, on the real ExoPlayer of the app (Robolectric, fake decoders,
 * `SPEC.md` § 4.38). As on the Shield (Android 11, behind an amplifier): no decoder for E-AC3, only the
 * HDMI output that takes it as it is; the output is unplugged under a track sent as it is, whose next
 * write fails (`DEAD_OBJECT`), and Media3, trying again at once while the output no longer takes
 * E-AC3, gives up. The media are made by the test: E-AC3 sync frames for the amplifier, a WAV for PCM.
 * And the « noisy » Android sends before it takes an output away: the HDMI of a change of mode never
 * pauses the TV, headphones do ([NoisyWatch]).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@androidx.annotation.OptIn(UnstableApi::class)
class AudioOutputLossTest {
    @get:Rule
    val codecs: ShadowMediaCodecConfig = ShadowMediaCodecConfig.withNoDefaultSupportedCodecs()

    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val lines = mutableListOf<String>()
    private val players = mutableListOf<ExoVideoPlayer>()
    private val collecting = CoroutineScope(Dispatchers.Unconfined)

    private val hdmi =
        AudioDeviceInfoBuilder
            .newBuilder()
            .setType(AudioDeviceInfo.TYPE_HDMI)
            .setProfiles(
                listOf(
                    profile(AudioFormat.ENCODING_PCM_16BIT, AudioFormat.CHANNEL_OUT_STEREO),
                    profile(
                        AudioFormat.ENCODING_E_AC3,
                        AudioFormat.CHANNEL_OUT_STEREO,
                        AudioFormat.CHANNEL_OUT_5POINT1,
                    ),
                ),
            ).build()

    @Before
    fun tv() {
        // The capabilities of Media3 read the amplifier's direct profiles only on a TV.
        shadowOf(context.getSystemService(UiModeManager::class.java))
            .setCurrentModeType(Configuration.UI_MODE_TYPE_TELEVISION)
        ShadowAudioTrack.addAllowedNonPcmEncoding(AudioFormat.ENCODING_E_AC3)
        AudioLog.sink = { lines += it }
    }

    @After
    fun release() {
        collecting.cancel()
        players.forEach { it.release() }
        AudioLog.sink = {}
        ShadowAudioTrack.clearAllowedNonPcmEncodings()
        ShadowAudioTrack.clearDirectPlaybackSupportedFormats()
    }

    @Test
    fun `an amplifier output that goes away is the output, and the next stream is heard`() {
        plug(true)
        val drop = mutableListOf<Drop>()
        val player = player { sink -> Drop(sink) { plug(false) }.also { drop += it } }
        val events = events(player)
        player.load(stream(eac3(), "ec3", PlayMethod.DirectPlay), Duration.ZERO, 1, null)
        val exo = player.player as ExoPlayer
        TestPlayerRunHelper.run(exo).untilPlayerError()
        RobolectricUtil.runMainLooperUntil { events.isNotEmpty() }

        // Nothing else, later: the change of tracks while the output went is no missing decoder.
        ShadowLooper.idleMainLooper()
        val failures = events.filterIsInstance<PlayerEvent.Failed>()
        assertEquals(listOf(PlaybackFailure.AudioOutput), failures.map { it.failure }.distinct(), "$failures")
        assertTrue(failures.all { it.track == StreamType.Audio }, "$failures")
        // Media3 reports the decoder it then looked for (-49999), or the dead track with it suppressed.
        assertTrue(
            failures.any { "-49999" in it.detail || "AUDIO_TRACK_WRITE_FAILED" in it.detail },
            "$failures",
        )
        // The log tells it at once: the output that went, the error, how the stream was played.
        assertTrue(lines.any { it == "audio output removed: HDMI" }, "$lines")
        assertTrue(lines.any { it.startsWith("audio error: AudioOutput") && "DirectPlay ec3" in it }, "$lines")
        assertTrue(lines.any { it.startsWith("audio track: passthrough audio/eac3") }, "$lines")

        // The output is back. The fallback of the server (PCM, here a WAV) on the same player has its
        // audio chosen and taken by the output: Media3 keeps nothing of the dead track.
        onPlayback(exo) { plug(true) }
        player.load(stream(wav(), "wav", PlayMethod.Transcode), Duration.ZERO, 1, null)
        heard(player)

        // The same stream played again on a new player, as the view model does: the amplifier takes it.
        val again = player()
        again.load(stream(eac3(), "ec3", PlayMethod.DirectPlay), Duration.ZERO, 1, null)
        heard(again)
        assertTrue(again.snapshot().audio?.passthrough == true)
    }

    @Test
    fun `a stream whose audio neither a decoder nor the amplifier takes is a failure of the decoder (L5)`() {
        // No HDMI output: nothing takes E-AC3, and there is no decoder for it.
        val player = player()
        val events = events(player)
        player.load(stream(eac3(), "ec3", PlayMethod.DirectPlay), Duration.ZERO, 1, null)
        RobolectricUtil.runMainLooperUntil { events.isNotEmpty() }
        val failed = events.first() as PlayerEvent.Failed
        assertEquals(PlaybackFailure.Decoder, failed.failure, failed.detail)
        assertEquals(StreamType.Audio, failed.track)
        // Nothing the device plays: no silence to tell, the fallback deals with it.
        assertTrue(!player.snapshot().audioExpected)
    }

    @Test
    fun `the noisy of a change of mode never pauses the TV, the HDMI going and coming back`() {
        val shadow = shadowOf(audioManager)
        val output = device(AudioDeviceInfo.TYPE_HDMI)
        shadow.addOutputDevice(output, false)
        val exo = playing()

        // Android says « noisy » a second before it unplugs the HDMI of the Shield (Media3 paused at once),
        // then the HDMI goes and comes back.
        becomingNoisy()
        assertTrue(exo.playWhenReady)
        onPlayback(exo) {
            shadow.removeOutputDevice(output, true)
            shadow.addOutputDevice(output, true)
        }
        ShadowLooper.idleMainLooper()

        assertTrue(exo.playWhenReady && exo.playbackState == Player.STATE_READY, "${exo.playbackState}")
        assertTrue(lines.any { it == "audio noisy: TV · outputs HDMI · removed none · ignored" }, "$lines")
    }

    @Test
    fun `headphones that go pause the TV`() {
        val shadow = shadowOf(audioManager)
        shadow.addOutputDevice(device(AudioDeviceInfo.TYPE_HDMI), false)
        shadow.addOutputDevice(device(AudioDeviceInfo.TYPE_WIRED_HEADPHONES), false)
        val exo = playing()

        becomingNoisy()

        assertTrue(!exo.playWhenReady)
        assertTrue(lines.any { it == "audio noisy: TV · outputs HDMI, headphones · removed none · paused" }, "$lines")
    }

    @Test
    fun `Bluetooth headphones already gone when the noisy comes pause the TV, not long gone`() {
        val shadow = shadowOf(audioManager)
        val headphones = device(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        shadow.addOutputDevice(device(AudioDeviceInfo.TYPE_HDMI), false)
        shadow.addOutputDevice(headphones, false)
        // The watches alone, on a clock of the test: the broadcast may come after the output went.
        var now = 0L
        val outputs = AudioOutputWatch(context) { now }.also { it.start() }
        var paused = 0
        val noisy = NoisyWatch(context, outputs, playing = { true }, pause = { paused++ }).also { it.start() }
        try {
            shadow.removeOutputDevice(headphones, true)
            now += 1_000
            becomingNoisy()
            assertEquals(1, paused)
            assertTrue(lines.any { it == "audio noisy: TV · outputs HDMI · removed Bluetooth · paused" }, "$lines")

            // Long gone: the noisy is about another output.
            now += NoisyWatch.RECENT.inWholeMilliseconds
            becomingNoisy()
            assertEquals(1, paused)
            assertTrue(lines.any { it == "audio noisy: TV · outputs HDMI · removed none · ignored" }, "$lines")
        } finally {
            noisy.stop()
            outputs.stop()
        }
    }

    @Test
    fun `every noisy pauses the phone, as before`() {
        shadowOf(context.getSystemService(UiModeManager::class.java))
            .setCurrentModeType(Configuration.UI_MODE_TYPE_NORMAL)
        shadowOf(audioManager).addOutputDevice(device(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER), false)
        val exo = playing()

        becomingNoisy()

        assertTrue(!exo.playWhenReady)
        assertTrue(lines.any { it == "audio noisy: phone · outputs speaker · removed none · paused" }, "$lines")
    }

    @Test
    fun `the rule of the noisy, output by output`() {
        val hdmi = AudioDeviceInfo.TYPE_HDMI
        // The TV: headphones there or just gone pause; nothing else does.
        assertTrue(!NoisyRule.pauses(tv = true, connected = listOf(hdmi), justRemoved = emptyList()))
        assertTrue(!NoisyRule.pauses(tv = true, connected = listOf(hdmi), justRemoved = listOf(hdmi)))
        assertTrue(!NoisyRule.pauses(tv = true, connected = emptyList(), justRemoved = emptyList()))
        assertTrue(!NoisyRule.pauses(tv = true, connected = listOf(AudioDeviceInfo.TYPE_USB_DEVICE), emptyList()))
        for (headphones in listOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_HEARING_AID,
        )) {
            assertTrue(NoisyRule.pauses(tv = true, connected = listOf(hdmi, headphones), emptyList()), "$headphones")
            assertTrue(NoisyRule.pauses(tv = true, connected = listOf(hdmi), listOf(headphones)), "$headphones")
        }
        // The phone: always, the loudspeaker would take over.
        assertTrue(NoisyRule.pauses(tv = false, connected = listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER), emptyList()))
    }

    /**
     * A PCM stream (a WAV) that plays, past its first second, over and over: the fake clock runs on its
     * own while the test waits, and the stream must not end before the broadcast.
     */
    private fun playing(): ExoPlayer {
        val player = player()
        player.load(stream(wav(), "wav", PlayMethod.Transcode), Duration.ZERO, 1, null)
        val exo = player.player as ExoPlayer
        exo.repeatMode = Player.REPEAT_MODE_ONE
        TestPlayerRunHelper.run(exo).untilPositionAtLeast(STEP_MS * 4)
        assertTrue(exo.playWhenReady)
        return exo
    }

    /** What Android sends before it takes an output away. */
    private fun becomingNoisy() {
        context.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        ShadowLooper.idleMainLooper()
    }

    private fun device(type: Int): AudioDeviceInfo = AudioDeviceInfoBuilder.newBuilder().setType(type).build()

    /** The stream plays for a while with its audio chosen and taken, never silent for the watch. */
    private fun heard(player: ExoVideoPlayer) {
        val exo = player.player as ExoPlayer
        val watch = SilenceWatch()
        var silent = false
        var position = 0L
        while (position < HEARD_MS) {
            TestPlayerRunHelper.run(exo).untilPositionAtLeast(position + STEP_MS)
            val snapshot = player.snapshot()
            silent =
                silent ||
                watch.sample(
                    SilenceWatch.Sample(
                        snapshot.position,
                        snapshot.playing,
                        snapshot.audioExpected,
                        snapshot.audioSelected,
                        snapshot.audioRendered,
                    ),
                )
            position = exo.currentPosition
        }
        val snapshot = player.snapshot()
        assertTrue(snapshot.audioExpected && snapshot.audioSelected, "$snapshot")
        assertTrue(snapshot.audioRendered > 0, "$snapshot")
        assertTrue(!silent, "silent for ${watch.silence}")
    }

    private fun player(wrap: (AudioSink) -> AudioSink = { it }) =
        ExoVideoPlayer(
            context,
            SampleDevices.shield,
            PassthroughFormat.entries.toSet(),
            matchFrameRate = false,
            dataSources = DataSources { DefaultDataSource.Factory(context) },
            clock = FakeClock(true),
            wrapAudioSink = wrap,
        ).also { players += it }

    private fun events(player: ExoVideoPlayer): List<PlayerEvent> {
        val events = mutableListOf<PlayerEvent>()
        collecting.launch { player.events.collect { events += it } }
        return events
    }

    private fun stream(
        file: File,
        container: String,
        method: PlayMethod,
    ) = PlaybackStream(
        url = Uri.fromFile(file).toString(),
        method = method,
        reasons = emptySet(),
        playSessionId = null,
        source =
            MediaSource(
                id = "s",
                name = null,
                container = container,
                sizeBytes = file.length(),
                streams = listOf(MediaStream(1, StreamType.Audio, "eac3", channels = 2)),
            ),
        container = container,
        isHls = false,
        subtitles = emptyList(),
        audioIndex = 1,
        subtitleIndex = null,
        maxBitrate = null,
    )

    /** The HDMI output, plugged or not; from the thread of the player when it plays (Media3 checks it). */
    private fun plug(on: Boolean) {
        val shadow = shadowOf(audioManager)
        if (on) {
            for (mask in listOf(AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.CHANNEL_OUT_5POINT1)) {
                ShadowAudioTrack.addDirectPlaybackSupport(
                    AudioFormat
                        .Builder()
                        .setEncoding(AudioFormat.ENCODING_E_AC3)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(mask)
                        .build(),
                    AUDIO_ATTRIBUTES.platformAudioAttributes,
                )
            }
            shadow.addOutputDeviceWithDirectProfiles(hdmi)
        } else {
            ShadowAudioTrack.clearDirectPlaybackSupportedFormats()
            shadow.removeOutputDeviceWithDirectProfiles(hdmi)
        }
    }

    private fun onPlayback(
        exo: ExoPlayer,
        block: () -> Unit,
    ) {
        var done = false
        Handler(exo.playbackLooper).post {
            block()
            done = true
        }
        RobolectricUtil.runMainLooperUntil { done }
    }

    /**
     * What the HDMI output of the Shield does under a track sent as it is: unplugged (with the output,
     * the amplifier's formats go), the next write fails, `DEAD_OBJECT`, which Media3 may try again.
     */
    private class Drop(
        sink: AudioSink,
        private val unplug: () -> Unit,
    ) : ForwardingAudioSink(sink) {
        private var format: Format? = null
        private var written = 0
        private var dropped = false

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
            if (!dropped && current?.sampleMimeType == MimeTypes.AUDIO_E_AC3 && ++written > WRITES_BEFORE_DROP) {
                dropped = true
                unplug()
                throw AudioSink.WriteException(DEAD_OBJECT, current, true)
            }
            return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        }
    }

    /** E-AC3 2.0 at 48 kHz and 384 kb/s, as on the Shield: sync frames of 1 536 bytes, 32 ms each. */
    private fun eac3(): File =
        folder.newFile("film-${players.size}.ec3").apply {
            val frame = ByteArray(EAC3_FRAME_BYTES)
            // Sync word; stream type 0, substream 0, frame size (767 + 1) × 2 bytes.
            frame[0] = 0x0B
            frame[1] = 0x77
            frame[2] = 0x02
            frame[3] = 0xFF.toByte()
            // 48 kHz, six blocks, stereo (acmod 2), no LFE; bsid 16 (E-AC3).
            frame[4] = 0x34
            frame[5] = 0x80.toByte()
            outputStream().buffered().use { out -> repeat(SECONDS * 1000 / EAC3_FRAME_MS) { out.write(frame) } }
        }

    /** A 440 Hz sine, 16 bits, stereo, 48 kHz: the PCM of a stream the server encoded again. */
    private fun wav(): File =
        folder.newFile("film-${players.size}.wav").apply {
            val frames = SAMPLE_RATE * SECONDS
            val data = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until frames) {
                val value = (sin(2 * PI * 440 * i / SAMPLE_RATE) * Short.MAX_VALUE / 4).toInt().toShort()
                data.putShort(value).putShort(value)
            }
            val header =
                ByteBuffer
                    .allocate(44)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .put("RIFF".toByteArray())
                    .putInt(36 + data.capacity())
                    .put("WAVEfmt ".toByteArray())
                    .putInt(16)
                    .putShort(1)
                    .putShort(2)
                    .putInt(SAMPLE_RATE)
                    .putInt(SAMPLE_RATE * 4)
                    .putShort(4)
                    .putShort(16)
                    .put("data".toByteArray())
                    .putInt(data.capacity())
            outputStream().buffered().use {
                it.write(header.array())
                it.write(data.array())
            }
        }

    private fun profile(
        encoding: Int,
        vararg masks: Int,
    ) = AudioProfileBuilder
        .newBuilder()
        .setFormat(encoding)
        .setSamplingRates(intArrayOf(SAMPLE_RATE))
        .setChannelMasks(masks)
        .build()

    private companion object {
        const val SAMPLE_RATE = 48_000
        const val SECONDS = 10
        const val EAC3_FRAME_BYTES = 1536
        const val EAC3_FRAME_MS = 32
        const val WRITES_BEFORE_DROP = 40
        const val HEARD_MS = 6_000L
        const val STEP_MS = 250L

        /** `AudioTrack.ERROR_DEAD_OBJECT`. */
        const val DEAD_OBJECT = -6
    }
}
