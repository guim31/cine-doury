package fr.guim.cinedoury.core.data.server

import fr.guim.cinedoury.core.data.Connection
import fr.guim.cinedoury.core.data.ConnectionMode
import fr.guim.cinedoury.core.data.SavedServer
import fr.guim.cinedoury.core.data.prefs.NetworkMode
import fr.guim.cinedoury.core.source.FailureLog
import fr.guim.cinedoury.core.source.ServerAddress
import fr.guim.cinedoury.core.source.SourceConnector
import fr.guim.cinedoury.core.source.SourceException
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Chooses the address of a saved server at start (`SPEC.md` § 4.7): the local address first, with
 * a short timeout, then the remote one. An address counts only if the server that answers there is
 * the saved one (same id): on another network, the same local address may lead elsewhere. The
 * setting « Basculement automatique » (`SPEC.md` § 4.17) may keep to one of them.
 *
 * A [roaming] device (the phone, S1, `SPEC.md` § 4.34) joins any network: the id that answers at a
 * cleartext local address is public and proves nothing, and the token would follow in clear. In
 * « Automatique », as soon as the server has an `https://` address, it uses only those; a cleartext
 * address stays for « Réseau local seulement », or when the server has nothing else.
 */
class AddressResolver(
    private val connector: SourceConnector,
    val roaming: Boolean = false,
    private val localTimeout: Duration = 3.seconds,
    private val remoteTimeout: Duration = 10.seconds,
) {
    /** The first address that answers, or the most telling failure if none does. */
    suspend fun resolve(
        server: SavedServer,
        mode: NetworkMode = NetworkMode.Automatic,
    ): Connection {
        val local = Triple(server.localAddress, ConnectionMode.Local, localTimeout)
        val remote = server.remoteAddress?.let { Triple(it, ConnectionMode.Remote, remoteTimeout) }
        val candidates =
            when (mode) {
                NetworkMode.Automatic -> {
                    val both = listOfNotNull(local, remote)
                    if (roaming) secureWhenAny(both) else both
                }

                NetworkMode.LocalOnly -> {
                    listOf(local)
                }

                // Without a remote address, the local one rather than nothing.
                NetworkMode.RemoteOnly -> {
                    listOf(remote ?: local)
                }
            }
        val failures = mutableListOf<SourceException>()
        for ((address, mode, timeout) in candidates) {
            when (val outcome = probe(server, address, timeout)) {
                null -> return Connection(server, address, mode)
                else -> failures += outcome
            }
        }
        throw failures.maxBy { it.weight() }
    }

    /** The `https://` addresses alone when there are some: a cleartext one is tried only for want of them. */
    private fun <T> secureWhenAny(candidates: List<Triple<ServerAddress, ConnectionMode, T>>) =
        candidates.filter { it.first.isSecure }.ifEmpty { candidates }

    /** Null when [server] answers at [address], or why it does not. */
    private suspend fun probe(
        server: SavedServer,
        address: ServerAddress,
        timeout: Duration,
    ): SourceException? =
        try {
            val info = withTimeoutOrNull(timeout) { connector.serverInfo(address) }
            when {
                info == null -> {
                    SourceException.Unreachable().also { FailureLog.warn("No answer in $timeout at $address") }
                }

                info.id != server.id -> {
                    SourceException
                        .NotAServer("Another server (${info.name}) answers at $address")
                        .also { FailureLog.warn("Address resolver: ${it.message}") }
                }

                else -> {
                    null
                }
            }
        } catch (error: SourceException) {
            error
        }

    /** A server too old says more than a server that does not answer. */
    private fun SourceException.weight(): Int =
        when (this) {
            is SourceException.Incompatible -> 2
            is SourceException.NotAServer -> 1
            else -> 0
        }
}
