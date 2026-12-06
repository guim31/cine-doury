package fr.guim.cinedoury.feature.update

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import fr.guim.cinedoury.core.data.prefs.AppPreferences
import fr.guim.cinedoury.core.update.Checksums
import fr.guim.cinedoury.core.update.ReleaseClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okio.Buffer
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The update from the check to Android (`SPEC.md` § 4.18), against a fake GitHub and a fake Android:
 * the permission, the SHA-256, the signature, an ignored version, a development build.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UpdateRepositoryTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scope = TestScope(UnconfinedTestDispatcher())
    private val server = MockWebServer()
    private val apk = "the APK of 1.2.0".toByteArray()
    private var published = Checksums.sha256(apk)
    private val now = Instant.parse("2026-10-26T10:00:00Z")

    private val gate =
        object : PackageGate {
            var allowed = true
            var installedKey = "release-key"
            var apkKey = "release-key"
            val installed = mutableListOf<File>()
            val started = CompletableDeferred<File>()
            var settingsOpened = 0

            override fun canInstall() = allowed

            override fun installedSigners() = setOf(installedKey)

            override fun archiveSigners(apk: File) = setOf(apkKey)

            override val packageName = "fr.guim.cinedoury"
            var identity: ArchiveIdentity? = ArchiveIdentity("fr.guim.cinedoury", 1_020_000)
            var installFailure: Exception? = null
            var finished: ((InstallResult) -> Unit)? = null

            override fun archiveIdentity(apk: File) = identity

            override suspend fun install(
                apk: File,
                onFinished: (InstallResult) -> Unit,
            ): InstallResult {
                installFailure?.let { throw it }
                installed += apk
                finished = onFinished
                started.complete(apk)
                return InstallResult.Started
            }

            override fun openUnknownSourcesSettings() {
                settingsOpened++
            }

            override fun openAppDetails() = Unit
        }

    private lateinit var preferences: AppPreferences

    @BeforeTest
    fun start() {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    when (request.url.encodedPath) {
                        "/repos/guim31/cine-doury/releases" -> {
                            MockResponse.Builder().body(releases()).build()
                        }

                        "/cine-doury-1.2.0.apk" -> {
                            MockResponse.Builder().body(Buffer().write(apk)).build()
                        }

                        "/cine-doury-1.2.0.apk.sha256" -> {
                            MockResponse
                                .Builder()
                                .body(
                                    "$published  cine-doury-1.2.0.apk",
                                ).build()
                        }

                        else -> {
                            MockResponse.Builder().code(404).build()
                        }
                    }
            }
        server.start()
        preferences =
            AppPreferences(
                PreferenceDataStoreFactory.create(
                    scope = scope.backgroundScope,
                ) { folder.root.resolve("settings.preferences_pb") },
            )
    }

    @AfterTest
    fun stop() = server.close()

    private fun releases() =
        """[{"tag_name":"v1.2.0","name":"Ciné Doury 1.2.0","draft":false,"prerelease":false,
            "published_at":"2026-10-25T10:00:00Z","body":"- Réglages",
            "assets":[{"name":"cine-doury-1.2.0.apk","browser_download_url":"${server.url(
            "/cine-doury-1.2.0.apk",
        )}","size":16},
            {"name":"cine-doury-1.2.0.apk.sha256","browser_download_url":"${server.url(
            "/cine-doury-1.2.0.apk.sha256",
        )}","size":90}]}]"""

    /** The download and its checks run on the threads of OkHttp: wait for their outcome. */
    private suspend fun UpdateRepository.afterInstall(): UpdatePhase =
        state.first { it.phase !is UpdatePhase.Available && it.phase !is UpdatePhase.Downloading }.phase

    private fun repository(version: String = "1.1.0") =
        UpdateRepository(
            client = ReleaseClient(api = server.url("/").toString()),
            preferences = preferences,
            gate = gate,
            versionName = version,
            downloads = folder.newFolder(),
            scope = scope.backgroundScope,
            clock = Clock.fixed(now, ZoneOffset.UTC),
        )

    @Test
    fun `at start, once a day, the new version is offered`() =
        scope.runTest {
            val updates = repository()
            assertTrue(updates.checkAtStart())
            assertIs<UpdatePhase.Available>(updates.state.value.phase)
            assertEquals(now, preferences.updates.first().lastCheck)
            // The same day: no request, nothing offered.
            val requests = server.requestCount
            assertFalse(repository().checkAtStart())
            assertEquals(requests, server.requestCount)
        }

    @Test
    fun `installed after the download and its checks, by Android`() =
        scope.runTest {
            val updates = repository()
            updates.checkAtStart()
            updates.install()
            assertIs<UpdatePhase.Ready>(updates.afterInstall())
            updates.confirm()
            val given = gate.started.await()
            assertEquals("cine-doury-1.2.0.apk", given.name)
            assertTrue(given.readBytes().contentEquals(apk))
        }

    @Test
    fun `without the permission, the screen leads to it, then goes on`() =
        scope.runTest {
            gate.allowed = false
            val updates = repository()
            updates.checkAtStart()
            updates.install()
            assertIs<UpdatePhase.PermissionMissing>(updates.state.value.phase)
            updates.openPermissionSettings()
            assertEquals(1, gate.settingsOpened)
            gate.allowed = true
            updates.permissionMaybeGiven()
            assertIs<UpdatePhase.Ready>(updates.state.first { it.phase is UpdatePhase.Ready }.phase)
        }

    @Test
    fun `a file that is not the one published is never installed`() =
        scope.runTest {
            published = "0".repeat(64)
            val updates = repository()
            updates.checkAtStart()
            updates.install()
            assertEquals(UpdateFailure.Checksum, (updates.afterInstall() as UpdatePhase.Failed).error)
            updates.confirm()
            assertTrue(gate.installed.isEmpty())
        }

    @Test
    fun `another key than the installed app is told before installing`() =
        scope.runTest {
            gate.installedKey = "debug-key"
            val updates = repository()
            updates.checkAtStart()
            updates.install()
            assertIs<UpdatePhase.SignatureMismatch>(updates.afterInstall())
            assertTrue(gate.installed.isEmpty())
        }

    @Test
    fun `an ignored version is not offered at start any more`() =
        scope.runTest {
            val updates = repository()
            updates.checkAtStart()
            updates.ignore()
            assertEquals("1.2.0", preferences.updates.first { it.ignoredVersion != null }.ignoredVersion)
            preferences.setLastUpdateCheck(now.minusSeconds(2 * 86_400))
            assertFalse(repository().checkAtStart())
            // From the settings it shows, marked.
            val manual = repository()
            manual.check()
            assertTrue(
                (manual.state.first { it.phase is UpdatePhase.Available }.phase as UpdatePhase.Available).ignored,
            )
        }

    @Test
    fun `a development build says so, and asks nothing of GitHub`() =
        scope.runTest {
            val updates = repository(version = "0.1.0-dev")
            assertFalse(updates.checkAtStart())
            updates.check()
            updates.state.first { it.phase == UpdatePhase.Development }
            assertEquals(UpdatePhase.Development, updates.state.value.phase)
            assertEquals(0, server.requestCount)
        }

    // S6.

    @Test
    fun `an APK that is not the version its release says is set aside for good`() =
        scope.runTest {
            gate.identity = ArchiveIdentity("fr.guim.cinedoury", 9_900_000)
            val updates = repository()
            updates.checkAtStart()
            updates.install()
            assertEquals(UpdateFailure.Inconsistent, (updates.afterInstall() as UpdatePhase.Failed).error)
            assertTrue(gate.installed.isEmpty())
            assertEquals(
                setOf("1.2.0"),
                preferences.updates.first { it.rejectedVersions.isNotEmpty() }.rejectedVersions,
            )
            // Never offered again: the next check finds nothing.
            val again = repository()
            again.check()
            assertEquals(UpdatePhase.UpToDate, again.state.first { it.phase == UpdatePhase.UpToDate }.phase)
        }

    @Test
    fun `an APK of another app is never installed`() =
        scope.runTest {
            gate.identity = ArchiveIdentity("com.example.other", 1_020_000)
            val updates = repository()
            updates.checkAtStart()
            updates.install()
            assertEquals(UpdateFailure.Inconsistent, (updates.afterInstall() as UpdatePhase.Failed).error)
            assertTrue(gate.installed.isEmpty())
        }

    @Test
    fun `a failure of Android while installing is said, not a crash`() =
        scope.runTest {
            gate.installFailure = IllegalStateException("No space left on device")
            val updates = repository()
            updates.checkAtStart()
            updates.install()
            assertIs<UpdatePhase.Ready>(updates.afterInstall())
            updates.confirm()
            val failed = updates.state.first { it.phase is UpdatePhase.Failed }.phase as UpdatePhase.Failed
            assertEquals(UpdateFailure.Install("No space left on device"), failed.error)
        }

    @Test
    fun `what Android says after its confirmation is shown`() =
        scope.runTest {
            val updates = repository()
            updates.checkAtStart()
            updates.install()
            assertIs<UpdatePhase.Ready>(updates.afterInstall())
            updates.confirm()
            gate.started.await()
            checkNotNull(gate.finished)(InstallResult.Failed("INSTALL_FAILED_VERSION_DOWNGRADE"))
            val failed = updates.state.value.phase as UpdatePhase.Failed
            assertEquals(UpdateFailure.Install("INSTALL_FAILED_VERSION_DOWNGRADE"), failed.error)
        }

    @Test
    fun `later stops the download, and leaves no file`() =
        scope.runTest {
            val gateOpen = CompletableDeferred<Unit>()
            val downloads = folder.newFolder()
            val slow =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        when (request.url.encodedPath) {
                            "/repos/guim31/cine-doury/releases" -> {
                                MockResponse.Builder().body(releases()).build()
                            }

                            else -> {
                                gateOpen.complete(Unit)
                                // A body that takes its time: the download is under way when « Plus tard » comes.
                                MockResponse
                                    .Builder()
                                    .body(Buffer().write(ByteArray(BIG)))
                                    .throttleBody(BIG / 64L, 100, java.util.concurrent.TimeUnit.MILLISECONDS)
                                    .build()
                            }
                        }
                }
            server.dispatcher = slow
            val updates =
                UpdateRepository(
                    client = ReleaseClient(api = server.url("/").toString()),
                    preferences = preferences,
                    gate = gate,
                    versionName = "1.1.0",
                    downloads = downloads,
                    scope = scope.backgroundScope,
                    clock = Clock.fixed(now, ZoneOffset.UTC),
                )
            updates.checkAtStart()
            updates.install()
            gateOpen.await()
            updates.state.first { it.phase is UpdatePhase.Downloading }
            updates.dismiss()
            assertEquals(UpdatePhase.Idle, updates.state.value.phase)
            // The download ends at once, removes its file, and never says « Téléchargement » again.
            // Real time (runTest's delay is virtual): the download stops on a thread of OkHttp.
            val deadline = System.currentTimeMillis() + WAIT_MILLIS
            while (downloads.listFiles().orEmpty().isNotEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(POLL_MILLIS)
            }
            Thread.sleep(SETTLE_MILLIS)
            assertEquals(UpdatePhase.Idle, updates.state.value.phase)
            assertTrue(downloads.listFiles().orEmpty().isEmpty())
        }

    @Test
    fun `the APKs of an earlier run are purged at start`() =
        scope.runTest {
            val downloads = folder.newFolder()
            downloads.resolve("cine-doury-1.1.0.apk").writeText("installed already")
            preferences.setLastUpdateCheck(now)
            UpdateRepository(
                client = ReleaseClient(api = server.url("/").toString()),
                preferences = preferences,
                gate = gate,
                versionName = "1.1.0",
                downloads = downloads,
                scope = scope.backgroundScope,
                clock = Clock.fixed(now, ZoneOffset.UTC),
            ).checkAtStart()
            assertTrue(downloads.listFiles().orEmpty().isEmpty())
        }

    private companion object {
        const val BIG = 4 * 1024 * 1024
        const val WAIT_MILLIS = 5_000L
        const val POLL_MILLIS = 20L
        const val SETTLE_MILLIS = 300L
    }
}
