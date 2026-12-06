package fr.guim.cinedoury.core.playback

import android.net.Uri

/**
 * Which requests of the player carry the headers of the source (L15, `SPEC.md` § 4.33): those to the
 * server only, where the stream comes from or the address the session uses now (a phone that moved).
 * A subtitle file elsewhere, or anything at another scheme, host or port, gets none: the token of the
 * profile stays with the server.
 */
internal object ServerHeaders {
    /** [headers] for a request to [uri] when it goes to one of [servers] (addresses), else none. */
    fun of(
        uri: Uri,
        headers: Map<String, String>,
        servers: List<String?>,
    ): Map<String, String> {
        if (headers.isEmpty()) return emptyMap()
        val target = origin(uri) ?: return emptyMap()
        val server = servers.any { address -> address != null && origin(Uri.parse(address)) == target }
        return if (server) headers else emptyMap()
    }

    /** `http://192.0.2.10:8096`: the scheme, host and port of [uri], the port written even when implied. */
    fun origin(uri: Uri): String? {
        val scheme = uri.scheme?.lowercase()
        val host = uri.host?.lowercase()
        val port = uri.port.takeIf { it >= 0 } ?: DEFAULT_PORTS[scheme]
        return if (host == null || port == null) null else "$scheme://$host:$port"
    }

    private val DEFAULT_PORTS = mapOf("http" to 80, "https" to 443)
}
