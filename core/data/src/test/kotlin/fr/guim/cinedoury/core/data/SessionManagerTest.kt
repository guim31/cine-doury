package fr.guim.cinedoury.core.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import fr.guim.cinedoury.core.data.db.CineDatabase
import fr.guim.cinedoury.core.data.prefs.AppPreferences
import fr.guim.cinedoury.core.data.prefs.preferencesStore
import fr.guim.cinedoury.core.data.security.PinCheck
import fr.guim.cinedoury.core.data.security.PinThrottle
import fr.guim.cinedoury.core.data.security.TokenCipher
import fr.guim.cinedoury.core.data.server.AddressResolver
import fr.guim.cinedoury.core.model.ImageRef
import fr.guim.cinedoury.core.model.ImageType
import fr.guim.cinedoury.core.model.ItemId
import fr.guim.cinedoury.core.model.ServerInfo
import fr.guim.cinedoury.core.source.Credentials
import fr.guim.cinedoury.core.source.FailureLog
import fr.guim.cinedoury.core.source.ServerAddress
import fr.guim.cinedoury.core.source.SourceException
import fr.guim.cinedoury.core.source.fake.InMemorySource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.security.InvalidAlgorithmParameterException
import java.security.ProviderException
import java.time.Instant
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The connection and profile logic of J1, on an in-memory Room and an in-memory source. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SessionManagerTest {
    /** Stands in for the Keystore, which Robolectric does not have. */
    private class ReversingCipher : TokenCipher {
        override fun encrypt(token: String) = "enc:" + token.reversed()

        override fun decrypt(encrypted: String) =
            encrypted.removePrefix("enc:").reversed().takeIf {
                encrypted.startsWith("enc:")
            }
    }

    private val address = ServerAddress.of("http://192.0.2.10:8096")
    private val home = ServerInfo(id = "home", name = "Maison", version = "12.3.0")

    /** Another Jellyfin, at an address of its own (V: a remote address that leads elsewhere). */
    private val elsewhere = ServerAddress.of("https://other.example.com")
    private val source =
        InMemorySource(
            server = home,
            accounts = mapOf("admin" to "secret", "enfant" to "", "invite" to "x"),
            hiddenUsers = setOf("invite"),
            serverAt = {
                if (it ==
                    elsewhere
                ) {
                    ServerInfo(id = "other", name = "Voisins", version = "12.3.0")
                } else {
                    home
                }
            },
        )
    private val database =
        Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), CineDatabase::class.java).build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val preferencesFile = File(createTempDirectory().toFile(), "settings.preferences_pb")

    /** One DataStore per file and process: every manager of a test shares it, as restarts would. */
    private val preferences = AppPreferences(PreferenceDataStoreFactory.create(scope = scope) { preferencesFile })

    private var now = Instant.parse("2026-12-06T20:00:00Z")

    private fun manager(cipher: TokenCipher = ReversingCipher()): SessionManager =
        SessionManager(
            connector = source,
            servers = ServerRepository(database.servers()),
            profiles = ProfileRepository(database.profiles(), cipher),
            preferences = preferences,
            resolver = AddressResolver(source),
            clock = { now },
        )

    private val sessions by lazy { manager() }

    @AfterTest
    fun close() {
        database.close()
        scope.cancel()
    }

    @Test
    fun `a Keystore failure after the server said yes is shown and logged, not a crash`() =
        runTest {
            val logged = mutableListOf<Pair<FailureLog.Level, Throwable?>>()
            FailureLog.sink = FailureLog.Sink { level, _, error -> logged += level to error }
            try {
                val broken =
                    object : TokenCipher {
                        override fun encrypt(token: String): String =
                            throw InvalidAlgorithmParameterException("Caller-provided IV not permitted")

                        override fun decrypt(encrypted: String): String? = null
                    }
                val sessions = manager(broken)
                sessions.addServer(address)

                val error =
                    assertFailsWith<SourceException.Unexpected> {
                        sessions.signIn(Credentials.Password("admin", "secret"))
                    }

                assertIs<InvalidAlgorithmParameterException>(error.cause)
                assertNull(sessions.active.value)
                assertEquals(FailureLog.Level.Error, logged.single().first)
                assertIs<InvalidAlgorithmParameterException>(logged.single().second)
            } finally {
                FailureLog.sink = FailureLog.Sink { _, _, _ -> }
            }
        }

    @Test
    fun `first launch has no server`() =
        runTest {
            assertEquals(StartupTarget.NoServer, sessions.start())
        }

    @Test
    fun `public users become profiles, a hidden user joins once signed in`() =
        runTest {
            sessions.addServer(address)
            sessions.refreshProfiles()
            assertEquals(listOf("admin", "enfant"), sessions.profiles().first().map { it.user.name })

            sessions.signIn(Credentials.Password("invite", "x"))
            val profiles = sessions.profiles().first()
            assertEquals(listOf("admin", "enfant", "invite"), profiles.map { it.user.name })
            assertTrue(profiles.single { it.user.name == "invite" }.isSignedIn)
        }

    @Test
    fun `a hidden profile signed in gets its new picture, a profile with an expired token stays (U12)`() =
        runTest {
            sessions.addServer(address)
            sessions.refreshProfiles()
            val invite = sessions.signIn(Credentials.Password("invite", "x"))
            val admin = sessions.signIn(Credentials.Password("admin", "secret"))
            // A picture set on the server after the sign-in; « invite » is not in /Users/Public.
            val picture = ImageRef(ItemId(invite.user.id.value), ImageType.Primary, "new-tag")
            source.usersNow[invite.user.id] = invite.user.copy(name = "Invité", image = picture)
            // The token of « admin » expired: read refused, the profile kept as it was.
            source.revokedTokens +=
                sessions.active.value!!
                    .session.accessToken
            sessions.refreshProfiles()
            sessions.refreshSignedInProfiles()
            val profiles = sessions.profiles().first().associateBy { it.user.id }
            assertEquals(
                "new-tag",
                profiles
                    .getValue(invite.user.id)
                    .user.image
                    ?.tag,
            )
            assertEquals("Invité", profiles.getValue(invite.user.id).user.name)
            assertTrue(profiles.getValue(admin.user.id).isSignedIn, "an expired token signs nobody out here")
            assertEquals("admin", profiles.getValue(admin.user.id).user.name)
        }

    @Test
    fun `two profiles stay signed in, each with its own token, encrypted`() =
        runTest {
            sessions.addServer(address)
            sessions.signIn(Credentials.Password("admin", "secret"))
            val adminToken = assertNotNull(sessions.active.value).session.accessToken
            sessions.signIn(Credentials.Password("enfant", ""))
            val childToken = assertNotNull(sessions.active.value).session.accessToken

            assertTrue(adminToken != childToken)
            val stored = database.profiles().all("home")
            assertTrue(stored.none { it.encryptedToken == adminToken || it.encryptedToken == childToken })
            assertEquals(2, stored.count { it.encryptedToken != null })

            val admin = sessions.profiles().first().single { it.user.name == "admin" }
            assertTrue(sessions.open(admin))
            assertEquals(
                adminToken,
                sessions.active.value
                    ?.session
                    ?.accessToken,
            )
        }

    @Test
    fun `the last profile opens directly when asked, behind its PIN`() =
        runTest {
            sessions.addServer(address)
            val admin = sessions.signIn(Credentials.Password("admin", "secret"))

            // Default: always ask.
            assertEquals(StartupTarget.Profiles, manager().start())

            sessions.setStartupMode(StartupMode.LastProfile)
            val restarted = manager()
            assertEquals(StartupTarget.Home, restarted.start())
            assertEquals(
                "admin",
                restarted.active.value
                    ?.profile
                    ?.user
                    ?.name,
            )

            sessions.setPin(admin, "2580")
            val locked = manager()
            val target = assertIs<StartupTarget.Pin>(locked.start())
            assertNull(locked.active.value)
            assertEquals(PinCheck.Wrong(null), locked.checkPin(target.profile, "0000"))
            assertEquals(PinCheck.Right, locked.checkPin(target.profile, "2580"))
            assertTrue(locked.open(target.profile))
        }

    @Test
    fun `signing out ends the token on the server and keeps the other profiles`() =
        runTest {
            sessions.addServer(address)
            sessions.signIn(Credentials.Password("admin", "secret"))
            val child = sessions.signIn(Credentials.Password("enfant", ""))
            val childToken = assertNotNull(sessions.active.value).session.accessToken

            sessions.signOut(child)

            assertTrue(childToken in source.revokedTokens)
            assertNull(sessions.active.value)
            val profiles = sessions.profiles().first()
            assertFalse(profiles.single { it.user.name == "enfant" }.isSignedIn)
            assertTrue(profiles.single { it.user.name == "admin" }.isSignedIn)
        }

    @Test
    fun `forgetting the server signs everyone out and starts over`() =
        runTest {
            sessions.addServer(address)
            sessions.signIn(Credentials.Password("admin", "secret"))

            sessions.forgetServer()

            assertEquals(1, source.revokedTokens.size)
            assertTrue(database.profiles().all("home").isEmpty())
            assertNull(sessions.connection.value)
            assertEquals(StartupTarget.NoServer, manager().start())
        }

    @Test
    fun `remote address when the local one is silent, then an error when both are`() =
        runTest {
            sessions.addServer(address)
            val remote = ServerAddress.of("https://example.com")
            sessions.setAddresses(address, remote)
            source.unreachable += address

            val restarted = manager()
            restarted.start()
            assertEquals(ConnectionMode.Remote, restarted.connection.value?.mode)

            source.unreachable += remote
            val target = assertIs<StartupTarget.Unreachable>(manager().start())
            assertIs<SourceException.Unreachable>(target.error)
        }

    @Test
    fun `silent at start without a remote address, one is added and the profile opens with it`() =
        runTest {
            sessions.addServer(address)
            sessions.signIn(Credentials.Password("admin", "secret"))
            sessions.setStartupMode(StartupMode.LastProfile)
            // Away from home: the local address is silent, and there is no remote one (V).
            source.unreachable += address
            val away = manager()
            assertIs<StartupTarget.Unreachable>(away.start())
            assertNull(away.unreachable.value?.remoteAddress)

            // Another server at the address typed: refused, nothing kept.
            assertFailsWith<SourceException.NotAServer> { away.setUnreachableRemote(elsewhere) }
            assertNull(database.servers().get("home")?.remoteAddress)

            val remote = ServerAddress.of("https://example.com")
            away.setUnreachableRemote(remote)
            assertEquals(remote, away.unreachable.value?.remoteAddress)

            // The next start reaches it, and the profile opens: its session was kept.
            val restarted = manager()
            assertEquals(StartupTarget.Home, restarted.start())
            assertEquals(ConnectionMode.Remote, restarted.connection.value?.mode)
            assertEquals(
                "admin",
                restarted.active.value
                    ?.profile
                    ?.user
                    ?.name,
            )
            assertNull(restarted.unreachable.value)
        }

    @Test
    fun `Quick Connect signs in whoever approves`() =
        runTest {
            sessions.addServer(address)
            val request = sessions.startQuickConnect()
            assertFalse(sessions.isQuickConnectApproved(request))
            source.approveQuickConnect(request.code, "enfant")
            assertTrue(sessions.isQuickConnectApproved(request))

            val profile = sessions.signIn(Credentials.QuickConnect(request))

            assertEquals("enfant", profile.user.name)
            assertEquals(
                "enfant",
                sessions.active.value
                    ?.profile
                    ?.user
                    ?.name,
            )
        }

    @Test
    fun `leaving the Wi-Fi moves the open profile to the remote address, and back`() =
        runTest {
            sessions.addServer(address)
            val remote = ServerAddress.of("https://example.com")
            sessions.setAddresses(address, remote)
            sessions.signIn(Credentials.Password("admin", "secret"))
            val library = checkNotNull(sessions.active.value).library

            // The phone goes out: the local address is silent, the remote one answers.
            source.unreachable += address
            assertEquals(ConnectionMode.Remote, sessions.followNetwork()?.mode)
            assertEquals(
                ConnectionMode.Remote,
                sessions.active.value
                    ?.connection
                    ?.mode,
            )
            // The source of the screens already open follows (the same object, moved).
            assertEquals(library, sessions.active.value?.library)
            assertEquals(listOf(remote), source.moves)
            assertEquals("https://example.com/image/x/Primary?w=1&h=1&tag=t", imageUrl())

            // Back home.
            source.unreachable -= address
            assertEquals(ConnectionMode.Local, sessions.followNetwork()?.mode)
            assertEquals(address, sessions.connection.value?.address)
            assertEquals(listOf(remote, address), source.moves)
        }

    @Test
    fun `no network at all keeps the connection as it was, and says the server is silent`() =
        runTest {
            sessions.addServer(address)
            source.unreachable += address
            assertEquals(address, sessions.followNetwork()?.address)
            // F (M2): without a remote address, nothing to try away from home.
            assertEquals(Reach.Silent(noRemote = true), sessions.reach.value)
            source.unreachable -= address
            sessions.followNetwork()
            assertEquals(Reach.Answers, sessions.reach.value)
        }

    @Test
    fun `away from home with a remote address, the server still answers`() =
        runTest {
            sessions.addServer(address)
            sessions.setAddresses(address, ServerAddress.of("https://example.com"))
            source.unreachable += address
            assertEquals(ConnectionMode.Remote, sessions.followNetwork()?.mode)
            assertEquals(Reach.Answers, sessions.reach.value)
        }

    @Test
    fun `the phone approves the code of a TV for its profile`() =
        runTest {
            sessions.addServer(address)
            sessions.signIn(Credentials.Password("enfant", ""))
            val code = source.requestFromOtherDevice()
            sessions.authorizeQuickConnect(code)
            assertEquals("enfant", source.authorizedCodes[code])
            assertFailsWith<SourceException.QuickConnectExpired> { sessions.authorizeQuickConnect("999999") }
        }

    private fun imageUrl() =
        sessions.imageUrl(
            ImageRef(ItemId("x"), ImageType.Primary, "t"),
            1,
            1,
        )

    // S4: wrong PINs, the wait that follows, and what only an administrator or a PIN may do.

    @Test
    fun `after five wrong PINs a growing wait, kept across restarts`() =
        runTest {
            sessions.addServer(address)
            val admin = sessions.signIn(Credentials.Password("admin", "secret"))
            sessions.setPin(admin, "2580")
            val profile = sessions.profiles().first().single { it.user.name == "admin" }
            repeat(PinThrottle.FREE_ATTEMPTS - 1) {
                assertEquals(PinCheck.Wrong(null), sessions.checkPin(profile, "0000"))
            }
            val first = assertIs<PinCheck.Wrong>(sessions.checkPin(profile, "0000"))
            assertEquals(now.plusSeconds(30), first.lockedUntil)
            // The right PIN is not even checked while the wait lasts, even after a restart.
            val restarted = manager()
            assertEquals(PinCheck.Locked(now.plusSeconds(30)), restarted.checkPin(profile, "2580"))
            assertEquals(now.plusSeconds(30), restarted.pinLockedUntil(profile))
            now = now.plusSeconds(31)
            assertNull(restarted.pinLockedUntil(profile))
            // One more wrong PIN: twice as long.
            val second = assertIs<PinCheck.Wrong>(restarted.checkPin(profile, "1111"))
            assertEquals(now.plusSeconds(60), second.lockedUntil)
            now = now.plusSeconds(61)
            // The right PIN starts over.
            assertEquals(PinCheck.Right, restarted.checkPin(profile, "2580"))
            assertEquals(PinCheck.Wrong(null), restarted.checkPin(profile, "0000"))
        }

    @Test
    fun `the wait grows to an hour, and a clock set back never locks for longer`() =
        runTest {
            assertEquals(kotlin.time.Duration.ZERO, PinThrottle.waitAfter(4))
            assertEquals(30, PinThrottle.waitAfter(5).inWholeSeconds)
            assertEquals(120, PinThrottle.waitAfter(7).inWholeSeconds)
            assertEquals(PinThrottle.LONGEST_WAIT, PinThrottle.waitAfter(50))
            val farAway = now.plusSeconds(10 * PinThrottle.LONGEST_WAIT.inWholeSeconds)
            assertEquals(
                now.plusSeconds(PinThrottle.LONGEST_WAIT.inWholeSeconds),
                PinThrottle.lockedUntil(farAway, now),
            )
        }

    @Test
    fun `only an administrator forgets the server`() =
        runTest {
            sessions.addServer(address)
            sessions.signIn(Credentials.Password("admin", "secret"))
            sessions.signIn(Credentials.Password("enfant", ""))
            assertFailsWith<SourceException.Forbidden> { sessions.forgetServer() }
            assertTrue(source.revokedTokens.isEmpty())
            assertEquals(2, database.profiles().all("home").size)
        }

    @Test
    fun `a profile with a PIN types it again before deleting files`() =
        runTest {
            sessions.addServer(address)
            val admin = sessions.signIn(Credentials.Password("admin", "secret"))
            assertTrue(sessions.mayDelete())
            sessions.setPin(admin, "2580")
            assertTrue(sessions.deletionNeedsPin())
            assertFalse(sessions.mayDelete())
            assertEquals(PinCheck.Wrong(null), sessions.confirmPin("0000"))
            assertFalse(sessions.mayDelete())
            assertEquals(PinCheck.Right, sessions.confirmPin("2580"))
            assertTrue(sessions.mayDelete())
            now = now.plusSeconds(SessionManager.DELETION_WINDOW_SECONDS + 1)
            assertFalse(sessions.mayDelete())
        }

    // S7: a start that never crashes.

    @Test
    fun `a token the Keystore cannot read any more signs that profile out, the app goes on`() =
        runTest {
            sessions.addServer(address)
            sessions.signIn(Credentials.Password("admin", "secret"))
            sessions.setStartupMode(StartupMode.LastProfile)
            val broken =
                object : TokenCipher {
                    override fun encrypt(token: String) = token

                    override fun decrypt(encrypted: String): String = throw ProviderException(
                        "Keystore operation failed",
                    )
                }
            val restarted = manager(broken)
            assertEquals(StartupTarget.Profiles, restarted.start())
            assertFalse(
                restarted
                    .profiles()
                    .first()
                    .single { it.user.name == "admin" }
                    .isSignedIn,
            )
        }

    @Test
    fun `an unexpected failure at start is a screen, never a crash`() =
        runTest {
            sessions.addServer(address)
            val failing =
                SessionManager(
                    connector = InMemorySource(server = home, serverAt = { throw IllegalStateException("disk") }),
                    servers = ServerRepository(database.servers()),
                    profiles = ProfileRepository(database.profiles(), ReversingCipher()),
                    preferences = preferences,
                    resolver =
                        AddressResolver(
                            InMemorySource(server = home, serverAt = { throw IllegalStateException("disk") }),
                        ),
                )
            val target = assertIs<StartupTarget.Failed>(failing.start())
            assertIs<SourceException.Unexpected>(target.error)
            assertNull(failing.connection.value)
        }

    @Test
    fun `a settings file cut short starts over`() =
        runTest {
            val file =
                File(createTempDirectory().toFile(), "broken.preferences_pb").apply {
                    writeBytes(byteArrayOf(1, 2, 3, 4, 5))
                }
            val store = preferencesStore(scope) { file }
            assertNull(AppPreferences(store).lastServerId())
        }
}
