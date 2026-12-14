package karasu.data.koreader

import eu.kanade.tachiyomi.network.NetworkHelper
import io.mockk.every
import io.mockk.mockk
import karasu.data.suwayomi.FakeServer
import karasu.domain.koreader.KoreaderPreferences
import karasu.domain.sync.InMemoryPreferenceStore
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The Yatagarasu container: Bearer key, LAN address with a fallback, and the wake/retry rules. */
class KoreaderApiTest {

    private val preferences = KoreaderPreferences(InMemoryPreferenceStore())

    private fun api(): KoreaderApi {
        val network = mockk<NetworkHelper>()
        every { network.client } returns OkHttpClient()
        return KoreaderApi(preferences, network)
    }

    private val shelfBody = """{"entries":[{"chapterId":3,"chapterUrl":"/c/3","read":true}]}"""

    @Test
    fun `the shelf is the container's, with its bearer key`() = runBlocking {
        FakeServer { FakeServer.Reply(200, shelfBody) }.use { container ->
            preferences.serverUrl().set(container.url + "/")
            preferences.apiKey().set("key-123")

            val api = api()
            assertTrue(api.isConfigured)
            // reading the answer needs the app's Koin (not started in a unit test); the request is what matters here
            runCatching { api.shelf() }

            val request = container.requests.single()
            assertEquals("/api/shelf", request.path)
            assertEquals("Bearer key-123", request.headers["authorization"])
        }
    }

    @Test
    fun `no address means nothing is configured`() {
        assertFalse(api().isConfigured)
        preferences.fallbackServerUrl().set("http://fallback.invalid")
        assertTrue(api().isConfigured)
    }

    @Test
    fun `wake splash HTML extracts title instead of dumping CSS`() {
        val html = """
            <!doctype html>
            <html lang="pt-BR">
            <head>
              <meta charset="utf-8">
              <style>body { background: #0d1117; color: #c9d1d9; }</style>
              <title>
                acordando
                Yatagarasu...
              </title>
            </head>
            <body><h1>Starting container</h1></body>
            </html>
        """.trimIndent()

        assertEquals("HTTP 503 (acordando Yatagarasu...)", KoreaderApi.formatHttpError(503, html))
    }

    @Test
    fun `HTML without a title returns status code only`() {
        val html = "<html><body>502 Bad Gateway</body></html>"
        assertEquals("HTTP 502", KoreaderApi.formatHttpError(502, html))
    }

    @Test
    fun `plain error bodies collapse whitespace and cap length`() {
        assertEquals("HTTP 401", KoreaderApi.formatHttpError(401, "   "))
        assertEquals(
            """HTTP 401: {"error":"unauthorized"}""",
            KoreaderApi.formatHttpError(401, """  {"error":"unauthorized"}  """),
        )

        val longBody = "a".repeat(200)
        assertEquals("HTTP 500: ${"a".repeat(120)}", KoreaderApi.formatHttpError(500, longBody))
    }

    @Test
    fun `wake status codes match proxy sleep codes`() {
        for (code in listOf(502, 503, 504, 521, 522, 523, 524)) {
            assertTrue(KoreaderApi.isWakeStatusCode(code), "Expected $code to be treated as wake status")
        }
        for (code in listOf(200, 400, 401, 404, 500)) {
            assertFalse(KoreaderApi.isWakeStatusCode(code), "Expected $code not to be treated as wake status")
        }
    }

    @Test
    fun `transient wake exceptions detect wrapped timeout and connect errors`() {
        assertTrue(KoreaderApi.isTransientWakeException(SocketTimeoutException("timeout")))
        assertTrue(KoreaderApi.isTransientWakeException(ConnectException("Connection refused")))
        assertTrue(KoreaderApi.isTransientWakeException(IOException("wrapped", SocketTimeoutException("timeout"))))
        assertTrue(KoreaderApi.isTransientWakeException(IOException("wrapped", ConnectException("refused"))))
        assertFalse(KoreaderApi.isTransientWakeException(IOException("HTTP 500")))
    }

    @Test
    fun `POST is only resent when it surely never ran`() {
        assertTrue(KoreaderApi.canRetry("POST", 502))
        assertTrue(KoreaderApi.canRetry("POST", 503))
        assertFalse(KoreaderApi.canRetry("POST", 504))
        assertFalse(KoreaderApi.canRetry("POST", 522))
        assertTrue(KoreaderApi.canRetry("GET", 504))
        assertFalse(KoreaderApi.canRetry("GET", 500))
        assertTrue(KoreaderApi.canRetry("POST", IOException("w", ConnectException("refused"))))
        assertFalse(KoreaderApi.canRetry("POST", SocketTimeoutException("timeout")))
        assertTrue(KoreaderApi.canRetry("GET", SocketTimeoutException("timeout")))
    }
}
