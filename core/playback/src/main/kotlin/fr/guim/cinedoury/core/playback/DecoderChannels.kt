package fr.guim.cinedoury.core.playback

import android.media.MediaFormat

/**
 * How many channels an audio decoder may hand to the output (`SPEC.md` § 4.11).
 *
 * The AAC decoder of Android mixes down to stereo unless it is told otherwise. Media3 asks for all
 * channels (`KEY_MAX_OUTPUT_CHANNEL_COUNT`) from API 32 only: on the Shield (Android 11), an AAC 5.1
 * reached the amplifier as two channels in the Dolby Digital Plus the Shield re-encodes (Dolby PLII,
 * no centre). Below API 32 the decoder is told with both keys the platform reads: the one of API 32,
 * and the older one of AAC, read by the OMX and Codec2 decoders of Android 11. Other decoders ignore
 * a key they do not know.
 *
 * « Forcer la stéréo » asks for two channels, on every API: a decoder mixes better than the output.
 */
internal object DecoderChannels {
    /** `MediaFormat.KEY_MAX_OUTPUT_CHANNEL_COUNT`, a constant of API 32. */
    const val KEY = "max-output-channel-count"

    /** The key of the AAC decoders before API 32. */
    const val AAC_KEY = "aac-max-output-channel_count"

    /** 7.1, the most an AAC decoder gives (and in the range of the Codec2 decoders). */
    const val ALL = 8
    const val STEREO = 2

    /** The API from which Media3 sets [KEY] itself (to 99). */
    private const val MEDIA3_SETS_KEY = 32

    /** The limit to give the decoder, or null to leave what Media3 sets. */
    fun limit(
        sdk: Int,
        forceStereo: Boolean,
    ): Int? =
        when {
            forceStereo -> STEREO
            sdk < MEDIA3_SETS_KEY -> ALL
            else -> null
        }

    fun apply(
        format: MediaFormat,
        sdk: Int,
        forceStereo: Boolean,
    ) {
        val limit = limit(sdk, forceStereo) ?: return
        format.setInteger(KEY, limit)
        format.setInteger(AAC_KEY, limit)
    }

    /** The channels of an output channel mask (`AudioFormat.CHANNEL_OUT_*`), or null when unknown. */
    fun count(channelMask: Int): Int? = Integer.bitCount(channelMask).takeIf { it > 0 }
}
