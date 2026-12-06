package fr.guim.cinedoury.core.playback

import fr.guim.cinedoury.core.model.PlaybackReport
import fr.guim.cinedoury.core.source.PlaybackSource
import fr.guim.cinedoury.core.source.SourceException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The reports of the player to the server (`SPEC.md` § 4.11): « started » once, « progress » every
 * 10 s, at each pause or resume and after each jump (the 10 s start again from there), « stopped »
 * at the end. They leave in order, one at a time; a failure is ignored (playback never waits for
 * the server), and the next report carries the position anyway.
 *
 * A « stopped » that does not arrive is handed to the `lost` of [stop] (L3): the device keeps it for
 * later. Each report that arrives is told to [delivered] (the stopped one with it): what was kept may
 * leave then.
 *
 * @param scope where the reports run: it must outlive the screen, for « stopped » to leave.
 * @param snapshot where playback is now, read on the thread of [scope].
 */
class PlaybackReporter(
    private val source: PlaybackSource,
    private val scope: CoroutineScope,
    private val interval: Duration = INTERVAL,
    private val delivered: (suspend (stopped: PlaybackReport?) -> Unit)? = null,
    private val snapshot: () -> PlaybackReport,
) {
    private enum class Kind { Start, Progress, Stopped }

    private class Report(
        val kind: Kind,
        val report: PlaybackReport,
        val lost: (suspend () -> Unit)? = null,
    )

    private val queue = Channel<Report>(Channel.UNLIMITED)
    private var ticker: Job? = null
    private var started = false
    private var stopped = false

    init {
        scope.launch {
            for (report in queue) send(report)
        }
    }

    private suspend fun send(sent: Report) {
        val report = sent.report
        try {
            when (sent.kind) {
                Kind.Start -> source.reportStart(report)
                Kind.Progress -> source.reportProgress(report)
                Kind.Stopped -> source.reportStopped(report)
            }
        } catch (_: SourceException.Unauthorized) {
            // The profile is signed out: nothing to keep for a token that no longer works.
            return
        } catch (_: SourceException) {
            // The server will have the next report; playback goes on. The last one is kept (L3).
            sent.lost?.invoke()
            return
        }
        delivered?.invoke(report.takeIf { sent.kind == Kind.Stopped })
    }

    /** Playback began (or began again on a new stream, after a change of quality or a fallback). */
    fun start() {
        if (stopped) return
        started = true
        queue.trySend(Report(Kind.Start, snapshot()))
        restartTicker()
    }

    /** A pause, a resume, a jump: the position now, and the 10 s from now. */
    fun progress() {
        if (!started || stopped) return
        queue.trySend(Report(Kind.Progress, snapshot()))
        restartTicker()
    }

    /** No report every 10 s until the next [progress] (a pause with the screen stopped, improvement 1). */
    fun hold() {
        ticker?.cancel()
    }

    /** Playback ended: the last report, then nothing; [lost] runs if the server does not get it (L3). */
    fun stop(
        final: PlaybackReport = snapshot(),
        lost: (suspend () -> Unit)? = null,
    ) {
        if (stopped) return
        stopped = true
        ticker?.cancel()
        if (started) queue.trySend(Report(Kind.Stopped, final, lost))
        queue.close()
    }

    /** The stream is about to change (quality, fallback): « stopped » for this one, the next starts anew. */
    fun restart(final: PlaybackReport = snapshot()) {
        if (!started || stopped) return
        ticker?.cancel()
        queue.trySend(Report(Kind.Stopped, final))
        started = false
    }

    private fun restartTicker() {
        ticker?.cancel()
        ticker =
            scope.launch {
                while (isActive) {
                    delay(interval)
                    queue.trySend(Report(Kind.Progress, snapshot()))
                }
            }
    }

    companion object {
        val INTERVAL = 10.seconds
    }
}
