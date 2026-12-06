package fr.guim.cinedoury.core.model

import java.time.Instant
import java.time.LocalDate
import kotlin.time.Duration

@JvmInline
value class ItemId(val value: String)

enum class ItemKind {
    Movie,
    Series,
    Season,
    Episode,
    Collection,
    Person,
    Video,
    Folder,
    Other,
}

/** A film, a series, a season, an episode, a collection or a person, as the screens see it. */
data class MediaItem(
    val id: ItemId,
    val kind: ItemKind,
    val title: String,
    val sortTitle: String? = null,
    val originalTitle: String? = null,
    val year: Int? = null,
    val premiereDate: LocalDate? = null,
    /** When the item entered the library. */
    val dateAdded: Instant? = null,
    val overview: String? = null,
    /** One line that sells the title (a TMDb tagline), when the server has one. */
    val tagline: String? = null,
    val runtime: Duration? = null,
    val officialRating: String? = null,
    val communityRating: Float? = null,
    val genres: List<String> = emptyList(),
    val images: ItemImages = ItemImages(),
    val userData: UserData? = null,
    val episode: EpisodeInfo? = null,
    val childCount: Int? = null,
    val mediaSources: List<MediaSource> = emptyList(),
    /** Cast and crew, in the server's order (the main roles first). */
    val people: List<Credit> = emptyList(),
    val studios: List<String> = emptyList(),
    /** A series: still airing or ended. */
    val seriesStatus: SeriesStatus? = null,
    /** The last day a series aired; a person's death. */
    val endDate: LocalDate? = null,
    /** Trailers on the web (YouTube), when the server has no local one. */
    val remoteTrailers: List<RemoteTrailer> = emptyList(),
    /** Trailers stored next to the file, played like the film. */
    val localTrailerCount: Int = 0,
    /** Where a film was made; where a person was born. */
    val productionLocations: List<String> = emptyList(),
    /** The chapters of a video, in order (J4). */
    val chapters: List<Chapter> = emptyList(),
    /** Where the item is on the server: the file of a film, the folder of a series (J6). */
    val path: String? = null,
    /** The ids of the title at the metadata providers (`Tmdb` → `603`), empty when unidentified (J6). */
    val providerIds: Map<String, String> = emptyMap(),
    /** The server would delete it for this profile: its files are within reach (J6). */
    val canDelete: Boolean = false,
) {
    /** Playback progress between 0 and 1, or null when not started. */
    val progress: Float?
        get() {
            val position = userData?.playbackPosition ?: return null
            val total = runtime ?: return null
            if (position <= Duration.ZERO || total <= Duration.ZERO) return null
            return (position / total).toFloat().coerceIn(0f, 1f)
        }

    /** Not watched yet: a film or an episode never finished. */
    val isUnwatched: Boolean
        get() = userData?.played == false && kind in PLAYABLE

    private companion object {
        val PLAYABLE = setOf(ItemKind.Movie, ItemKind.Episode, ItemKind.Video)
    }

    /** Episodes left to watch in a series. */
    val unwatchedEpisodes: Int? get() = userData?.unplayedCount?.takeIf { kind == ItemKind.Series }
}

/**
 * The series of an episode or a season, as a card: its details screen reads the rest. Null for
 * anything else, or when the server did not name the series.
 */
fun MediaItem.seriesCard(): MediaItem? {
    if (kind != ItemKind.Episode && kind != ItemKind.Season) return null
    val series = episode?.seriesId ?: return null
    return MediaItem(
        id = series,
        kind = ItemKind.Series,
        title = episode.seriesTitle.orEmpty(),
        images =
            ItemImages(
                primary = images.seriesPrimary,
                backdrops = listOfNotNull(images.parentBackdrop),
                logo = images.parentLogo,
                thumb = images.parentThumb,
            ),
    )
}

/** Where an episode or a season sits in its series. */
data class EpisodeInfo(
    val seriesId: ItemId?,
    val seriesTitle: String?,
    val seasonId: ItemId?,
    val seasonNumber: Int?,
    val episodeNumber: Int?,
    /**
     * Where a special (season 0) airs (U11): before the season [airsBeforeSeason], before its episode
     * [airsBeforeEpisode], or after the season [airsAfterSeason]. The server places it with them.
     */
    val airsBeforeSeason: Int? = null,
    val airsAfterSeason: Int? = null,
    val airsBeforeEpisode: Int? = null,
) {
    /** A special: season 0. */
    val special: Boolean get() = seasonNumber == 0

    /** The season a special airs within, if the server says (U11); null for any other episode. */
    val airsWithin: Int? get() = if (special) airsBeforeSeason ?: airsAfterSeason else null
}

/** What the current user did with an item. */
data class UserData(
    val played: Boolean,
    val playbackPosition: Duration,
    val playCount: Int,
    val isFavorite: Boolean,
    val unplayedCount: Int? = null,
    val lastPlayed: Instant? = null,
    /**
     * The rating of the user (Jellyfin `Likes`): false is « Pas pour moi » (F2), which keeps the title
     * out of the mosaic « Ce soir »; null when the user said nothing.
     */
    val likes: Boolean? = null,
)
