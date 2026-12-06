package fr.guim.cinedoury.tv

import android.os.Looper
import fr.guim.cinedoury.core.data.SessionManager
import fr.guim.cinedoury.core.data.di.dataModule
import fr.guim.cinedoury.core.data.search.RequestServer
import fr.guim.cinedoury.core.data.search.RequestSettings
import fr.guim.cinedoury.core.data.security.TokenCipher
import fr.guim.cinedoury.core.model.RequestCandidate
import fr.guim.cinedoury.core.model.RequestSeason
import fr.guim.cinedoury.core.model.RequestStatus
import fr.guim.cinedoury.core.model.ServerInfo
import fr.guim.cinedoury.core.source.Credentials
import fr.guim.cinedoury.core.source.MediaRequests
import fr.guim.cinedoury.core.source.RequestConnector
import fr.guim.cinedoury.core.source.ServerAddress
import fr.guim.cinedoury.core.source.SourceConnector
import fr.guim.cinedoury.core.source.fake.InMemorySource
import fr.guim.cinedoury.feature.search.SeerrProblem
import fr.guim.cinedoury.feature.search.SeerrSettingsViewModel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** S5: the key of Seerr never goes to another address, and only an administrator sees it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SeerrSettingsSecurityTest {
    private val context = RuntimeEnvironment.getApplication()
    private val source =
        InMemorySource(
            server = ServerInfo(id = "home", name = "Maison", version = "12.3.0"),
            accounts = mapOf("admin" to "secret", "enfant" to ""),
        )

    private object PlainCipher : TokenCipher {
        override fun encrypt(token: String) = token

        override fun decrypt(encrypted: String) = encrypted
    }

    private val sessions get() = GlobalContext.get().get<SessionManager>()
    private val requests get() = GlobalContext.get().get<RequestSettings>()

    @Before
    fun koin() {
        stopKoin()
        startKoin {
            allowOverride(true)
            androidContext(context)
            modules(
                dataModule,
                module {
                    single<SourceConnector> { source }
                    single<TokenCipher> { PlainCipher }
                },
            )
        }
    }

    /** Records where each key was sent. */
    private val checked = mutableListOf<Pair<String, String>>()
    private val connector =
        object : RequestConnector {
            override fun open(
                address: String,
                apiKey: String,
                mediaUserId: String?,
            ): MediaRequests {
                checked += address to apiKey
                return object : MediaRequests {
                    override suspend fun check() = "2.7.3"

                    override suspend fun search(
                        query: String,
                        language: String,
                    ) = emptyList<RequestCandidate>()

                    override suspend fun seasons(
                        tmdbId: Int,
                        language: String,
                    ) = emptyList<RequestSeason>()

                    override suspend fun request(
                        candidate: RequestCandidate,
                        seasons: List<Int>,
                    ) = RequestStatus.None
                }
            }
        }

    @After
    fun stop() = stopKoin()

    private fun signIn(name: String) =
        runBlocking {
            sessions.addServer(ServerAddress.of("http://192.0.2.10:8096"))
            sessions.signIn(Credentials.Password(name, if (name == "admin") "secret" else ""))
            requests.save("home", RequestServer("http://192.0.2.20:5055", "the-key"))
        }

    private fun SeerrSettingsViewModel.settle() {
        repeat(SETTLE_ROUNDS) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(SETTLE_MILLIS)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `another address empties the key, the saved one gives it back`() {
        signIn("admin")
        val viewModel = SeerrSettingsViewModel(sessions, requests, connector).apply { settle() }
        assertEquals("the-key", viewModel.state.value.apiKey)
        viewModel.setAddress("http://203.0.113.9:5055")
        assertEquals("", viewModel.state.value.apiKey)
        viewModel.save()
        viewModel.settle()
        assertEquals(SeerrProblem.Empty, viewModel.state.value.problem)
        assertTrue(checked.isEmpty())
        viewModel.setAddress("http://192.0.2.20:5055")
        assertEquals("the-key", viewModel.state.value.apiKey)
    }

    @Test
    fun `a profile that is not an administrator sees nothing of the key`() {
        signIn("enfant")
        val viewModel = SeerrSettingsViewModel(sessions, requests, connector).apply { settle() }
        assertEquals("", viewModel.state.value.apiKey)
        assertEquals(SeerrProblem.NotAllowed, viewModel.state.value.problem)
        viewModel.setAddress("http://203.0.113.9:5055")
        viewModel.setKey("other")
        viewModel.save()
        viewModel.settle()
        assertTrue(checked.isEmpty())
    }

    private companion object {
        const val SETTLE_ROUNDS = 10
        const val SETTLE_MILLIS = 20L
    }
}
