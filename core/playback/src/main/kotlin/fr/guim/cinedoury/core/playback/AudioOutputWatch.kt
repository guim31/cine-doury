package fr.guim.cinedoury.core.playback

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioCapabilities
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The lines of the audio of the player, to read a case without sound with `adb logcat -s CineDoury`
 * (`SPEC.md` § 4.38): each audio output that comes or goes, each audio error and what is done about it,
 * the audio track kept. The buffer of logcat is short on the Shield: each line says the essential.
 */
object AudioLog {
    /** Where the lines go: logcat, silent in JVM tests; a test may read them. */
    @Volatile
    var sink: (String) -> Unit = { line -> runCatching { Log.i(TAG, line) } }

    fun line(text: String) = sink("audio $text")

    private const val TAG = "CineDoury"
}

/**
 * The audio outputs of the device as they come and go (`SPEC.md` § 4.38). The Shield unplugs its HDMI
 * audio output and plugs it again about a second after each change of the mode of the screen: an audio
 * track sent as it is to the amplifier (passthrough) dies with it (Media3 5002, `DEAD_OBJECT`), where a
 * PCM track carries on. The watch remembers when an output last came or went, and [settle] waits for the
 * outputs to stay as they are, and for the amplifier to take [passthrough] again, before the stream is
 * played again.
 */
@OptIn(UnstableApi::class)
internal class AudioOutputWatch(
    private val context: Context,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    private val audioManager: AudioManager? = context.getSystemService(AudioManager::class.java)

    /** When an output last came or went (elapsed realtime, ms); null when none did since the start. */
    @Volatile private var lastChange: Long? = null

    /** The last changes, the newest last: « HDMI removed », for the log. */
    private val changes = ArrayDeque<Pair<Long, String>>()

    /** The outputs removed lately, by type, the newest last: headphones just gone ([NoisyWatch]). */
    private val removed = ArrayDeque<Pair<Long, Int>>()

    /** Android first tells of the outputs there already are: not a change. */
    private var initialSeen = false

    private val callback =
        object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                if (!initialSeen) {
                    initialSeen = true
                    return
                }
                changed("added", addedDevices)
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                changed("removed", removedDevices)
            }
        }

    fun start() {
        runCatching { audioManager?.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper())) }
    }

    fun stop() {
        runCatching { audioManager?.unregisterAudioDeviceCallback(callback) }
    }

    private fun changed(
        what: String,
        devices: Array<out AudioDeviceInfo>,
    ) {
        // Outputs only (an input has the role of a source); a fake device of the tests has no role.
        val outputs = devices.filterNot { it.isSource }
        if (outputs.isEmpty()) return
        val at = now()
        lastChange = at
        val names = outputs.joinToString { kind(it.type) }
        synchronized(changes) {
            changes.addLast(at to "$names $what")
            while (changes.size > KEPT) changes.removeFirst()
            if (what == "removed") {
                outputs.forEach { removed.addLast(at to it.type) }
                while (removed.size > KEPT) removed.removeFirst()
            }
        }
        AudioLog.line("output $what: $names")
    }

    /** The types of the outputs removed in the last [window]. */
    fun removedWithin(window: kotlin.time.Duration): List<Int> {
        val since = now() - window.inWholeMilliseconds
        return synchronized(changes) { removed.filter { (time, _) -> time >= since }.map { it.second } }
    }

    /** « HDMI removed 0.1 s ago, HDMI added 0.07 s ago », the last changes; « no output change » else. */
    fun recent(): String {
        val at = now()
        val kept = synchronized(changes) { changes.toList() }
        if (kept.isEmpty()) return "no output change"
        return kept.joinToString { (time, what) -> "$what ${seconds(at - time)} s ago" }
    }

    /**
     * Waits until no output came or went for [QUIET], and the amplifier takes [passthrough] again (the
     * format it was sent as it is, null for PCM), [MAX_WAIT] at most; what it saw, for the log.
     */
    suspend fun settle(
        passthrough: Format?,
        audioAttributes: AudioAttributes,
    ): String {
        val start = now()
        // Bounded by the looks too: a clock that does not move (tests) never waits forever.
        repeat(LOOKS) {
            val quiet = lastChange?.let { (now() - it).milliseconds >= QUIET } ?: true
            if (quiet && (passthrough == null || takes(passthrough, audioAttributes))) {
                return "output back after ${seconds(now() - start)} s (${recent()})"
            }
            delay(LOOK)
        }
        val taken = passthrough == null || takes(passthrough, audioAttributes)
        return "output not settled after ${seconds(now() - start)} s, " +
            (if (taken) "outputs still changing" else "${passthrough?.sampleMimeType} not taken") +
            " (${recent()})"
    }

    private fun takes(
        format: Format,
        audioAttributes: AudioAttributes,
    ): Boolean =
        runCatching {
            AudioCapabilities
                .getCapabilities(context, audioAttributes, null, emptyList())
                .isPassthroughPlaybackSupported(format, audioAttributes)
        }.getOrDefault(true)

    companion object {
        /** No output came or went for that long: the Shield is done with its HDMI (30 ms between both). */
        val QUIET = 1.seconds

        /** Played again after that long anyway: an amplifier switched off does not come back. */
        val MAX_WAIT = 5.seconds

        private val LOOK = 100.milliseconds
        private val LOOKS = (MAX_WAIT / LOOK).toInt()
        private const val KEPT = 6

        private const val MILLIS_PER_SECOND = 1000.0

        private fun seconds(millis: Long): String = "%.2f".format(java.util.Locale.ROOT, millis / MILLIS_PER_SECOND)

        fun kind(type: Int): String =
            when (type) {
                AudioDeviceInfo.TYPE_HDMI -> "HDMI"
                AudioDeviceInfo.TYPE_HDMI_ARC -> "HDMI ARC"
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth"
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
                AudioDeviceInfo.TYPE_USB_DEVICE -> "USB"
                AudioDeviceInfo.TYPE_USB_HEADSET -> "USB headset"
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "headphones"
                AudioDeviceInfo.TYPE_HEARING_AID -> "hearing aid"
                else -> "output $type"
            }
    }
}
