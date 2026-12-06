package fr.guim.cinedoury.core.data.home

import fr.guim.cinedoury.core.data.db.Converters
import fr.guim.cinedoury.core.data.db.HomeCacheDao
import fr.guim.cinedoury.core.data.db.HomeRowConfigEntity
import fr.guim.cinedoury.core.data.db.PreferencesDao
import fr.guim.cinedoury.core.data.db.RailHiddenEntity
import fr.guim.cinedoury.core.data.playback.PendingStops
import fr.guim.cinedoury.core.data.playback.withShown
import fr.guim.cinedoury.core.model.ItemId
import fr.guim.cinedoury.core.model.ItemKind
import fr.guim.cinedoury.core.model.LibraryId
import fr.guim.cinedoury.core.model.MediaItem
import fr.guim.cinedoury.core.model.QuickOptions
import fr.guim.cinedoury.core.model.UserData
import fr.guim.cinedoury.core.source.FailureLog
import fr.guim.cinedoury.core.source.LibrarySource
import fr.guim.cinedoury.core.source.SourceException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import java.time.Clock
import java.time.Instant
import java.time.LocalDate

/**
 * The home of a profile, cache first (`UI.md` principle 2, `SPEC.md` § 4.9): the screens show what
 * Room holds at once, [refresh] asks the server and replaces the cache in one transaction, and Room
 * gives the screens the new rows.
 */
@Suppress("TooManyFunctions") // One function per use of the cache by the screens.
class HomeRepository(
    private val cache: HomeCacheDao,
    private val preferences: PreferencesDao,
    private val clock: Clock = Clock.systemDefaultZone(),
    private val pending: PendingStops? = null,
) {
    /**
     * The rows as the user arranged them; the default home until the first change. A home arranged
     * before the row of the season gets it, unless the user removed it (F1).
     */
    fun layout(profile: ProfileKey): Flow<List<HomeRowConfig>> =
        preferences
            .observeLayout(profile.serverId, profile.userId)
            .map { rows ->
                val removed = rows.any { it.type == SEASONAL_REMOVED }
                HomeLayouts.withSeasonal(rows.mapNotNull { it.toModel() }, removed).ifEmpty { HomeLayouts.DEFAULT }
            }.distinctUntilChanged()

    /**
     * Keeps [rows]. Without the row of the season, a line says it was removed (F1): the home does not
     * add it back the next season. Older versions skip that line (an unknown type).
     */
    suspend fun saveLayout(
        profile: ProfileKey,
        rows: List<HomeRowConfig>,
    ) {
        val entities = rows.mapIndexed { position, row -> row.toEntity(profile, position) }
        val removed =
            HomeRowConfigEntity(
                serverId = profile.serverId,
                userId = profile.userId,
                rowId = SEASONAL_REMOVED,
                position = rows.size,
                type = SEASONAL_REMOVED,
                libraries = "",
                style = CardStyle.Poster.name,
                windowDays = null,
            )
        val seasonal = rows.any { it.type == HomeRowType.Seasonal }
        preferences.replaceLayout(profile.serverId, profile.userId, if (seasonal) entities else entities + removed)
    }

    /** Back to the default home. */
    suspend fun resetLayout(profile: ProfileKey) = preferences.deleteLayout(profile.serverId, profile.userId)

    /** The libraries of the user and their exclusions, from the cache. */
    fun libraries(profile: ProfileKey): Flow<UserLibraries> =
        cache
            .observeLibraries(profile.serverId, profile.userId)
            .map { it.toUserLibraries() }
            .distinctUntilChanged()

    /** The libraries the user took out of the rail. */
    fun railHidden(profile: ProfileKey): Flow<Set<LibraryId>> =
        preferences
            .observeRailHidden(profile.serverId, profile.userId)
            .map { ids -> ids.map(::LibraryId).toSet() }
            .distinctUntilChanged()

    suspend fun setShownInRail(
        profile: ProfileKey,
        library: LibraryId,
        shown: Boolean,
    ) {
        if (shown) {
            preferences.showInRail(profile.serverId, profile.userId, library.value)
        } else {
            preferences.hideInRail(RailHiddenEntity(profile.serverId, profile.userId, library.value))
        }
    }

    /** The cached items of each row, by [HomeRowSpec.key]; converted off the main thread (U10). */
    fun rows(profile: ProfileKey): Flow<Map<String, List<MediaItem>>> =
        cache
            .observeRows(profile.serverId, profile.userId)
            .map { items -> items.groupBy({ it.rowKey }, { it.item.toModel() }) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    /**
     * Reads the libraries, then every row of the layout, and replaces the cache; returns what was
     * read. Fails with a `SourceException` and leaves the cache as it was if the libraries cannot be
     * read, or no row can.
     *
     * A row that fails alone keeps what the cache had for it (audit de l'interface, U3): the 1.0.6
     * wrote nothing as soon as one row failed, and said nothing while the home had rows to show.
     * [HomeRefresh.failed] names those rows. What the user just did (a film finished, « vu ») is put
     * back over the server's answer, which may not know it yet ([updateUserData], U4).
     */
    suspend fun refresh(
        profile: ProfileKey,
        source: LibrarySource,
        tonight: Boolean = false,
    ): HomeRefresh {
        // The last reports that did not reach the server go first (L3): the rows then say where they stand.
        pending?.deliver(profile, source)
        val waiting = pending?.shown(profile).orEmpty()
        val libraries =
            coroutineScope {
                val list = async { source.libraries() }
                val exclusions = async { source.homeExclusions() }
                UserLibraries(list.await(), exclusions.await())
            }
        val specs =
            HomeRows.plan(layout(profile).first(), libraries.libraries, libraries.exclusions, LocalDate.now(clock))
        // « Reprendre », « À suivre » and the latest additions once each, for the rows and the mosaic (U2).
        val shared = SharedReads(source)
        val failures = mutableListOf<SourceException>()
        val read =
            coroutineScope {
                // The mosaic « Ce soir » reads its own sources, whatever rows the home shows (essai réel 5).
                val mosaic =
                    async {
                        if (tonight) {
                            HomeRows.fetchTonight(
                                libraries.libraries,
                                libraries.exclusions,
                                shared,
                            )
                        } else {
                            emptyMap()
                        }
                    }
                specs
                    .map { spec -> async { spec.key to row { HomeRows.fetch(spec, shared, clock) } } }
                    .awaitAll()
                    .toMap() + mosaic.await().mapValues { (_, items) -> Result.success(items) }
            }
        read.values.forEach { result -> result.exceptionOrNull()?.let { failures += it as SourceException } }
        if (read.isNotEmpty() && failures.size == read.size) throw failures.first()
        // Without the mosaic (a refresh from the settings), its sources stay as cached: the home may show it.
        val cached = if (failures.isEmpty() && tonight) emptyMap() else rows(profile).first()
        val kept = if (tonight) emptyMap() else cached.filterKeys { it in HomeRows.TonightKeys.ALL }
        val types = specs.associate { it.key to it.config.type }
        val recent = recentFor(profile)
        val notForMe = notForMeFor(profile)
        val rows =
            read
                .mapValues { (key, result) -> result.getOrNull() ?: cached[key].orEmpty() }
                .plus(kept)
                .mapValues { (key, items) -> items.withRecent(recent, types[key] ?: key.resumeOfMosaic()) }
                // What did not reach the server yet (L3), then what the user just did (U4).
                .mapValues { (_, items) -> items.map { it.withShown(waiting) } }
                // « Pas pour moi » given or taken back lately (F2), the server may not know it yet.
                .withNotForMe(notForMe)
        cache.replaceLibraries(profile.serverId, profile.userId, libraries.toEntities(profile))
        cache.replaceRows(
            profile.serverId,
            profile.userId,
            rows.mapValues { (_, items) -> items.map { it.toEntity(profile) } },
        )
        return HomeRefresh(rows, failed = read.filterValues { it.isFailure }.keys, requests = shared.asked)
    }

    /** One row: its failure kept apart, the others go on (U3); a rejected token stops everything. */
    private suspend fun row(read: suspend () -> List<MediaItem>): Result<List<MediaItem>> =
        try {
            Result.success(read())
        } catch (rejected: SourceException.Unauthorized) {
            throw rejected
        } catch (error: SourceException) {
            FailureLog.warn("Home: a row could not be read, the cached one stays", error)
            Result.failure(error)
        }

    /**
     * What the user did lately, by item, kept [RECENT] (U4). The player sends its last report in the
     * background and the home reads the server as soon as it shows again: the answer may come before
     * the report, with the film still in « Reprendre » at its old place.
     */
    private val recent = mutableMapOf<Pair<ProfileKey, ItemId>, Pair<UserData, Instant>>()

    /** When the user last changed an item shown by the home: a refresh is worth it then, whenever (U2). */
    @Volatile
    var changedAt: Instant? = null
        private set

    private fun recentFor(profile: ProfileKey): Map<ItemId, UserData> {
        val now = clock.instant()
        return synchronized(recent) {
            recent.entries.removeAll { (_, value) -> value.second < now.minus(RECENT) }
            recent.filterKeys { it.first == profile }.entries.associate { (key, value) -> key.second to value.first }
        }
    }

    /**
     * What the user did with [item] (`SPEC.md` § 4.11): the position and « vu » at the end of
     * playback reach the cards of the home at once, before the next refresh, and stay over the
     * server's answer until it knows them (U4).
     */
    suspend fun updateUserData(
        profile: ProfileKey,
        item: ItemId,
        data: UserData,
    ) {
        synchronized(recent) { recent[profile to item] = data to clock.instant() }
        changedAt = clock.instant()
        cache.updateUserData(
            serverId = profile.serverId,
            userId = profile.userId,
            itemId = item.value,
            played = data.played,
            positionMs = data.playbackPosition.inWholeMilliseconds,
            playCount = data.playCount,
            lastPlayed = data.lastPlayed?.toEpochMilli(),
        )
    }

    /** A favourite added or removed (essai réel 5), on the cards of the home at once. */
    suspend fun updateFavorite(
        profile: ProfileKey,
        item: ItemId,
        favorite: Boolean,
    ) {
        synchronized(recent) {
            recent[profile to item]?.let { (data, at) ->
                recent[profile to item] = data.copy(isFavorite = favorite) to at
            }
        }
        cache.updateFavorite(profile.serverId, profile.userId, item.value, favorite)
    }

    /**
     * « Pas pour moi » on [card] given ([excluded]) or taken back (F2), on the home at once: the
     * rating of its title ([QuickOptions.notForMeTarget]: the series of an episode) on the cached
     * cards, and the title in, or out of, the titles the mosaic leaves out. Kept over the server's
     * answer for a while, like [updateUserData].
     */
    suspend fun setNotForMe(
        profile: ProfileKey,
        card: MediaItem,
        excluded: Boolean,
    ) {
        val target = QuickOptions.notForMeTarget(card)
        val title = card.notForMeTitle(target, excluded)
        synchronized(notForMe) { notForMe[profile to target] = NotForMe(excluded, title, clock.instant()) }
        changedAt = clock.instant()
        cache.updateLikes(profile.serverId, profile.userId, target.value, title.userData?.likes)
        val row = HomeRows.TonightKeys.NOT_FOR_ME
        if (excluded) {
            cache.addToRow(profile.serverId, profile.userId, row, title.toEntity(profile))
        } else {
            cache.removeFromRow(profile.serverId, profile.userId, row, target.value)
        }
    }

    /** « Pas pour moi » given or taken back lately, by title (F2). */
    private val notForMe = mutableMapOf<Pair<ProfileKey, ItemId>, NotForMe>()

    private fun notForMeFor(profile: ProfileKey): Map<ItemId, NotForMe> {
        val now = clock.instant()
        return synchronized(notForMe) {
            notForMe.entries.removeAll { (_, value) -> value.at < now.minus(RECENT) }
            notForMe.filterKeys { it.first == profile }.entries.associate { (key, value) -> key.second to value }
        }
    }

    /** Takes [item] out of the row [rowKey] of the home, until the next refresh says otherwise. */
    suspend fun removeFromRow(
        profile: ProfileKey,
        rowKey: String,
        item: ItemId,
    ) = cache.removeFromRow(profile.serverId, profile.userId, rowKey, item.value)

    /** Forgets [items], deleted on the server, from the rows of every profile of the server (J6). */
    suspend fun forget(
        serverId: String,
        items: Collection<ItemId>,
    ) {
        items.forEach { cache.forgetItem(serverId, it.value) }
    }

    /** Forgets the cache of a profile (signed out), or of every profile of a server. */
    suspend fun clear(
        serverId: String,
        userId: String?,
    ) {
        cache.clear(serverId, userId)
        if (userId == null) preferences.clearServer(serverId)
    }
}

/**
 * What a refresh of the home read: the rows written, those that failed and kept the cache's (U3), and
 * how many requests each list of the server took (U2, for the measures).
 */
data class HomeRefresh(
    val rows: Map<String, List<MediaItem>>,
    val failed: Set<String> = emptySet(),
    val requests: Map<String, Int> = emptyMap(),
)

/** The line of a stored layout that says the row of the season was removed (F1): not a type of row. */
private const val SEASONAL_REMOVED = "SeasonalRemoved"

/** « Pas pour moi » given or taken back (F2): [title] is the title as the mosaic leaves it out. */
private data class NotForMe(
    val excluded: Boolean,
    val title: MediaItem,
    val at: Instant,
)

/**
 * The title « Pas pour moi » applies to, from the card it was chosen on (F2): the card itself, or its
 * series, of which an episode knows the id and the title only (enough for the list of the mosaic).
 */
private fun MediaItem.notForMeTitle(
    target: ItemId,
    excluded: Boolean,
): MediaItem {
    val likes = if (excluded) false else null
    if (target ==
        id
    ) {
        return copy(
            userData = (userData ?: UserData(false, kotlin.time.Duration.ZERO, 0, false)).copy(likes = likes),
        )
    }
    return MediaItem(
        id = target,
        kind = ItemKind.Series,
        title = episode?.seriesTitle ?: title,
        userData = UserData(false, kotlin.time.Duration.ZERO, 0, false, likes = likes),
    )
}

/**
 * [notForMe] over the rows read: the cards of these titles carry the rating the user just gave, and the
 * titles the mosaic leaves out are those the user just took out, and not those just put back.
 */
private fun Map<String, List<MediaItem>>.withNotForMe(notForMe: Map<ItemId, NotForMe>): Map<String, List<MediaItem>> {
    if (notForMe.isEmpty()) return this
    val key = HomeRows.TonightKeys.NOT_FOR_ME
    val rated =
        mapValues { (_, items) ->
            items.map { item ->
                val mine = notForMe[item.id] ?: return@map item
                item.copy(userData = item.userData?.copy(likes = if (mine.excluded) false else null))
            }
        }
    val current = this[key].orEmpty()
    val out = notForMe.filterValues { it.excluded }.values.map { it.title }
    val kept = (current + out).distinctBy { it.id }.filterNot { notForMe[it.id]?.excluded == false }
    return rated + (key to kept)
}

/** How long what the user did stays over the server's answer (U4): the last report has long arrived. */
private val RECENT: java.time.Duration = java.time.Duration.ofMinutes(10)

/** The mosaic's « Reprendre » behaves like the row; its other sources like any row. */
private fun String.resumeOfMosaic(): HomeRowType? =
    if (this == HomeRows.TonightKeys.RESUME) HomeRowType.Resume else null

/**
 * [recent] over the server's items, where the server does not know it yet (its last playback is
 * older): the data shown is the user's, and a film finished or taken back to the start leaves a row of
 * playbacks in progress (« Reprendre »; « Continuer » keeps the next episodes, at the start).
 */
internal fun List<MediaItem>.withRecent(
    recent: Map<ItemId, UserData>,
    type: HomeRowType?,
): List<MediaItem> {
    if (recent.isEmpty()) return this
    return mapNotNull { item ->
        val mine = recent[item.id] ?: return@mapNotNull item
        val server = item.userData
        if (server != null && server.knows(mine)) {
            return@mapNotNull item.copy(userData = server.copy(isFavorite = mine.isFavorite))
        }
        val gone =
            when (type) {
                HomeRowType.Resume -> mine.played || !mine.playbackPosition.isPositive()
                HomeRowType.Continue -> mine.played
                else -> false
            }
        if (gone) null else item.copy(userData = mine)
    }
}

/** The server played the item since [mine] was written: its data is the newer. */
private fun UserData.knows(mine: UserData): Boolean {
    val theirs = lastPlayed ?: return false
    val ours = mine.lastPlayed ?: return false
    return ours <= theirs
}

private fun HomeRowConfig.toEntity(
    profile: ProfileKey,
    position: Int,
) = HomeRowConfigEntity(
    serverId = profile.serverId,
    userId = profile.userId,
    rowId = id,
    position = position,
    type = type.name,
    libraries = libraries.joinToString(Converters.SEPARATOR) { it.value },
    style = style.name,
    windowDays = windowDays,
)

private fun HomeRowConfigEntity.toModel(): HomeRowConfig? {
    val type = HomeRowType.entries.firstOrNull { it.name == type } ?: return null
    return HomeRowConfig(
        id = rowId,
        type = type,
        libraries =
            libraries
                .split(Converters.SEPARATOR)
                .filter { it.isNotEmpty() }
                .map(::LibraryId)
                .toSet(),
        style = CardStyle.entries.firstOrNull { it.name == style } ?: type.defaultStyle,
        windowDays = windowDays,
    )
}
