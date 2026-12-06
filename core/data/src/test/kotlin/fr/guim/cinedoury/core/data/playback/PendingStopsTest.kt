package fr.guim.cinedoury.core.data.playback

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import fr.guim.cinedoury.core.data.home.ProfileKey
import fr.guim.cinedoury.core.model.ItemId
import fr.guim.cinedoury.core.model.ItemKind
import fr.guim.cinedoury.core.model.MediaItem
import fr.guim.cinedoury.core.model.PlayMethod
import fr.guim.cinedoury.core.model.PlaybackReport
import fr.guim.cinedoury.core.model.UserData
import fr.guim.cinedoury.core.source.Credentials
import fr.guim.cinedoury.core.source.LibrarySource
import fr.guim.cinedoury.core.source.ServerAddress
import fr.guim.cinedoury.core.source.SourceException
import fr.guim.cinedoury.core.source.fake.InMemorySource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** The last report of a playback without a network, kept on the device until the server takes it (L3). */
@OptIn(ExperimentalCoroutinesApi::class)
class PendingStopsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scope = TestScope(UnconfinedTestDispatcher())
    private val now = Instant.parse("2026-12-06T18:00:00Z")
    private val stops =
        PendingStops(
            PreferenceDataStoreFactory.create(scope = scope.backgroundScope) {
                folder.root.resolve("pending_stops.preferences_pb")
            },
            Clock.fixed(now, ZoneOffset.UTC),
        )
    private val profile = ProfileKey("home", "admin")

    private val film = item("film", lastPlayed = now.minusSeconds(3_600))
    private val elsewhere = item("elsewhere", lastPlayed = now.plusSeconds(600))
    private val server = InMemorySource(extras = listOf(film, elsewhere))

    private suspend fun library(): LibrarySource {
        val address = ServerAddress.of("http://192.0.2.10:8096")
        return server.open(server.signIn(address, Credentials.Password("admin", "password")))
    }

    @Test
    fun aStopThatDidNotArriveWaitsWithThePositionOfTheDeviceThenLeaves() =
        scope.runTest {
            stops.keep(profile, report(film, 25.minutes), PendingStops.Shown(played = false, position = 25.minutes))
            assertEquals(25.minutes, stops.shown(profile)[film.id]?.position)
            // The home of the device shows it, whatever the server says.
            assertEquals(25.minutes, film.withShown(stops.shown(profile)).userData?.playbackPosition)
            // Still no network: it stays.
            server.playback.failure = SourceException.Unreachable()
            stops.deliver(profile, library())
            assertEquals(setOf(film.id), stops.shown(profile).keys)
            // The network is back: it leaves, once.
            server.playback.failure = null
            stops.deliver(profile, library())
            assertEquals(
                listOf("stopped" to 25.minutes),
                server.playback.reports.map { it.first to it.second.position },
            )
            assertTrue(stops.shown(profile).isEmpty())
            stops.deliver(profile, library())
            assertEquals(1, server.playback.reports.size)
        }

    @Test
    fun aStopOlderThanWhatTheServerLearntSinceIsDropped() =
        scope.runTest {
            stops.keep(
                profile,
                report(elsewhere, 10.minutes),
                PendingStops.Shown(played = false, position = 10.minutes),
            )
            stops.deliver(profile, library())
            assertTrue(server.playback.reports.isEmpty(), "the position of another device overwritten")
            assertTrue(stops.shown(profile).isEmpty())
        }

    @Test
    fun aNewerReportOfTheSameItemReplacesTheOneKept() =
        scope.runTest {
            stops.keep(profile, report(film, 5.minutes), PendingStops.Shown(played = false, position = 5.minutes))
            stops.keep(profile, report(film, 30.minutes), PendingStops.Shown(played = false, position = 30.minutes))
            assertEquals(30.minutes, stops.shown(profile)[film.id]?.position)
            stops.forget(profile, film.id)
            assertTrue(stops.shown(profile).isEmpty())
            // Another profile has its own.
            stops.keep(profile, report(film, 5.minutes), PendingStops.Shown(played = true, position = Duration.ZERO))
            assertTrue(stops.shown(ProfileKey("home", "enfant")).isEmpty())
        }

    private fun report(
        item: MediaItem,
        position: Duration,
    ) = PlaybackReport(
        item = item.id,
        sourceId = "src-${item.id.value}",
        playSessionId = "session",
        position = position,
        paused = true,
        method = PlayMethod.DirectPlay,
        audioIndex = 1,
        subtitleIndex = null,
    )

    private companion object {
        fun item(
            id: String,
            lastPlayed: Instant,
        ) = MediaItem(
            id = ItemId(id),
            kind = ItemKind.Movie,
            title = id,
            userData = UserData(false, 2.minutes, 0, false, lastPlayed = lastPlayed),
        )
    }
}
