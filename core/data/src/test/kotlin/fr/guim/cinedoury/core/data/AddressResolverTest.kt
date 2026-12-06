package fr.guim.cinedoury.core.data

import fr.guim.cinedoury.core.data.prefs.NetworkMode
import fr.guim.cinedoury.core.data.server.AddressResolver
import fr.guim.cinedoury.core.model.ServerInfo
import fr.guim.cinedoury.core.source.ServerAddress
import fr.guim.cinedoury.core.source.SourceException
import fr.guim.cinedoury.core.source.fake.InMemorySource
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AddressResolverTest {
    private val local = ServerAddress.of("http://192.0.2.10:8096")
    private val remote = ServerAddress.of("https://example.com")
    private val home = ServerInfo(id = "home", name = "Maison", version = "12.3.0")
    private val saved = SavedServer("home", "Maison", "12.3.0", local, remote)

    @Test
    fun `local address first`() =
        runTest {
            val connection = AddressResolver(InMemorySource(server = home)).resolve(saved)
            assertEquals(local, connection.address)
            assertEquals(ConnectionMode.Local, connection.mode)
        }

    @Test
    fun `remote address when the local one does not answer`() =
        runTest {
            val source = InMemorySource(server = home).apply { unreachable += local }
            val connection = AddressResolver(source).resolve(saved)
            assertEquals(remote, connection.address)
            assertEquals(ConnectionMode.Remote, connection.mode)
        }

    @Test
    fun `another server on the local address does not count`() =
        runTest {
            val elsewhere = ServerInfo(id = "neighbour", name = "Voisin", version = "12.3.0")
            val source = InMemorySource(server = home, serverAt = { if (it == local) elsewhere else home })
            assertEquals(remote, AddressResolver(source).resolve(saved).address)
        }

    @Test
    fun `nothing answers`() =
        runTest {
            val source = InMemorySource(server = home).apply { unreachable += setOf(local, remote) }
            assertFailsWith<SourceException.Unreachable> { AddressResolver(source).resolve(saved) }
            assertFailsWith<SourceException.Unreachable> {
                AddressResolver(source).resolve(saved.copy(remoteAddress = null))
            }
        }

    @Test
    fun `a server too old says more than silence`() =
        runTest {
            val old =
                InMemorySource(server = home.copy(version = "10.11.2"), serverAt = {
                    throw SourceException.Incompatible("10.11.2", "12.3.0")
                })
            assertFailsWith<SourceException.Incompatible> { AddressResolver(old).resolve(saved) }
        }

    @Test
    fun `local only never goes out through the remote address`() =
        runTest {
            val source = InMemorySource(server = home).apply { unreachable += local }
            assertFailsWith<SourceException.Unreachable> {
                AddressResolver(source).resolve(saved, NetworkMode.LocalOnly)
            }
            val connection = AddressResolver(InMemorySource(server = home)).resolve(saved, NetworkMode.LocalOnly)
            assertEquals(local, connection.address)
        }

    @Test
    fun `remote only skips the local address`() =
        runTest {
            val connection = AddressResolver(InMemorySource(server = home)).resolve(saved, NetworkMode.RemoteOnly)
            assertEquals(remote, connection.address)
            assertEquals(ConnectionMode.Remote, connection.mode)
            val noRemote =
                AddressResolver(
                    InMemorySource(server = home),
                ).resolve(saved.copy(remoteAddress = null), NetworkMode.RemoteOnly)
            assertEquals(local, noRemote.address)
        }

    // S1: the phone joins any network, where the public id of the server proves nothing.

    private val phone = { source: InMemorySource -> AddressResolver(source, roaming = true) }

    @Test
    fun `the phone in automatic never tries the cleartext local address when an https one exists`() =
        runTest {
            val source = InMemorySource(server = home)
            val connection = phone(source).resolve(saved)
            assertEquals(remote, connection.address)
            assertEquals(ConnectionMode.Remote, connection.mode)
            assertEquals(listOf(remote), source.serverInfoCalls)
            // Even when the remote address is silent: no fallback to the cleartext one.
            source.unreachable += remote
            assertFailsWith<SourceException.Unreachable> { phone(source).resolve(saved) }
            assertEquals(listOf(remote, remote), source.serverInfoCalls)
        }

    @Test
    fun `the phone without a remote address keeps the local one`() =
        runTest {
            val connection = phone(InMemorySource(server = home)).resolve(saved.copy(remoteAddress = null))
            assertEquals(local, connection.address)
        }

    @Test
    fun `the phone with a cleartext remote address tries both, as before`() =
        runTest {
            val cleartext = ServerAddress.of("http://203.0.113.5:8096")
            val connection = phone(InMemorySource(server = home)).resolve(saved.copy(remoteAddress = cleartext))
            assertEquals(local, connection.address)
        }

    @Test
    fun `the phone with an https local address tries it first`() =
        runTest {
            val secureLocal = ServerAddress.of("https://jellyfin.example.com")
            val connection = phone(InMemorySource(server = home)).resolve(saved.copy(localAddress = secureLocal))
            assertEquals(secureLocal, connection.address)
            assertEquals(ConnectionMode.Local, connection.mode)
        }

    @Test
    fun `the phone in local only uses the local address the user chose`() =
        runTest {
            val connection = phone(InMemorySource(server = home)).resolve(saved, NetworkMode.LocalOnly)
            assertEquals(local, connection.address)
        }

    @Test
    fun `the phone in remote only uses the remote address`() =
        runTest {
            val source = InMemorySource(server = home)
            assertEquals(remote, phone(source).resolve(saved, NetworkMode.RemoteOnly).address)
            assertEquals(listOf(remote), source.serverInfoCalls)
        }

    @Test
    fun `the TV in automatic keeps the local address first`() =
        runTest {
            val source = InMemorySource(server = home)
            assertEquals(local, AddressResolver(source).resolve(saved).address)
            assertEquals(listOf(local), source.serverInfoCalls)
            assertEquals(local, AddressResolver(source).resolve(saved.copy(remoteAddress = null)).address)
        }
}
