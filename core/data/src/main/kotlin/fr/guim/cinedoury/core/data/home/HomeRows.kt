package fr.guim.cinedoury.core.data.home

import fr.guim.cinedoury.core.model.HomeExclusions
import fr.guim.cinedoury.core.model.ItemFilters
import fr.guim.cinedoury.core.model.ItemKind
import fr.guim.cinedoury.core.model.ItemQuery
import fr.guim.cinedoury.core.model.ItemSort
import fr.guim.cinedoury.core.model.Library
import fr.guim.cinedoury.core.model.LibraryId
import fr.guim.cinedoury.core.model.LibraryKind
import fr.guim.cinedoury.core.model.MAX_IDS
import fr.guim.cinedoury.core.model.MediaItem
import fr.guim.cinedoury.core.model.PageRequest
import fr.guim.cinedoury.core.model.SortField
import fr.guim.cinedoury.core.model.WatchStatus
import fr.guim.cinedoury.core.source.LibrarySource
import fr.guim.cinedoury.core.source.SourceException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * A row as the home shows it: a [HomeRowConfig] over the libraries it draws from. « Ajouts
 * récents » gives one row per library, the others one row for all their libraries.
 *
 * @param key stable: the cache and the focus memory of the row hang on it.
 * @param library the library of a row per library.
 * @param scope the libraries the row reads.
 * @param wholeServer the row reads the server at once: no library is left out of it.
 * @param season the season of the row of the season (F1).
 */
data class HomeRowSpec(
    val key: String,
    val config: HomeRowConfig,
    val library: Library?,
    val scope: List<Library>,
    val wholeServer: Boolean,
    val season: HomeSeason? = null,
)

/** Turns the layout into the rows to show, and reads each row from the source (`SPEC.md` § 4.9). */
object HomeRows {
    /** Items per row: enough to scroll, few enough to answer fast. */
    const val LIMIT = 24

    /** The fewest titles a row of the season shows (F1): fewer, and it does not show at all. */
    const val SEASONAL_MIN = 4

    /** The most titles a row of the season shows (F1). */
    const val SEASONAL_LIMIT = 20

    /**
     * The rows of [layout] for the [libraries] of the user. The libraries excluded from the home on
     * the server never appear; those excluded from « Ajouts récents » get no row of their own. The
     * row of the season (F1) is there only on the days of a season ([today]; none without a date).
     */
    fun plan(
        layout: List<HomeRowConfig>,
        libraries: List<Library>,
        exclusions: HomeExclusions,
        today: LocalDate? = null,
    ): List<HomeRowSpec> =
        layout.flatMap { config ->
            val eligible = eligible(config.type, libraries, exclusions)
            val scope = if (config.libraries.isEmpty()) eligible else eligible.filter { it.id in config.libraries }
            val season = today?.let(HomeSeasons::on)
            when {
                scope.isEmpty() -> {
                    emptyList()
                }

                config.type == HomeRowType.Seasonal -> {
                    if (season == null) {
                        emptyList()
                    } else {
                        val whole = config.libraries.isEmpty() && exclusions.fromHome.isEmpty()
                        listOf(HomeRowSpec("${config.id}:${season.id}", config, null, scope, whole, season))
                    }
                }

                config.type == HomeRowType.Latest -> {
                    scope.filter { it.id !in exclusions.fromLatest }.map { library ->
                        HomeRowSpec(
                            "${config.id}:${library.id.value}",
                            config,
                            library,
                            listOf(library),
                            wholeServer = false,
                        )
                    }
                }

                else -> {
                    // Libraries of other kinds hold nothing for this row: only exclusions matter.
                    val whole = config.libraries.isEmpty() && exclusions.fromHome.isEmpty()
                    listOf(HomeRowSpec(config.id, config, null, scope, whole))
                }
            }
        }

    /** The libraries a row of [type] can draw from: the kinds that hold its items, not excluded. */
    fun eligible(
        type: HomeRowType,
        libraries: List<Library>,
        exclusions: HomeExclusions,
    ): List<Library> = libraries.filter { it.id !in exclusions.fromHome && it.kind in type.kinds }

    private val HomeRowType.kinds: Set<LibraryKind>
        get() =
            when (this) {
                HomeRowType.NextUp -> {
                    setOf(LibraryKind.Shows, LibraryKind.Mixed)
                }

                HomeRowType.RecentlyReleased, HomeRowType.Seasonal -> {
                    setOf(LibraryKind.Movies, LibraryKind.Shows, LibraryKind.Mixed)
                }

                HomeRowType.Resume, HomeRowType.Latest, HomeRowType.Continue -> {
                    setOf(LibraryKind.Movies, LibraryKind.Shows, LibraryKind.HomeVideos, LibraryKind.Mixed)
                }
            }

    /** The items of [row], read from [source]; a row over several libraries merges their answers. */
    suspend fun fetch(
        row: HomeRowSpec,
        source: LibrarySource,
        clock: Clock = Clock.systemDefaultZone(),
    ): List<MediaItem> =
        when (row.config.type) {
            HomeRowType.Resume -> {
                perLibrary(row) { source.resume(it, LIMIT) }
                    .sortedByDescending { it.userData?.lastPlayed ?: Instant.EPOCH }
            }

            HomeRowType.NextUp -> {
                val since = row.config.windowDays?.let { clock.instant().minus(it.toLong(), ChronoUnit.DAYS) }
                perLibrary(row) { source.nextUp(it, since, LIMIT) }
            }

            HomeRowType.Continue -> {
                val since = row.config.windowDays?.let { clock.instant().minus(it.toLong(), ChronoUnit.DAYS) }
                val resume =
                    perLibrary(row) { source.resume(it, LIMIT) }
                        .sortedByDescending { it.userData?.lastPlayed ?: Instant.EPOCH }
                (resume + perLibrary(row) { source.nextUp(it, since, LIMIT) }).distinctBy { it.id }
            }

            HomeRowType.Latest -> {
                source.latest(checkNotNull(row.library).id, LIMIT)
            }

            HomeRowType.RecentlyReleased -> {
                val today = LocalDate.now(clock)
                perLibrary(row) { library ->
                    val query =
                        ItemQuery(library, RELEASED_KINDS, ItemSort(SortField.ReleaseDate), releasedBefore = today)
                    source.items(query, PageRequest(limit = LIMIT)).items
                }.sortedByDescending { it.premiereDate ?: LocalDate.MIN }
            }

            HomeRowType.Seasonal -> {
                seasonal(row, source)
            }
        }.take(LIMIT)

    /**
     * The row of the season (F1): the films and series tagged for it, unwatched first, then by rating;
     * [SEASONAL_LIMIT] at most, and nothing under [SEASONAL_MIN]. The server answers with the rights of
     * the profile (a child profile sees what it may see); the watched ones are read only when the
     * unwatched do not fill the row.
     */
    private suspend fun seasonal(
        row: HomeRowSpec,
        source: LibrarySource,
    ): List<MediaItem> {
        val season = row.season ?: return emptyList()
        val byRating = compareByDescending<MediaItem> { it.communityRating ?: 0f }

        suspend fun read(
            watch: WatchStatus,
            limit: Int,
        ): List<MediaItem> =
            perLibrary(row) { library ->
                val query =
                    ItemQuery(
                        library,
                        RELEASED_KINDS,
                        ItemSort(SortField.Rating),
                        ItemFilters(watch = watch, tags = season.tags),
                    )
                source.items(query, PageRequest(limit = limit)).items
            }.sortedWith(byRating).take(limit)
        val unwatched = read(WatchStatus.Unwatched, SEASONAL_LIMIT)
        val missing = SEASONAL_LIMIT - unwatched.size
        val watched = if (missing > 0) read(WatchStatus.Watched, missing) else emptyList()
        val items = (unwatched + watched).distinctBy { it.id }
        return if (items.size < SEASONAL_MIN) emptyList() else items
    }

    private val RELEASED_KINDS = setOf(ItemKind.Movie, ItemKind.Series)

    private suspend fun perLibrary(
        row: HomeRowSpec,
        read: suspend (LibraryId?) -> List<MediaItem>,
    ): List<MediaItem> =
        if (row.wholeServer) {
            read(null)
        } else {
            coroutineScope {
                row.scope
                    .map { library -> async { read(library.id) } }
                    .awaitAll()
                    .flatten()
            }
        }

    /** The keys under which the sources of the mosaic « Ce soir » are cached, apart from the rows. */
    object TonightKeys {
        const val RESUME = "tonight:resume"
        const val NEXT_UP = "tonight:next-up"
        const val LATEST = "tonight:latest"
        const val REDISCOVER = "tonight:rediscover"

        /**
         * The series of the episodes of the mosaic kept out of it (F2, « Pas pour moi »): an episode does
         * not carry the rating of its series.
         */
        const val NOT_FOR_ME = "tonight:not-for-me"
        val ALL = listOf(RESUME, NEXT_UP, LATEST, REDISCOVER, NOT_FOR_ME)
    }

    /** What a source of the mosaic reads: enough to fill it without doubles. */
    private const val TONIGHT_LIMIT = 12

    /**
     * The sources of the mosaic « Ce soir » (essai réel 5), whatever rows the home shows: the
     * libraries excluded from the home on the server never count, nor those excluded from the latest
     * additions for these. A source that fails leaves the others.
     */
    suspend fun fetchTonight(
        libraries: List<Library>,
        exclusions: HomeExclusions,
        source: LibrarySource,
    ): Map<String, List<MediaItem>> =
        coroutineScope {
            val resume = eligible(HomeRowType.Resume, libraries, exclusions)
            val shows = eligible(HomeRowType.NextUp, libraries, exclusions)
            val latest = eligible(HomeRowType.Latest, libraries, exclusions).filter { it.id !in exclusions.fromLatest }
            val films = eligible(HomeRowType.RecentlyReleased, libraries, exclusions)
            val whole = exclusions.fromHome.isEmpty()
            val reads =
                mapOf(
                    TonightKeys.RESUME to
                        async {
                            each(resume, whole) { source.resume(it, TONIGHT_LIMIT) }
                                .sortedByDescending { it.userData?.lastPlayed ?: Instant.EPOCH }
                        },
                    TonightKeys.NEXT_UP to async { each(shows, whole) { source.nextUp(it, null, TONIGHT_LIMIT) } },
                    TonightKeys.LATEST to
                        async {
                            latest
                                .map { library -> async { quietly { source.latest(library.id, TONIGHT_LIMIT) } } }
                                .awaitAll()
                                .flatten()
                                .sortedByDescending { it.dateAdded ?: Instant.EPOCH }
                        },
                    TonightKeys.REDISCOVER to
                        async {
                            // The oldest additions first: what was forgotten (`Tonight` keeps the unwatched).
                            val query = { library: Library ->
                                ItemQuery(library.id, RELEASED_KINDS, ItemSort(SortField.DateAdded, ascending = true))
                            }
                            films
                                .map { library ->
                                    async {
                                        quietly {
                                            source
                                                .items(
                                                    query(library),
                                                    PageRequest(limit = TONIGHT_LIMIT),
                                                ).items
                                        }
                                    }
                                }.awaitAll()
                                .flatten()
                        },
                )
            val read = reads.mapValues { (_, read) -> read.await().take(TONIGHT_LIMIT) }
            read + (TonightKeys.NOT_FOR_ME to notForMeSeries(read.values.flatten(), source))
        }

    /**
     * The series of the episodes in [items] the user keeps out of « Ce soir » (F2). `Likes` comes with
     * each item, but an episode does not carry its series': one request by ids, only when the mosaic
     * has episodes. Jellyfin's `filters=Dislikes` cannot do it: it counts every item without a rating.
     */
    private suspend fun notForMeSeries(
        items: List<MediaItem>,
        source: LibrarySource,
    ): List<MediaItem> {
        val series = items.mapNotNull { it.episode?.seriesId }.distinct().take(MAX_IDS)
        if (series.isEmpty()) return emptyList()
        return quietly {
            source
                .items(ItemQuery(ids = series), PageRequest(limit = series.size))
                .items
                .filter { it.userData?.likes == false }
        }
    }

    private suspend fun each(
        libraries: List<Library>,
        whole: Boolean,
        read: suspend (LibraryId?) -> List<MediaItem>,
    ): List<MediaItem> =
        when {
            libraries.isEmpty() -> emptyList()
            whole -> quietly { read(null) }
            else -> coroutineScope { libraries.map { async { quietly { read(it.id) } } }.awaitAll().flatten() }
        }

    private suspend fun quietly(read: suspend () -> List<MediaItem>): List<MediaItem> =
        try {
            read()
        } catch (_: SourceException) {
            emptyList()
        }
}
