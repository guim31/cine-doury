package fr.guim.cinedoury.source.jellyfin

import fr.guim.cinedoury.core.model.ItemId
import fr.guim.cinedoury.core.model.ItemKind
import fr.guim.cinedoury.core.model.ItemQuery
import fr.guim.cinedoury.core.model.LibraryScan
import fr.guim.cinedoury.core.model.MediaItem
import fr.guim.cinedoury.core.model.PageRequest
import fr.guim.cinedoury.core.source.Credentials
import fr.guim.cinedoury.core.source.LibrarySource
import fr.guim.cinedoury.core.source.ServerAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assume.assumeTrue
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.measureTimedValue

/**
 * A long series against the Jellyfin 12.3 of `ci/jellyfin` (audit de l'interface, U2 and U11).
 * Needs JELLYFIN_URL and JELLYFIN_MEDIA_DIR: the series is made for the test (6 seasons of 50
 * episodes and 3 specials, copies of an episode of « Brume »), then deleted.
 *
 * - **U11**: the server places the specials that air within a season among its episodes, and its
 *   next episode follows that order; the app invents none.
 * - **U2**: what the details screen of the series reads before its episodes show, as the 1.0.6 did it
 *   and as it does now, timed and counted. The figures go to the output (and `docs/MESURES.md`).
 */
class JellyfinLongSeriesIntegrationTest {
    private val url = System.getenv("JELLYFIN_URL").orEmpty()
    private val media = System.getenv("JELLYFIN_MEDIA_DIR").orEmpty()
    private val requests = AtomicInteger()
    private val connector =
        JellyfinConnector(
            ClientIdentity(appVersion = "0.0.0-test", deviceId = "cine-doury-long-series", deviceName = "CI"),
        )

    @BeforeTest
    fun requireServer() {
        assumeTrue("JELLYFIN_URL is not set", url.isNotBlank())
        assumeTrue("JELLYFIN_MEDIA_DIR is not set", media.isNotBlank())
    }

    private suspend fun source(): LibrarySource =
        counted(
            connector.open(connector.signIn(ServerAddress.of(url), Credentials.Password("admin", "cinedoury-test"))),
        )

    /**
     * [source], each request it sends counted: one per call the details screen makes, two for
     * [LibrarySource.seriesPlay] (resume and next up), none for preferences already read this session.
     */
    private fun counted(source: LibrarySource): LibrarySource =
        object : LibrarySource by source {
            private var preferencesRead = false

            override suspend fun item(id: ItemId): MediaItem = source.item(id).also { requests.incrementAndGet() }

            override suspend fun seasons(series: ItemId): List<MediaItem> =
                source.seasons(series).also { requests.incrementAndGet() }

            override suspend fun episodes(
                series: ItemId,
                season: ItemId?,
            ): List<MediaItem> = source.episodes(series, season).also { requests.incrementAndGet() }

            override suspend fun seriesPlay(series: ItemId) = source.seriesPlay(series).also { requests.addAndGet(2) }

            override suspend fun playbackPreferences() =
                source.playbackPreferences().also {
                    if (!preferencesRead) requests.incrementAndGet()
                    preferencesRead = true
                }
        }

    private suspend fun pause(millis: Long) = withContext(Dispatchers.IO) { Thread.sleep(millis) }

    private fun folder() = File(media, "series/$TITLE (2010)")

    /** The series on disk: seasons of [EPISODES] episodes, three specials that say where they air. */
    private fun write() {
        val model =
            File(media, "series/Brume (2019)/Season 01")
                .listFiles { file -> file.extension == "mkv" }
                .orEmpty()
                .minBy { it.name }
        val root = folder()
        root.mkdirs()
        File(root, "tvshow.nfo").writeText("<tvshow><title>$TITLE</title><year>2010</year></tvshow>")
        for (season in 1..SEASONS) {
            val dir = File(root, "Season %02d".format(season)).apply { mkdirs() }
            for (episode in 1..EPISODES) {
                val name = "$TITLE S%02dE%02d".format(season, episode)
                model.copyTo(File(dir, "$name.mkv"), overwrite = true)
                File(dir, "$name.nfo").writeText(
                    "<episodedetails><title>Épisode $season.$episode</title>" +
                        "<season>$season</season><episode>$episode</episode></episodedetails>",
                )
            }
        }
        val specials = File(root, "Specials").apply { mkdirs() }
        val placements =
            listOf(
                "<airsbefore_season>2</airsbefore_season><airsbefore_episode>3</airsbefore_episode>",
                "<airsafter_season>1</airsafter_season>",
                "",
            )
        placements.forEachIndexed { index, placement ->
            val name = "$TITLE S00E%02d".format(index + 1)
            model.copyTo(File(specials, "$name.mkv"), overwrite = true)
            File(specials, "$name.nfo").writeText(
                "<episodedetails><title>Spécial ${index + 1}</title><season>0</season>" +
                    "<episode>${index + 1}</episode>$placement</episodedetails>",
            )
        }
    }

    private suspend fun LibrarySource.series(): MediaItem? {
        val library = libraries().single { it.name == "Séries" }.id
        return items(ItemQuery(library, setOf(ItemKind.Series)), PageRequest(limit = 100))
            .items
            .firstOrNull { it.title == TITLE }
    }

    /** Scans, then waits until the server lists every episode of the series. */
    private suspend fun LibrarySource.scanUntilComplete(): MediaItem {
        val library = libraries().single { it.name == "Séries" }.id
        manage.scan(library, LibraryScan.NewFiles)
        repeat(WAITS) {
            pause(2_000)
            val series = series()
            if (series != null && episodes(series.id).size == SEASONS * EPISODES + 3) {
                scanDone()
                return series
            }
        }
        error("the series was not scanned in time")
    }

    /** Waits for the scan the server runs (`RefreshLibrary`, every library) to end. */
    private suspend fun LibrarySource.scanDone() {
        pause(1_000)
        repeat(WAITS) {
            if (!manage.scanStatus().running) return
            pause(1_000)
        }
        error("the scan did not end")
    }

    private fun delete(
        source: LibrarySource,
        series: MediaItem?,
    ) {
        folder().deleteRecursively()
        series ?: return
        val connection = URI("$url/Items/${series.id.value}").toURL().openConnection() as HttpURLConnection
        connection.requestMethod = "DELETE"
        source.playback.streamHeaders.forEach { (key, value) -> connection.setRequestProperty(key, value) }
        connection.responseCode
    }

    @Test
    fun `a long series, its specials at their place, its episodes read sooner`() =
        runBlocking {
            val source = source()
            source.series()?.let { delete(source, it) }
            write()
            var series: MediaItem? = null
            try {
                series = source.scanUntilComplete()
                val id = series.id
                // Jellyfin keeps what was watched of a series deleted and added again (by its names).
                source.setPlayed(id, false)
                val seasons = source.seasons(id)
                val second = seasons.single { it.episode?.seasonNumber == 2 }

                // U11: the first special airs before S02E03, in the second season, at its place.
                val inSecond = source.episodes(id, second.id)
                val placed = inSecond.indexOfFirst { it.episode?.special == true }
                assertEquals(2, placed, inSecond.take(4).map { it.title }.toString())
                assertEquals(2, inSecond[placed].episode?.airsBeforeSeason)
                assertEquals(3, inSecond[placed].episode?.airsBeforeEpisode)
                // The second airs after the first season: at its end.
                val first = source.episodes(id, seasons.single { it.episode?.seasonNumber == 1 }.id)
                assertEquals("Spécial 2", first.last().title)
                // Nothing watched: the first episode; the last of the first season watched, the
                // special that airs after it (marking the whole season would mark it too: it is in
                // the season's list).
                assertEquals("Épisode 1.1", source.seriesPlay(id)?.episode?.title)
                val last = first.last { it.episode?.special != true }
                source.setPlayed(last.id, true)
                assertEquals("Spécial 2", source.seriesPlay(id)?.episode?.title)
                source.setPlayed(last.id, false)

                // U2: the 1.0.6 against now, five times each, after a first reading (warm server).
                // A new session each time: nothing kept from a previous screen (the preferences).
                val old = (1..ROUNDS).map { source().let { fresh -> measure { oldDetails(fresh, id) } } }
                val now = (1..ROUNDS).map { source().let { fresh -> measure { newDetails(fresh, id) } } }
                val line = { name: String, runs: List<Pair<Long, Int>> ->
                    "$name: ${runs.map { it.second }.distinct()} requests, " +
                        "median ${runs.map { it.first }.sorted()[ROUNDS / 2]} ms (${runs.map { it.first }})"
                }
                // What crosses the network for the episodes: every season then, the one shown now.
                val reader = source()
                val query =
                    "userId=${reader.session.user.id.value}&enableUserData=true&enableImages=true&imageTypeLimit=1" +
                        "&enableImageTypes=Primary,Backdrop,Logo,Thumb" +
                        "&fields=SortName,PrimaryImageAspectRatio,ChildCount,Overview,Genres,DateCreated,Taglines"
                val all = bytes(reader, "/Shows/${id.value}/Episodes?$query")
                val one =
                    bytes(
                        reader,
                        "/Shows/${id.value}/Episodes?$query,SpecialEpisodeNumbers&seasonId=${second.id.value}",
                    )
                println("U2 long series ($SEASONS × $EPISODES episodes + 3 specials) until its episodes show")
                println(line("1.0.6", old))
                println(line("now", now))
                println("U2 episodes read: 1.0.6 $all bytes (every season), now $one bytes (one season)")
                // The times are printed, not compared: without latency they differ by noise only. What
                // the screen reads is what changes on a phone in 4G.
                assertTrue(one * 3 < all, "one season reads far less than the whole series")
            } finally {
                // A new sign-in of the same device revoked the first session: a fresh one.
                val last = source()
                delete(last, series)
                val library = last.libraries().single { it.name == "Séries" }
                last.manage.scan(library.id, LibraryScan.NewFiles)
                // The scan reads every library again: the next tests must not read while it runs (the
                // collections of « Films » were seen incomplete in CI).
                last.scanDone()
            }
        }

    /** The time until the episodes show, and the requests sent meanwhile. */
    private suspend fun measure(details: suspend () -> List<MediaItem>): Pair<Long, Int> {
        val before = requests.get()
        val (episodes, time) = measureTimedValue { details() }
        assertTrue(episodes.isNotEmpty())
        return time.inWholeMilliseconds to requests.get() - before
    }

    /** The 1.0.6: the item and `/Users/Me`, then the seasons and every episode of every season. */
    private suspend fun oldDetails(
        source: LibrarySource,
        series: ItemId,
    ): List<MediaItem> =
        coroutineScope {
            val item = async { source.item(series) }
            val preferences = async { readPreferences(source) }
            preferences.await()
            item.await()
            val seasons = async { source.seasons(series) }
            val episodes = source.episodes(series)
            seasons.await()
            episodes
        }

    /** Now: the item and the preferences beside; seasons and button, then the season shown only. */
    private suspend fun newDetails(
        source: LibrarySource,
        series: ItemId,
    ): List<MediaItem> =
        coroutineScope {
            val item = async { source.item(series) }
            val preferences = async { source.playbackPreferences() }
            val seasons = async { source.seasons(series) }
            val play = async { source.seriesPlay(series) }
            val shown =
                play
                    .await()
                    ?.episode
                    ?.episode
                    ?.seasonId ?: seasons.await().first().id
            val episodes = source.episodes(series, shown)
            item.await()
            preferences.await()
            episodes
        }

    /** The size of the answer to [path], as the server sends it (no compression asked). */
    private suspend fun bytes(
        source: LibrarySource,
        path: String,
    ): Int {
        val connection = URI("$url$path").toURL().openConnection() as HttpURLConnection
        source.playback.streamHeaders.forEach { (key, value) -> connection.setRequestProperty(key, value) }
        return withContext(Dispatchers.IO) { connection.inputStream.use { it.readBytes().size } }
    }

    /** `/Users/Me` as the 1.0.6 read it at each details screen (the session now keeps it). */
    private suspend fun readPreferences(source: LibrarySource) {
        val connection = URI("$url/Users/Me").toURL().openConnection() as HttpURLConnection
        source.playback.streamHeaders.forEach { (key, value) -> connection.setRequestProperty(key, value) }
        withContext(Dispatchers.IO) { connection.inputStream.use { it.readBytes() } }
        requests.incrementAndGet()
    }

    private companion object {
        const val TITLE = "Interminable"
        const val SEASONS = 6
        const val EPISODES = 50
        const val ROUNDS = 5
        const val WAITS = 150
    }
}
