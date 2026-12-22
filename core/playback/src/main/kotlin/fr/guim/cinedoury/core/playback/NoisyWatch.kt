package fr.guim.cinedoury.core.playback

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import kotlin.time.Duration.Companion.seconds

/**
 * « The audio is about to become noisy » (`AudioManager.ACTION_AUDIO_BECOMING_NOISY`), decided here
 * rather than by Media3 (`SPEC.md` § 4.38). Android sends it before it takes away an output the sound
 * plays on: headphones unplugged, but also the HDMI of the Shield at each change of the mode of the
 * screen (a second before it unplugs it). Media3 paused on every one: a film whose screen changed its
 * frame rate stayed paused. Now:
 * - headphones that go (wired, USB, Bluetooth, hearing aid) pause, on the TV as on the phone (M2,
 *   improvement 2): the film is not heard in the living room;
 * - on the TV, any other output (HDMI, an amplifier, a speaker) never pauses;
 * - on the phone, every « noisy » pauses, as before: the loudspeaker would take over.
 *
 * Android does not say which output goes: the headphones connected, or removed in the last
 * [RECENT] (the broadcast can come late), say it is them.
 */
@OptIn(UnstableApi::class)
internal class NoisyWatch(
    context: Context,
    private val outputs: AudioOutputWatch,
    private val playing: () -> Boolean,
    private val pause: () -> Unit,
) {
    private val context = context.applicationContext
    private val audioManager: AudioManager? = context.getSystemService(AudioManager::class.java)
    private val tv = runCatching { Util.isTv(context) }.getOrDefault(false)
    private var registered = false

    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context,
                intent: Intent,
            ) {
                if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) noisy()
            }
        }

    // Protected system broadcasts must not specify protection (as Media3's `AudioBecomingNoisyManager`).
    @SuppressLint("UnprotectedReceiver")
    fun start() {
        if (registered) return
        registered =
            runCatching {
                context.registerReceiver(receiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
            }.isSuccess
    }

    fun stop() {
        if (!registered) return
        registered = false
        runCatching { context.unregisterReceiver(receiver) }
    }

    private fun noisy() {
        val connected =
            runCatching {
                audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.map { it.type }
            }.getOrNull().orEmpty()
        val removed = outputs.removedWithin(RECENT)
        val pauses = NoisyRule.pauses(tv = tv, connected = connected, justRemoved = removed)
        val wasPlaying = playing()
        if (pauses && wasPlaying) pause()
        val outcome =
            when {
                !pauses -> "ignored"
                wasPlaying -> "paused"
                else -> "already paused"
            }
        AudioLog.line(
            "noisy: ${if (tv) "TV" else "phone"} · outputs ${connected.names()} · " +
                "removed ${removed.names()} · $outcome",
        )
    }

    private fun List<Int>.names(): String = if (isEmpty()) "none" else joinToString { AudioOutputWatch.kind(it) }

    companion object {
        /** Headphones removed that long before the broadcast are still those it is about. */
        val RECENT = 3.seconds
    }
}

/** Whether a « noisy » pauses ([NoisyWatch]): the rule alone, on the types of `AudioDeviceInfo`. */
internal object NoisyRule {
    fun pauses(
        tv: Boolean,
        connected: List<Int>,
        justRemoved: List<Int>,
    ): Boolean = !tv || (connected + justRemoved).any(::isHeadphones)

    /** An output one listens to alone: the film must not go on in the room without it. */
    fun isHeadphones(type: Int): Boolean = type in HEADPHONES

    private val HEADPHONES =
        setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_HEARING_AID,
            // Bluetooth LE Audio (API 31 and 33), by value: older devices never report them.
            TYPE_BLE_HEADSET,
            TYPE_BLE_SPEAKER,
            TYPE_BLE_BROADCAST,
        )

    private const val TYPE_BLE_HEADSET = 26
    private const val TYPE_BLE_SPEAKER = 27
    private const val TYPE_BLE_BROADCAST = 30
}
