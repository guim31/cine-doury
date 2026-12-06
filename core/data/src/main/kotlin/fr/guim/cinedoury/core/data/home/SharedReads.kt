package fr.guim.cinedoury.core.data.home

import fr.guim.cinedoury.core.model.LibraryId
import fr.guim.cinedoury.core.model.MediaItem
import fr.guim.cinedoury.core.source.LibrarySource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant

/**
 * [source] for one refresh of the home (audit de l'interface, U2): « Reprendre », « À suivre » and the
 * latest additions are read once, whoever asks. The rows, « Continuer » and the mosaic « Ce soir » read
 * the same lists; the 1.0.6 asked for them two or three times, about eight requests of each refresh.
 * Each list is asked with the largest limit of the home ([HomeRows.LIMIT]) and cut to what is asked:
 * the server sorts them, the first of a longer list are those of a shorter one.
 */
internal class SharedReads(
    private val source: LibrarySource,
) : LibrarySource by source {
    private data class Key(
        val call: String,
        val library: LibraryId?,
        val since: Instant? = null,
    )

    private val mutex = Mutex()
    private val reads = mutableMapOf<Key, CompletableDeferred<List<MediaItem>>>()

    /** How many requests went to the server, by call: what the measures of U2 count. */
    val asked: Map<String, Int> get() = reads.keys.groupingBy { it.call }.eachCount()

    override suspend fun resume(
        library: LibraryId?,
        limit: Int,
    ): List<MediaItem> = once(Key("resume", library), limit) { source.resume(library, it) }

    override suspend fun nextUp(
        library: LibraryId?,
        since: Instant?,
        limit: Int,
    ): List<MediaItem> = once(Key("nextUp", library, since), limit) { source.nextUp(library, since, it) }

    override suspend fun latest(
        library: LibraryId,
        limit: Int,
    ): List<MediaItem> = once(Key("latest", library), limit) { source.latest(library, it) }

    private suspend fun once(
        key: Key,
        limit: Int,
        read: suspend (Int) -> List<MediaItem>,
    ): List<MediaItem> {
        var first = false
        val deferred =
            mutex.withLock {
                reads.getOrPut(key) {
                    first = true
                    CompletableDeferred()
                }
            }
        if (first) {
            try {
                deferred.complete(read(maxOf(limit, HomeRows.LIMIT)))
            } catch (
                @Suppress("TooGenericExceptionCaught") error: Throwable,
            ) {
                // A failure (or a cancellation) reaches every reader of the list, then goes on.
                deferred.completeExceptionally(error)
                throw error
            }
        }
        return deferred.await().take(limit)
    }
}
