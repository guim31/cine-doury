package fr.guim.cinedoury.core.data.playback

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import fr.guim.cinedoury.core.data.home.ProfileKey
import fr.guim.cinedoury.core.model.ItemId
import fr.guim.cinedoury.core.model.MediaItem
import fr.guim.cinedoury.core.model.PlayMethod
import fr.guim.cinedoury.core.model.PlaybackReport
import fr.guim.cinedoury.core.model.UserData
import fr.guim.cinedoury.core.source.FailureLog
import fr.guim.cinedoury.core.source.LibrarySource
import fr.guim.cinedoury.core.source.SourceException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Clock
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * The last report of a playback that did not reach the server (L3, `SPEC.md` § 4.33): « Retour » after
 * 25 min played on the margin of a phone, without a network. It stays on the device (DataStore
 * `pending_stops`), one per item and profile, and leaves again when the server answers: at the next
 * report that arrives, before the home is read again, after a change of network. Until then, the
 * position of the device is the one shown and the one a playback resumes from. A report older than
 * what the server learnt since (watched on another device) is dropped, and so is one of more than
 * [MAX_AGE] days.
 */
class PendingStops(
    private val store: DataStore<Preferences>,
    private val clock: Clock = Clock.systemUTC(),
) {
    /** What the device shows of [item] until the server has it: watched, and where to resume. */
    data class Shown(
        val played: Boolean,
        val position: Duration,
    )

    private data class Entry(
        val report: PlaybackReport,
        val shown: Shown,
        val at: Instant,
    )

    private val delivering = Mutex()

    /** Whether something may wait: false once read empty, until the next [keep]. */
    @Volatile private var maybe = true

    /** One more at each [keep]: an empty reading older than a keep says nothing. */
    private val kept = AtomicLong()

    /** Keeps [report], the last of [item] for [profile], with what the device shows of it meanwhile. */
    suspend fun keep(
        profile: ProfileKey,
        report: PlaybackReport,
        shown: Shown,
    ) {
        // Before the write, for a delivery that reads it at once; after, against one that read before it.
        kept.incrementAndGet()
        maybe = true
        store.edit { it[key(profile, report.item)] = encode(Entry(report, shown, clock.instant())) }
        kept.incrementAndGet()
        maybe = true
        FailureLog.warn("Playback: the last report of ${report.item.value} kept for later, the server did not get it")
    }

    /** A newer report of [item] reached the server: the one kept is no longer wanted. */
    suspend fun forget(
        profile: ProfileKey,
        item: ItemId,
    ) {
        if (!maybe) return
        store.edit { it.remove(key(profile, item)) }
    }

    /** What the device shows of each item of [profile] still waiting. */
    suspend fun shown(profile: ProfileKey): Map<ItemId, Shown> = entries(profile).mapValues { it.value.shown }

    /**
     * Sends what waits for [profile] through [source], one at a time; what the server takes, or no longer
     * wants, is removed. Stops at the first that does not arrive: the network is still away.
     */
    suspend fun deliver(
        profile: ProfileKey,
        source: LibrarySource,
    ) {
        if (!maybe) return
        delivering.withLock {
            val seen = kept.get()
            val waiting = entries(profile)
            if (waiting.isEmpty()) {
                if (store.data
                        .first()
                        .asMap()
                        .isEmpty() && kept.get() == seen
                ) {
                    maybe = false
                }
                return
            }
            for ((item, entry) in waiting) {
                if (!deliver(source, entry)) return
                store.edit { prefs ->
                    // Unless a newer one was kept meanwhile.
                    if (prefs[key(profile, item)] == encode(entry)) prefs.remove(key(profile, item))
                }
            }
        }
    }

    /** True when the report arrived, or is no longer wanted. */
    private suspend fun deliver(
        source: LibrarySource,
        entry: Entry,
    ): Boolean {
        if (entry.at.isBefore(clock.instant().minusSeconds(MAX_AGE_SECONDS))) return true
        return try {
            val lastPlayed = source.item(entry.report.item).userData?.lastPlayed
            // Watched elsewhere since: the server knows better.
            if (lastPlayed == null || !lastPlayed.isAfter(entry.at)) source.playback.reportStopped(entry.report)
            true
        } catch (_: SourceException.NotFound) {
            true
        } catch (_: SourceException) {
            false
        }
    }

    private suspend fun entries(profile: ProfileKey): Map<ItemId, Entry> {
        val prefix = prefix(profile)
        return store.data
            .first()
            .asMap()
            .mapNotNull { (key, value) ->
                val name = key.name
                if (!name.startsWith(prefix)) return@mapNotNull null
                decode(value as? String ?: return@mapNotNull null)?.let { ItemId(name.removePrefix(prefix)) to it }
            }.toMap()
    }

    private fun prefix(profile: ProfileKey) = "stop|${profile.serverId}|${profile.userId}|"

    private fun key(
        profile: ProfileKey,
        item: ItemId,
    ) = stringPreferencesKey(prefix(profile) + item.value)

    companion object {
        const val FILE = "pending_stops"
        const val MAX_AGE_DAYS = 30L
        private const val MAX_AGE_SECONDS = MAX_AGE_DAYS * 24 * 60 * 60
        private const val SEPARATOR = "\t"
        private const val FIELDS = 9

        private fun encode(entry: Entry): String =
            with(entry) {
                listOf(
                    report.item.value,
                    report.sourceId,
                    report.playSessionId.orEmpty(),
                    report.position.inWholeMilliseconds,
                    report.method.name,
                    report.failed,
                    shown.played,
                    shown.position.inWholeMilliseconds,
                    at.toEpochMilli(),
                ).joinToString(SEPARATOR)
            }

        private fun decode(value: String): Entry? {
            val fields = value.split(SEPARATOR)
            if (fields.size != FIELDS) return null
            return runCatching {
                // In the order of [encode].
                val next = fields.iterator()
                Entry(
                    report =
                        PlaybackReport(
                            item = ItemId(next.next()),
                            sourceId = next.next(),
                            playSessionId = next.next().ifEmpty { null },
                            position = next.next().toLong().milliseconds,
                            paused = true,
                            method = PlayMethod.valueOf(next.next()),
                            audioIndex = null,
                            subtitleIndex = null,
                            failed = next.next().toBooleanStrict(),
                        ),
                    shown = Shown(played = next.next().toBooleanStrict(), position = next.next().toLong().milliseconds),
                    at = Instant.ofEpochMilli(next.next().toLong()),
                )
            }.getOrNull()
        }
    }
}

/** This item as the device knows it: its position and « vu » while its last report waits (L3). */
fun MediaItem.withShown(shown: Map<ItemId, PendingStops.Shown>): MediaItem {
    val waiting = shown[id] ?: return this
    val before = userData ?: UserData(false, Duration.ZERO, 0, false)
    return copy(
        userData =
            before.copy(
                played = before.played || waiting.played,
                playbackPosition = waiting.position,
            ),
    )
}
