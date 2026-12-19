package fr.guim.cinedoury.core.playback

import android.media.AudioFormat
import android.media.MediaFormat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * The channels an audio decoder may give (Shield, Android 11: an AAC 5.1 reached the amplifier as
 * two channels). Robolectric for the `MediaFormat` of Android.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DecoderChannelsTest {
    private fun aac51(): MediaFormat = MediaFormat.createAudioFormat("audio/mp4a-latm", 48_000, 6)

    @Test
    fun `below API 32 the decoder is told to keep every channel, with both keys`() {
        val format = aac51()
        DecoderChannels.apply(format, sdk = 30, forceStereo = false)
        assertEquals(8, format.getInteger("max-output-channel-count"))
        assertEquals(8, format.getInteger("aac-max-output-channel_count"))
        assertEquals(6, format.getInteger(MediaFormat.KEY_CHANNEL_COUNT), "the input is left as it is")
    }

    @Test
    fun `the key of API 32 is the one of the platform`() {
        assertEquals(MediaFormat.KEY_MAX_OUTPUT_CHANNEL_COUNT, DecoderChannels.KEY)
    }

    @Test
    fun `from API 32 Media3 asks for every channel itself - nothing is changed`() {
        val format = aac51().apply { setInteger(MediaFormat.KEY_MAX_OUTPUT_CHANNEL_COUNT, 99) }
        DecoderChannels.apply(format, sdk = 32, forceStereo = false)
        assertEquals(99, format.getInteger(MediaFormat.KEY_MAX_OUTPUT_CHANNEL_COUNT))
        assertFalse(format.containsKey("aac-max-output-channel_count"))
    }

    @Test
    fun `forced stereo asks the decoder for two channels on every API`() {
        for (sdk in listOf(30, 31, 32, 35)) {
            val format = aac51().apply { setInteger(MediaFormat.KEY_MAX_OUTPUT_CHANNEL_COUNT, 99) }
            DecoderChannels.apply(format, sdk = sdk, forceStereo = true)
            assertEquals(2, format.getInteger("max-output-channel-count"), "API $sdk")
            assertEquals(2, format.getInteger("aac-max-output-channel_count"), "API $sdk")
        }
    }

    @Test
    fun `the channels of the output are counted from its mask`() {
        assertEquals(6, DecoderChannels.count(AudioFormat.CHANNEL_OUT_5POINT1))
        assertEquals(8, DecoderChannels.count(AudioFormat.CHANNEL_OUT_7POINT1_SURROUND))
        assertEquals(2, DecoderChannels.count(AudioFormat.CHANNEL_OUT_STEREO))
        assertNull(DecoderChannels.count(AudioFormat.CHANNEL_INVALID))
    }
}
