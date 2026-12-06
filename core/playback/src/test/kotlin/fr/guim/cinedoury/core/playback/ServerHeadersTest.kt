package fr.guim.cinedoury.core.playback

import android.net.Uri
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The token of the profile goes to the server only (L15). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ServerHeadersTest {
    private val token = mapOf("Authorization" to "MediaBrowser Token=\"secret\"")
    private val stream = "http://192.0.2.10:8096/Videos/1/stream?static=true"

    private fun headersFor(
        address: String,
        servers: List<String?> = listOf(stream),
    ) = ServerHeaders.of(Uri.parse(address), token, servers)

    @Test
    fun theStreamAndItsSubtitlesOnTheServerCarryTheToken() {
        assertEquals(token, headersFor("http://192.0.2.10:8096/Videos/1/master.m3u8"))
        assertEquals(token, headersFor("HTTP://192.0.2.10:8096/Videos/1/1/Subtitles/3/0/Stream.srt"))
    }

    @Test
    fun anotherHostAPortOrAnotherSchemeGetsNothing() {
        assertTrue(headersFor("https://subtitles.example.com/film.srt").isEmpty())
        assertTrue(headersFor("http://192.0.2.10:8097/Videos/1/stream").isEmpty())
        assertTrue(headersFor("https://192.0.2.10:8096/Videos/1/stream").isEmpty())
        assertTrue(headersFor("http://192.0.2.11:8096/Videos/1/stream").isEmpty())
    }

    @Test
    fun theAddressOfNowCountsAndImpliedPortsAreWritten() {
        val servers = listOf(stream, "https://media.example.com")
        assertEquals(token, headersFor("https://media.example.com:443/Videos/1/hls1/main/0.mp4", servers))
        assertTrue(headersFor("http://media.example.com/Videos/1/stream", servers).isEmpty())
        assertTrue(headersFor("http://192.0.2.10:8096/x", listOf(null)).isEmpty())
    }
}
