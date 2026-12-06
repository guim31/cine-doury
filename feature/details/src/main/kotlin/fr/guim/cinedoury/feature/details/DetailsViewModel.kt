package fr.guim.cinedoury.feature.details

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import fr.guim.cinedoury.core.data.ActiveSession
import fr.guim.cinedoury.core.data.SessionManager
import fr.guim.cinedoury.core.data.UserDataUpdates
import fr.guim.cinedoury.core.data.home.ProfileKey
import fr.guim.cinedoury.core.data.index.LibraryIndex
import fr.guim.cinedoury.core.data.manage.ChangeKind
import fr.guim.cinedoury.core.data.manage.ItemChange
import fr.guim.cinedoury.core.data.manage.ManageUpdates
import fr.guim.cinedoury.core.data.quick.QuickActions
import fr.guim.cinedoury.core.data.tracks.SeriesTracksRepository
import fr.guim.cinedoury.core.model.ItemId
import fr.guim.cinedoury.core.model.ItemKind
import fr.guim.cinedoury.core.model.ManageRights
import fr.guim.cinedoury.core.model.MediaItem
import fr.guim.cinedoury.core.model.MediaSource
import fr.guim.cinedoury.core.model.MetadataRefresh
import fr.guim.cinedoury.core.model.PlaybackPreferences
import fr.guim.cinedoury.core.model.PlaybackRequest
import fr.guim.cinedoury.core.model.QuickOption
import fr.guim.cinedoury.core.model.QuickOptions
import fr.guim.cinedoury.core.model.SeriesTracks
import fr.guim.cinedoury.core.model.SmartPlay
import fr.guim.cinedoury.core.model.TechBadge
import fr.guim.cinedoury.core.model.TechnicalSummary
import fr.guim.cinedoury.core.model.TrackPreselection
import fr.guim.cinedoury.core.model.TrackSelection
import fr.guim.cinedoury.core.model.TrackTraits
import fr.guim.cinedoury.core.model.UserData
import fr.guim.cinedoury.core.model.seriesCard
import fr.guim.cinedoury.core.source.LibrarySource
import fr.guim.cinedoury.core.source.SourceException
import fr.guim.cinedoury.core.ui.Events
import fr.guim.cinedoury.feature.manage.Deletion
import fr.guim.cinedoury.feature.manage.ItemManager
import fr.guim.cinedoury.feature.manage.ManageNotice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.time.Duration

/** A trailer of an item: stored on the server (played like a film), or on the web (opened in its app). */
@Immutable
sealed interface Trailer {
    data class Local(
        val item: MediaItem,
    ) : Trailer

    data class Remote(
        val url: String,
    ) : Trailer
}

/**
 * What a details screen shows (`FONCTIONNALITES.md` § 4). Everything but [item] arrives after the
 * server answered; [item] is first the card that was opened, so that the screen shows at once.
 *
 * @param loaded the server answered with the whole item.
 * @param badges from the local index at once, then from the media sources.
 * @param seasons the seasons of a series, the specials last (U11).
 * @param episodes the episodes of the season shown, in the server's order (the specials that air
 * within it at their place, U11); null while read, or when they could not be read ([episodesError]).
 * @param season the season shown.
 * @param episodesError the seasons or episodes of a series could not be read: the block says so,
 * with « Réessayer » (U7), instead of « Rien à lire ».
 * @param series the series of an episode, for « Aller à la série ».
 * @param saga the collection of a film and its films in release order; for a collection, itself.
 * @param children what a folder holds, once read (fiches vides); null for anything else.
 * @param selection the version and tracks chosen for playback, preset from the profile.
 * @param rights what the profile may manage: the entries of « Gestion » in « ⋯ » (J6).
 * @param deletion the confirmation of a deletion on screen.
 * @param notice what the last management action did, at the bottom of the screen.
 * @param manageError the failure of the last management action, in a dialog.
 */
@Immutable
data class DetailsState(
    val item: MediaItem,
    val loaded: Boolean = false,
    val badges: List<TechBadge> = emptyList(),
    val seasons: List<MediaItem> = emptyList(),
    val episodes: List<MediaItem>? = null,
    val season: ItemId? = null,
    val episodesError: SourceException? = null,
    val smartPlay: SmartPlay? = null,
    val series: MediaItem? = null,
    val saga: MediaItem? = null,
    val sagaItems: List<MediaItem> = emptyList(),
    val children: List<MediaItem>? = null,
    /** The folder holds more than [children]: the screen says it shows the first ones. */
    val childrenCut: Boolean = false,
    val similar: List<MediaItem> = emptyList(),
    val filmography: List<MediaItem> = emptyList(),
    val trailer: Trailer? = null,
    val selection: TrackSelection? = null,
    val error: SourceException? = null,
    val rights: ManageRights = ManageRights.NONE,
    val deletion: Deletion? = null,
    val notice: ManageNotice? = null,
    val manageError: SourceException? = null,
) {
    /** « Supprimer » in « ⋯ »: the right of the profile, and the server's answer for the item. */
    val canDelete: Boolean get() = loaded && rights.canDelete(item)

    /** The version chosen, for the track panel. */
    val source: MediaSource? get() =
        item.mediaSources.firstOrNull { it.id == selection?.sourceId }
            ?: item.mediaSources.firstOrNull()

    /** A series with one season shows its episodes without tabs (`FONCTIONNALITES.md` § 4). */
    val flattened: Boolean get() = seasons.size <= 1

    /** The episodes of the season shown (only that season is read, U2). */
    val shownEpisodes: List<MediaItem> get() = episodes.orEmpty()

    val playable: Boolean get() = item.kind in PLAYABLE

    /**
     * Nothing to play nor to open (fiches vides, U): an empty folder, a series without episodes, an
     * empty collection, a season whose series is unknown. The screen says so, never stays silent, and
     * tells why in « Plus d'infos »: the kind of the item and [childTotal].
     */
    val nothingToPlay: Boolean
        get() =
            loaded &&
                when (item.kind) {
                    ItemKind.Movie, ItemKind.Episode, ItemKind.Video, ItemKind.Person -> false

                    // Known empty: read, without failure, and the server has no episode to play.
                    ItemKind.Series -> episodes?.isEmpty() == true && smartPlay == null && episodesError == null

                    ItemKind.Collection -> saga != null && sagaItems.isEmpty()

                    ItemKind.Folder, ItemKind.Other -> children?.isEmpty() == true

                    ItemKind.Season -> true
                }

    /** How many items the item holds: what was read of a folder, else what the server says. */
    val childTotal: Int get() = children?.size ?: item.childCount ?: 0

    companion object {
        /** What plays at once: a film, an episode, a video. */
        val PLAYABLE: Set<ItemKind> = setOf(ItemKind.Movie, ItemKind.Episode, ItemKind.Video)
    }
}

/** What the details screen asks its view model; a no-op for screenshots. */
@Suppress("TooManyFunctions") // One function per gesture of the screen.
interface DetailsActions {
    fun retry()

    fun toggleWatched(item: MediaItem)

    fun toggleFavorite()

    fun selectSeason(season: ItemId)

    fun selectVersion(sourceId: String)

    fun selectAudio(index: Int)

    fun selectSubtitles(index: Int?)

    /** The request to play the item of the screen: resumed, or [fromStart]. */
    fun playRequest(fromStart: Boolean = false): PlaybackRequest?

    // Management (J6); nothing by default (screenshots).

    fun refresh(mode: MetadataRefresh) {}

    /** Opens the confirmation of the deletion, with the files and their size. */
    fun askDelete() {}

    /** The confirmation said « Supprimer »: a second time for a whole series, then the deletion. */
    fun confirmDelete() {}

    fun cancelDelete() {}

    fun dismissManageError() {}
}

/**
 * A details screen: a film, a series, an episode, a person or a collection (`SPEC.md` § 4.10). It
 * shows the card that was opened at once, with the badges of the local index, then everything the
 * server says. Watched and favourite change on screen at once, then on the server.
 */
@Suppress("TooManyFunctions") // One function per gesture of the screen.
class DetailsViewModel(
    initial: MediaItem,
    private val sessions: SessionManager,
    private val index: LibraryIndex,
    private val updates: UserDataUpdates = UserDataUpdates(),
    private val manager: ItemManager? = null,
    manageUpdates: ManageUpdates? = null,
    season: ItemId? = null,
    private val tracks: SeriesTracksRepository? = null,
    private val quick: QuickActions? = null,
) : ViewModel(),
    DetailsActions {
    private val active: ActiveSession? = sessions.active.value

    /**
     * A season has no details of its own: it opens its series, on it (fiches vides, S). « Ajouts
     * récents » groups new episodes into their season, so the home has season cards. Done here, not
     * in each navigation of the TV and the phone: every way in (cards, mosaic, menu of a card, search)
     * comes through, and « Retour » leaves one screen.
     */
    private val opened: MediaItem = initial.seriesCard()?.takeIf { initial.kind == ItemKind.Season } ?: initial

    // A series opened on one of its seasons (« Aller à la saison », essai réel 5): kept once they load.
    private val local =
        MutableStateFlow(
            DetailsState(
                opened,
                rights = manager?.cachedRights ?: ManageRights.NONE,
                season = if (opened !== initial) initial.id else season,
            ),
        )
    private var preferences = PlaybackPreferences()

    /** The tracks last chosen for the series of an episode (W); null for anything else. */
    private var remembered: SeriesTracks? = null

    val state: StateFlow<DetailsState> = local.asStateFlow()

    /** The server rejected the token: the profile is signed out. */
    val sessionEnded = Events<Unit>()

    /** The item of the screen was deleted: the screen closes (J6). */
    val deleted = Events<Unit>()

    private var noticeJob: Job? = null

    // Before `init`, which starts the series: declared after it, they would be set back to null.
    private var seriesJob: Job? = null
    private var seasonJob: Job? = null

    /** The episodes of each season read on this screen: a tab chosen again shows them at once. */
    private val seasonEpisodes = mutableMapOf<ItemId, List<MediaItem>>()

    init {
        viewModelScope.launch {
            val serverId = active?.profile?.serverId ?: return@launch
            // A series merges all its episodes: off the main thread, the screen is opening (U2).
            val summary = withContext(Dispatchers.Default) { index.summary(serverId, opened) } ?: return@launch
            local.update { if (it.badges.isEmpty()) it.copy(badges = summary.badges(language())) else it }
        }
        // The episodes of a series do not wait for the item, nor for the preferences (U2).
        if (opened.kind == ItemKind.Series) startSeries(opened.id)
        load()
        if (manager != null) {
            viewModelScope.launch {
                optional { manager.rights() }?.let { rights -> local.update { it.copy(rights = rights) } }
            }
        }
        // What management did, here or on another screen (J6).
        manageUpdates?.let { flow -> viewModelScope.launch { flow.updates.collect(::onManaged) } }
        // Back from the player: the position and « vu » it left, at once (`SPEC.md` § 4.11).
        viewModelScope.launch {
            updates.updates.collect { (id, data) ->
                val before = local.value
                local.update { state -> state.withUserData(id) { data }.withPlayAfter(id, data) }
                seasonEpisodes.replaceAll { _, list -> list.map { if (it.id == id) it.copy(userData = data) else it } }
                val series = before.item.takeIf { it.kind == ItemKind.Series } ?: return@collect
                // A season or the series marked (here, or from the menu of a card): the season shown
                // and the main button are read again; a later change of the same kind replaces it.
                val whole = id == before.item.id || before.seasons.any { it.id == id }
                if (whole) reloadSeries(series.id)
            }
        }
    }

    private fun language(): String = preferences.audioLanguage ?: Locale.getDefault().isO3Language

    private fun load() {
        val source = active?.library ?: return
        viewModelScope.launch {
            guarded {
                coroutineScope {
                    val details = async { source.item(local.value.item.id) }
                    val preferences = async { source.playbackPreferences() }
                    this@DetailsViewModel.preferences = preferences.await()
                    val item = unfolded(source, details.await())
                    remembered = remembered(item)
                    local.update { state ->
                        state.copy(
                            item = item,
                            loaded = true,
                            error = null,
                            badges =
                                if (item.mediaSources.isNotEmpty()) {
                                    TechnicalSummary.of(item.mediaSources).badges(language())
                                } else {
                                    state.badges
                                },
                            selection =
                                item.mediaSources.firstOrNull()?.let {
                                    TrackPreselection.choose(
                                        it,
                                        this@DetailsViewModel.preferences,
                                        remembered,
                                    )
                                },
                        )
                    }
                    loadAround(source, item)
                }
            }
        }
    }

    /**
     * A folder that holds one video is that video (fiches vides, T): a library of home videos puts
     * each in its own folder, and the folder alone has nothing to play. Any other folder stays, what
     * it holds in [DetailsState.children], read before the screen counts as loaded.
     */
    private suspend fun unfolded(
        source: LibrarySource,
        item: MediaItem,
    ): MediaItem {
        if (item.kind != ItemKind.Folder && item.kind != ItemKind.Other) return item
        // One more than shown: whether the folder holds more is said, not hidden.
        val read = source.children(item.id, CHILDREN + 1)
        val children = read.take(CHILDREN)
        val video = children.singleOrNull()?.takeIf { it.kind in DetailsState.PLAYABLE }
        if (video != null) return source.item(video.id)
        local.update { it.copy(children = children, childrenCut = read.size > CHILDREN) }
        return item
    }

    /** What surrounds the item: by kind, its episodes, saga, similar titles, trailer, series, works. */
    private suspend fun loadAround(
        source: LibrarySource,
        item: MediaItem,
    ) = coroutineScope {
        when (item.kind) {
            ItemKind.Series -> {
                // Started with the screen; here for a series reached otherwise (a folder that held it).
                if (seriesJob == null) startSeries(item.id)
                launch { similar(source, item) }
                launch { trailer(source, item) }
            }

            ItemKind.Episode -> {
                item.episode?.seriesId?.let { series ->
                    launch {
                        optional { source.item(series) }?.let { found ->
                            local.update { it.copy(series = found) }
                        }
                    }
                }
            }

            ItemKind.Person -> {
                launch {
                    optional { source.filmography(item.id) }?.let { works ->
                        local.update { it.copy(filmography = works) }
                    }
                }
            }

            ItemKind.Collection -> {
                launch {
                    optional { source.collectionItems(item.id) }?.let { items ->
                        local.update { it.copy(saga = item, sagaItems = items) }
                    }
                }
            }

            // What a folder holds came with it; a season without its series has nothing around.
            ItemKind.Folder, ItemKind.Other, ItemKind.Season -> {}

            else -> {
                launch { saga(source, item) }
                launch { similar(source, item) }
                launch { trailer(source, item) }
            }
        }
    }

    /**
     * Reads what a series shows under its hero (U2): its seasons and its main button
     * ([LibrarySource.seriesPlay]) together, then the episodes of the season shown only. The 1.0.6
     * waited for the item and the preferences of the profile, then read every episode of every season,
     * with synopsis and pictures: hundreds of them for an anime.
     */
    private fun startSeries(series: ItemId) {
        val source = active?.library ?: return
        seriesJob?.cancel()
        seriesJob = viewModelScope.launch { guarded { readSeries(source, series) } }
    }

    private suspend fun readSeries(
        source: LibrarySource,
        series: ItemId,
    ) = coroutineScope {
        local.update { it.copy(episodesError = null) }
        // A season asked for (« Aller à la saison », a season card): its episodes right away.
        val preset = local.value.season
        val early = preset?.let { async { failing { source.episodes(series, it) } } }
        val seasons = async { failing { source.seasons(series) } }
        val play = async { failing { source.seriesPlay(series) } }
        val list =
            seasons
                .await()
                .getOrElse {
                    failed(it)
                    return@coroutineScope
                }.specialsLast()
        val smart = play.await().getOrNull()
        val shown =
            preset?.takeIf { id -> list.any { it.id == id } }
                ?: smart?.episode?.seasonShown(list)
                ?: list.firstOrNull { it.episode?.special != true }?.id
                ?: list.firstOrNull()?.id
        local.update { it.copy(seasons = list, season = shown, smartPlay = smart) }
        val episodes =
            (if (shown == preset && early != null) early.await() else failing { source.episodes(series, shown) })
                .getOrElse {
                    failed(it)
                    return@coroutineScope
                }
        shown?.let { seasonEpisodes[it] = episodes }
        local.update { state -> if (state.season == shown) state.copy(episodes = episodes) else state }
        if (smart == null) firstEpisodeButton(source, series, list, shown, episodes)
    }

    /**
     * Nothing next on the server, the series is watched: the main button plays its first episode (as
     * in 1.0.6), that of the first season, read if it is not the one shown.
     */
    private suspend fun firstEpisodeButton(
        source: LibrarySource,
        series: ItemId,
        seasons: List<MediaItem>,
        shown: ItemId?,
        episodes: List<MediaItem>,
    ) {
        val first = seasons.firstOrNull { it.episode?.special != true }?.id ?: shown
        val firstEpisodes =
            if (first == shown) {
                episodes
            } else {
                failing { source.episodes(series, first) }.getOrNull()?.also { read ->
                    first?.let { seasonEpisodes[it] = read }
                }
            }
        local.update { it.copy(smartPlay = it.smartPlay ?: firstEpisodes?.let(::firstOf)) }
    }

    /** The series changed on the server (a season marked): its seasons, button and shown season again. */
    private fun reloadSeries(series: ItemId) {
        seasonEpisodes.clear()
        startSeries(series)
    }

    private fun failed(error: Throwable) {
        local.update { it.copy(episodesError = error as? SourceException) }
    }

    /** A part of a series that may fail: its failure kept for the block (U7), never a silent « nothing ». */
    private suspend fun <T> failing(block: suspend () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (error: SourceException.Unauthorized) {
            throw error
        } catch (error: SourceException) {
            Result.failure(error)
        }

    private suspend fun saga(
        source: LibrarySource,
        item: MediaItem,
    ) {
        val saga = optional { source.collectionsOf(item.id) }?.firstOrNull() ?: return
        val items = optional { source.collectionItems(saga.id) }.orEmpty()
        local.update { it.copy(saga = saga, sagaItems = items) }
    }

    private suspend fun similar(
        source: LibrarySource,
        item: MediaItem,
    ) {
        val similar = optional { source.similar(item.id, SIMILAR) }.orEmpty()
        local.update { it.copy(similar = similar) }
    }

    /** The local trailer first; else the first trailer on the web. */
    private suspend fun trailer(
        source: LibrarySource,
        item: MediaItem,
    ) {
        val trailer =
            (if (item.localTrailerCount > 0) optional { source.localTrailers(item.id) }?.firstOrNull() else null)
                ?.let { Trailer.Local(it) }
                ?: item.remoteTrailers.firstOrNull()?.let { Trailer.Remote(it.url) }
        local.update { it.copy(trailer = trailer) }
    }

    /** « Réessayer »: the item if it failed, the seasons and episodes of a series if they did (U7). */
    override fun retry() {
        val state = local.value
        if (state.error != null || !state.loaded) {
            local.update { it.copy(error = null) }
            load()
        }
        if (state.item.kind == ItemKind.Series && (state.episodesError != null || state.seasons.isEmpty())) {
            startSeries(state.item.id)
        }
    }

    /**
     * Watched or not, through [QuickActions] (U5): on screen at once, then on the server, and on every
     * screen and in the cache of the home, as from the menu of a card; a second press waits for the
     * first. A season or a series: its episodes and the main button are read again once it answered.
     */
    override fun toggleWatched(item: MediaItem) {
        val played = currentData(item.id)?.played == true
        change(item, if (played) QuickOption.MarkUnwatched else QuickOption.MarkWatched) { source ->
            source.setPlayed(item.id, !played)
        }
    }

    override fun toggleFavorite() {
        val item = local.value.item
        val favorite = item.userData?.isFavorite == true
        change(item, if (favorite) QuickOption.RemoveFavorite else QuickOption.AddFavorite) { source ->
            source.setFavorite(item.id, !favorite)
        }
    }

    /** What this screen shows of [id] now: the item, one of its episodes or seasons. */
    private fun currentData(id: ItemId): UserData? {
        val state = local.value
        return (listOf(state.item) + state.episodes.orEmpty() + state.seasons).firstOrNull { it.id == id }?.userData
    }

    private fun change(
        item: MediaItem,
        option: QuickOption,
        ask: suspend (LibrarySource) -> UserData,
    ) {
        val shown =
            local.value.let { state ->
                (state.episodes.orEmpty() + state.seasons).firstOrNull { it.id == item.id }
            }
        val current = (shown ?: item).copy(userData = currentData(item.id) ?: item.userData)
        quick?.let {
            it.apply(current, option)
            return
        }
        // Without the actions of the app (a test of the screen alone): here only.
        val source = active?.library ?: return
        val expected = QuickOptions.expected(option, current.userData ?: UserData(false, Duration.ZERO, 0, false))
        updates.publish(item.id, expected)
        viewModelScope.launch { guarded { updates.publish(item.id, ask(source)) } }
    }

    /** Another tab: its episodes from this screen's memory, else read (only that season, U2). */
    override fun selectSeason(season: ItemId) {
        val known = seasonEpisodes[season]
        local.update { it.copy(season = season, episodes = known, episodesError = null) }
        if (known != null) return
        val source = active?.library ?: return
        val series =
            local.value.item
                .takeIf { it.kind == ItemKind.Series }
                ?.id ?: return
        seasonJob?.cancel()
        seasonJob =
            viewModelScope.launch {
                guarded {
                    val read = failing { source.episodes(series, season) }
                    read.getOrNull()?.let { seasonEpisodes[season] = it }
                    local.update { state ->
                        if (state.season != season) {
                            state
                        } else {
                            state.copy(
                                episodes = read.getOrNull(),
                                episodesError = read.exceptionOrNull() as SourceException?,
                            )
                        }
                    }
                }
            }
    }

    override fun selectVersion(sourceId: String) {
        val source =
            local.value.item.mediaSources
                .firstOrNull { it.id == sourceId } ?: return
        local.update { it.copy(selection = TrackPreselection.choose(source, preferences, remembered)) }
    }

    override fun selectAudio(index: Int) {
        local.update { it.copy(selection = it.selection?.copy(audioIndex = index)) }
        val stream = selectedSource()?.audio?.firstOrNull { it.index == index } ?: return
        rememberForSeries { profile, series -> rememberAudio(profile, series, TrackTraits.of(stream)) }
    }

    override fun selectSubtitles(index: Int?) {
        local.update { it.copy(selection = it.selection?.copy(subtitleIndex = index)) }
        val version = selectedSource() ?: return
        val stream = index?.let { wanted -> version.subtitles.firstOrNull { it.index == wanted } ?: return }
        rememberForSeries { profile, series -> rememberSubtitles(profile, series, stream?.let(TrackTraits::of)) }
    }

    private fun selectedSource(): MediaSource? {
        val state = local.value
        return state.item.mediaSources.firstOrNull { it.id == state.selection?.sourceId }
    }

    /** The tracks of an episode chosen here, before playing, become those of its series (W). */
    private fun rememberForSeries(write: suspend SeriesTracksRepository.(ProfileKey, ItemId) -> Unit) {
        val item = local.value.item
        val series = item.episode?.seriesId?.takeIf { item.kind == ItemKind.Episode } ?: return
        val repository = tracks ?: return
        val profile = active?.let { ProfileKey(it.profile.serverId, it.profile.user.id.value) } ?: return
        viewModelScope.launch { repository.write(profile, series) }
    }

    private suspend fun remembered(item: MediaItem): SeriesTracks? {
        val series = item.episode?.seriesId?.takeIf { item.kind == ItemKind.Episode } ?: return null
        val profile = active?.let { ProfileKey(it.profile.serverId, it.profile.user.id.value) } ?: return null
        return tracks?.get(profile, series)
    }

    override fun playRequest(fromStart: Boolean): PlaybackRequest? {
        val state = local.value
        return when {
            state.item.kind == ItemKind.Series -> {
                state.smartPlay?.let { PlaybackRequest(it.episode, selection = null, resume = it.resume && !fromStart) }
            }

            state.playable -> {
                PlaybackRequest(state.item, state.selection, resume = state.item.progress != null && !fromStart)
            }

            else -> {
                null
            }
        }
    }

    private fun onManaged(change: ItemChange) {
        val state = local.value
        when (change) {
            is ItemChange.Deleted -> {
                if (change.item == state.item.id) return
                // An episode, a season, a film of the saga: gone from the lists at once.
                local.update {
                    it.copy(
                        episodes =
                            it.episodes?.filterNot { e ->
                                e.id in change ||
                                    e.episode?.seasonId?.let(change::contains) == true
                            },
                        seasons = it.seasons.filterNot { s -> s.id in change },
                        sagaItems = it.sagaItems.filterNot { i -> i.id in change },
                        children = it.children?.filterNot { i -> i.id in change },
                        similar = it.similar.filterNot { i -> i.id in change },
                        filmography = it.filmography.filterNot { i -> i.id in change },
                    )
                }
            }

            is ItemChange.Changed -> {
                if (change.item != state.item.id) return
                when (change.kind) {
                    ChangeKind.Identified -> show(ManageNotice.Identified)

                    ChangeKind.Image -> show(ManageNotice.ImageChanged)

                    // A refresh shows its own notice; « vu » shows on the button.
                    ChangeKind.Refreshed, ChangeKind.Watched -> return
                }
                load()
            }
        }
    }

    /** [notice] at the bottom of the screen, for a few seconds. */
    private fun show(notice: ManageNotice) {
        local.update { it.copy(notice = notice) }
        noticeJob?.cancel()
        noticeJob =
            viewModelScope.launch {
                delay(NOTICE_MILLIS)
                local.update { it.copy(notice = null) }
            }
    }

    /** A management action: its failure in a dialog, never a false success. */
    private suspend fun managed(block: suspend (ItemManager) -> Unit): Boolean {
        val manager = manager ?: return false
        return try {
            block(manager)
            true
        } catch (_: SourceException.Unauthorized) {
            sessions.sessionRejected()
            sessionEnded.send(Unit)
            false
        } catch (error: SourceException) {
            local.update { it.copy(manageError = error, deletion = null) }
            false
        }
    }

    /**
     * Asks the server to refresh the item; it does it in the background. The notice says so, then
     * the item is read again a few seconds later, with what the refresh found.
     */
    override fun refresh(mode: MetadataRefresh) {
        val item = local.value.item
        viewModelScope.launch {
            if (!managed { it.refresh(item.id, mode) }) return@launch
            show(ManageNotice.RefreshRequested)
            delay(REFRESH_READ_MILLIS)
            load()
            show(ManageNotice.Refreshed)
        }
    }

    override fun askDelete() {
        val item = local.value.item
        viewModelScope.launch {
            managed { manager ->
                val preview = manager.deletionPreview(item)
                local.update { it.copy(deletion = Deletion(preview)) }
            }
        }
    }

    override fun confirmDelete() {
        val deletion = local.value.deletion ?: return
        if (deletion.running) return
        // A whole series asks twice (`FONCTIONNALITES.md` § 9).
        if (deletion.preview.needsSecondConfirmation && !deletion.second) {
            local.update { it.copy(deletion = deletion.copy(second = true)) }
            return
        }
        local.update { it.copy(deletion = deletion.copy(running = true)) }
        viewModelScope.launch {
            if (managed { it.delete(deletion.preview) }) {
                local.update { it.copy(deletion = null) }
                deleted.send(Unit)
            }
        }
    }

    override fun cancelDelete() = local.update { it.copy(deletion = null) }

    override fun dismissManageError() = local.update { it.copy(manageError = null) }

    private suspend fun guarded(block: suspend () -> Unit) {
        try {
            block()
        } catch (_: SourceException.Unauthorized) {
            sessions.sessionRejected()
            sessionEnded.send(Unit)
        } catch (error: SourceException) {
            local.update { it.copy(error = error) }
        }
    }

    /** A part of the screen that may fail alone: it stays empty. */
    private suspend fun <T> optional(block: suspend () -> T): T? =
        try {
            block()
        } catch (error: SourceException.Unauthorized) {
            throw error
        } catch (_: SourceException) {
            null
        }

    private companion object {
        const val SIMILAR = 12

        /** The most a folder shows: a screen of cards, not a library. */
        const val CHILDREN = 200
        const val NOTICE_MILLIS = 4_000L

        /** How long the server usually takes to refresh one item before it is read again. */
        const val REFRESH_READ_MILLIS = 5_000L
    }
}

/** [change] applied to the user data of [id], wherever it shows: the item, its episodes, its seasons. */
private fun DetailsState.withUserData(
    id: ItemId,
    change: (UserData) -> UserData,
): DetailsState {
    fun MediaItem.changed(): MediaItem =
        if (this.id == id) copy(userData = change(userData ?: UserData(false, Duration.ZERO, 0, false))) else this
    return copy(
        item = item.changed(),
        episodes = episodes?.map { it.changed() },
        seasons = seasons.map { it.changed() },
        smartPlay = smartPlay?.let { it.copy(episode = it.episode.changed()) },
    )
}

/** The specials last (U11): Jellyfin lists them first, as season 0. */
internal fun List<MediaItem>.specialsLast(): List<MediaItem> = sortedBy { it.episode?.special == true }

/**
 * The tab of [this] episode, the main button of a series: its season; for a special that airs within a
 * season (U11), that season, where the server places it.
 */
internal fun MediaItem.seasonShown(seasons: List<MediaItem>): ItemId? {
    val info = episode ?: return null
    val within = info.airsWithin?.let { number -> seasons.firstOrNull { it.episode?.seasonNumber == number }?.id }
    return within ?: info.seasonId?.takeIf { id -> seasons.any { it.id == id } }
}

/** The first episode to play of a season read, when the server has nothing next: not a special. */
private fun firstOf(episodes: List<MediaItem>): SmartPlay? =
    (episodes.firstOrNull { it.episode?.special != true } ?: episodes.firstOrNull())?.let {
        SmartPlay(
            it,
            resume = false,
        )
    }

/**
 * The main button of a series after [id] changed to [data] (back from the player, « vu »), at once,
 * before the server knows it (U2, U4): an episode started is resumed; the episode of the button
 * finished, the next one of the season shown, if any. A season or the series are read again.
 */
internal fun DetailsState.withPlayAfter(
    id: ItemId,
    data: UserData,
): DetailsState {
    if (item.kind != ItemKind.Series) return this
    val changed = episodes.orEmpty().firstOrNull { it.id == id } ?: smartPlay?.episode?.takeIf { it.id == id }
    changed ?: return this
    val episode = changed.copy(userData = data)
    return when {
        !data.played && data.playbackPosition.isPositive() -> {
            copy(smartPlay = SmartPlay(episode, resume = true))
        }

        data.played && smartPlay?.episode?.id == id -> {
            val list = episodes.orEmpty()
            val next = list.drop(list.indexOfFirst { it.id == id } + 1).firstOrNull { it.userData?.played != true }
            if (next != null) copy(smartPlay = SmartPlay(next, resume = false)) else this
        }

        else -> {
            this
        }
    }
}
