package fr.guim.cinedoury.core.data.quick

import fr.guim.cinedoury.core.data.SessionManager
import fr.guim.cinedoury.core.data.UserDataUpdates
import fr.guim.cinedoury.core.data.home.HomeRepository
import fr.guim.cinedoury.core.data.home.ProfileKey
import fr.guim.cinedoury.core.model.ItemId
import fr.guim.cinedoury.core.model.MediaItem
import fr.guim.cinedoury.core.model.QuickOption
import fr.guim.cinedoury.core.model.QuickOptions
import fr.guim.cinedoury.core.model.UserData
import fr.guim.cinedoury.core.source.FailureLog
import fr.guim.cinedoury.core.source.LibrarySource
import fr.guim.cinedoury.core.source.SourceException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.time.Duration

/**
 * The options of the menu of a card that change the item (essai réel 5, `SPEC.md` § 4.23): « vu »,
 * « Retirer de Continuer », favourites. One logic for every screen: the change shows at once (what
 * the server will answer), then the server's answer; the screens follow through [UserDataUpdates],
 * the home through its cache, without loading anything again. A failure puts the data back. The
 * details screen goes the same way for its « vu » and favourite (audit de l'interface, U5).
 *
 * @param scope outlives the screen: the menu closes and the screen may go before the server answers.
 */
class QuickActions(
    private val sessions: SessionManager,
    private val updates: UserDataUpdates,
    private val home: HomeRepository,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    /** The latest data of the items changed here or by the player: the menu reads its labels from it. */
    private val known = mutableMapOf<ItemId, UserData>()

    /** The change asked last for each item, until the server answered it. */
    private val running = mutableMapOf<ItemId, Job>()

    /** « Pas pour moi » given or taken back in this session, by title (F2): the menus read it. */
    private val notForMeTitles = mutableMapOf<ItemId, Boolean>()

    private val notice = MutableStateFlow<NotForMeNotice?>(null)

    /** The last « Pas pour moi », while its « Annuler » shows (F2); null otherwise. */
    val notForMeNotice: StateFlow<NotForMeNotice?> = notice.asStateFlow()

    /**
     * Whether the title of [item] is kept out of « Ce soir » (F2): what this session did, else the
     * rating the item came with (an episode does not carry its series').
     */
    fun isNotForMe(item: MediaItem): Boolean =
        synchronized(notForMeTitles) { notForMeTitles[QuickOptions.notForMeTarget(item)] }
            ?: (current(item).userData?.likes == false)

    /** « Annuler » of the last « Pas pour moi »: the title comes back to « Ce soir ». */
    fun undoNotForMe(): Job? {
        val last = notice.value ?: return null
        notice.value = null
        return notForMe(last.card, excluded = false)
    }

    /** The message of the last « Pas pour moi » went away. */
    fun dismissNotForMe(card: MediaItem? = null) {
        notice.update { current -> if (card == null || current?.card == card) null else current }
    }

    init {
        scope.launch { updates.updates.collect { (id, data) -> synchronized(known) { known[id] = data } } }
    }

    /** [item] with the last data this session knows of it. */
    fun current(item: MediaItem): MediaItem =
        synchronized(known) { known[item.id] }?.let { item.copy(userData = it) } ?: item

    /**
     * Does [option] on [item]. [continueRow]: the row of the home the card is in, when it is
     * « Reprendre »: the item leaves it once removed or watched.
     */
    fun apply(
        item: MediaItem,
        option: QuickOption,
        continueRow: String? = null,
    ): Job? =
        if (option == QuickOption.NotForMe || option == QuickOption.BackInTonight) {
            notForMe(item, excluded = option == QuickOption.NotForMe)
        } else {
            change(item, option, continueRow)
        }

    private fun change(
        item: MediaItem,
        option: QuickOption,
        continueRow: String?,
    ): Job? {
        val source = sessions.active.value?.library ?: return null
        val before = current(item).userData ?: UserData(false, Duration.ZERO, 0, false)
        val expected = QuickOptions.expected(option, before)
        if (expected == before && option !in CHANGES) return null
        // A second gesture on the same item (« vu » pressed twice) stops the first before asking (U5):
        // the answers can no longer come back in the wrong order and leave the first one on screen.
        val previous = synchronized(running) { running[item.id] }
        val job =
            scope.launch {
                previous?.cancelAndJoin()
                publish(item.id, expected, option, continueRow)
                try {
                    publish(item.id, ask(source, item.id, option) ?: return@launch, option, continueRow)
                } catch (error: SourceException) {
                    FailureLog.warn("Quick menu $option on ${item.id.value}", error)
                    publish(item.id, before, option, continueRow = null)
                }
            }
        synchronized(running) { running[item.id] = job }
        job.invokeOnCompletion { synchronized(running) { if (running[item.id] === job) running.remove(item.id) } }
        return job
    }

    /**
     * « Pas pour moi » (F2) on the title of [item]: on the home at once (the mosaic takes another
     * tile), then on the server, for the profile; a failure puts it back. Given, it offers « Annuler »
     * ([notForMeNotice]).
     */
    private fun notForMe(
        item: MediaItem,
        excluded: Boolean,
    ): Job? {
        val active = sessions.active.value ?: return null
        val source = active.library
        val profile = ProfileKey(active.profile.serverId, active.profile.user.id.value)
        val target = QuickOptions.notForMeTarget(item)
        val before = isNotForMe(item)
        val previous = synchronized(running) { running[target] }
        val job =
            scope.launch {
                previous?.cancelAndJoin()
                mark(profile, item, target, excluded)
                try {
                    val data = source.setNotForMe(target, excluded)
                    synchronized(known) { known[target] = data }
                    updates.publish(target, data)
                } catch (error: SourceException) {
                    FailureLog.warn("Quick menu « Pas pour moi » on ${target.value}", error)
                    mark(profile, item, target, before)
                    dismissNotForMe(item)
                }
            }
        notice.value =
            when {
                excluded -> NotForMeNotice(item)
                notice.value?.let { QuickOptions.notForMeTarget(it.card) } == target -> null
                else -> notice.value
            }
        synchronized(running) { running[target] = job }
        job.invokeOnCompletion { synchronized(running) { if (running[target] === job) running.remove(target) } }
        return job
    }

    private suspend fun mark(
        profile: ProfileKey,
        item: MediaItem,
        target: ItemId,
        excluded: Boolean,
    ) {
        synchronized(notForMeTitles) { notForMeTitles[target] = excluded }
        // The card's own data follows when it is the title (a film, a series), as the server will answer.
        val data = synchronized(known) { known[target] } ?: item.userData?.takeIf { target == item.id }
        if (data != null) {
            val expected = data.copy(likes = if (excluded) false else null)
            synchronized(known) { known[target] = expected }
            updates.publish(target, expected)
        }
        home.setNotForMe(profile, item, excluded)
    }

    private suspend fun ask(
        source: LibrarySource,
        item: ItemId,
        option: QuickOption,
    ): UserData? =
        when (option) {
            QuickOption.MarkWatched -> source.setPlayed(item, true)
            QuickOption.MarkUnwatched -> source.setPlayed(item, false)
            QuickOption.RemoveFromContinue -> source.clearProgress(item)
            QuickOption.AddFavorite -> source.setFavorite(item, true)
            QuickOption.RemoveFavorite -> source.setFavorite(item, false)
            else -> null
        }

    private suspend fun publish(
        item: ItemId,
        data: UserData,
        option: QuickOption,
        continueRow: String?,
    ) {
        synchronized(known) { known[item] = data }
        updates.publish(item, data)
        val active = sessions.active.value ?: return
        val profile = ProfileKey(active.profile.serverId, active.profile.user.id.value)
        home.updateUserData(profile, item, data)
        home.updateFavorite(profile, item, data.isFavorite)
        val leaves = option == QuickOption.RemoveFromContinue || option == QuickOption.MarkWatched
        if (continueRow != null && leaves) home.removeFromRow(profile, continueRow, item)
    }

    private companion object {
        val CHANGES =
            setOf(
                QuickOption.MarkWatched,
                QuickOption.MarkUnwatched,
                QuickOption.RemoveFromContinue,
                QuickOption.AddFavorite,
                QuickOption.RemoveFavorite,
            )
    }
}

/** « Pas pour moi » just given on [card] (F2): its message offers « Annuler ». */
data class NotForMeNotice(
    val card: MediaItem,
)
