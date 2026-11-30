package karasu.data.koreader

import eu.kanade.tachiyomi.network.NetworkHelper
import io.mockk.every
import io.mockk.mockk
import karasu.data.suwayomi.FakeServer
import karasu.data.suwayomi.ServerConfig
import karasu.data.suwayomi.ServerReachability
import karasu.data.suwayomi.ServerSyncApi
import karasu.data.suwayomi.ServerTransport
import karasu.domain.koreader.KoreaderPreferences
import karasu.domain.suwayomi.interactor.InMemoryPreferenceStore
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The shelf has two homes: a container of its own (Bearer key, `/api/shelf`) and the Suwayomi server
 * (Basic login with LAN/fallback, `/api/v1/karasu/shelf`). Which one is used is one switch.
 */
class KoreaderApiTest {

    private val preferences = KoreaderPreferences(InMemoryPreferenceStore())

    private fun server(primary: String, secondary: String = ""): ServerSyncApi {
        val reachability = ServerReachability()
        return ServerSyncApi(
            ServerTransport({ ServerConfig(primary, secondary, "karasu", "s3cret") }, OkHttpClient(), reachability),
            reachability,
        )
    }

    private fun api(server: ServerSyncApi): KoreaderApi {
        val network = mockk<NetworkHelper>()
        every { network.client } returns OkHttpClient()
        return KoreaderApi(preferences, network, server)
    }

    private val shelfBody = """{"entries":[{"chapterId":3,"chapterUrl":"/c/3","read":true}]}"""

    @Test
    fun `with the switch off the shelf is the container's, with its bearer key`() = runBlocking {
        FakeServer { FakeServer.Reply(200, shelfBody) }.use { container ->
            preferences.serverUrl().set(container.url + "/")
            preferences.apiKey().set("key-123")

            val api = api(server("http://127.0.0.1:1"))
            assertFalse(api.usesSuwayomi)
            assertTrue(api.isConfigured)
            // reading the answer needs the app's Koin (not started in a unit test); the request is what matters here
            runCatching { api.shelf() }

            val request = container.requests.single()
            assertEquals("/api/shelf", request.path)
            assertEquals("Bearer key-123", request.headers["authorization"])
        }
    }

    @Test
    fun `with the switch on the shelf is the Suwayomi server's, with its login and none of the container's settings`() = runBlocking {
        FakeServer { FakeServer.Reply(200, shelfBody) }.use { suwayomi ->
            preferences.useSuwayomi().set(true)
            preferences.serverUrl().set("http://container.invalid") // must not be used
            preferences.apiKey().set("ignored")

            val api = api(server(suwayomi.url))
            assertTrue(api.usesSuwayomi)
            assertEquals(listOf(3L), api.shelf().map { it.chapterId })
            api.delete(3)

            assertEquals(listOf("/api/v1/karasu/shelf", "/api/v1/karasu/shelf/3"), suwayomi.requests.map { it.path })
            assertEquals("DELETE", suwayomi.requests.last().method)
            suwayomi.requests.forEach {
                assertTrue(it.headers["authorization"]!!.startsWith("Basic "), "the server's login, not the container's key")
            }
        }
    }

    @Test
    fun `in Suwayomi mode the shelf is configured by the server address alone, and follows the fallback`() = runBlocking {
        preferences.useSuwayomi().set(true)
        assertFalse(api(server("")).isShelfConfigured, "no server address, nothing to do")

        FakeServer { FakeServer.Reply(200, shelfBody) }.use { reachable ->
            val api = api(server(FakeServer.deadUrl(), reachable.url))
            assertTrue(api.isShelfConfigured)
            assertEquals(listOf(3L), api.shelf().map { it.chapterId }, "the LAN address is down, the fallback answers")
        }
    }

    @Test
    fun `the connection check in Suwayomi mode reports the server and its database`() = runBlocking {
        val health = """{"status":"ok","serverVersion":"v2.4.9","apiVersion":1,"database":{"type":"POSTGRESQL"},"storage":{"type":"local","path":"/d","freeBytes":1,"totalBytes":2}}"""
        FakeServer { FakeServer.Reply(200, health) }.use { suwayomi ->
            preferences.useSuwayomi().set(true)
            val text = api(server(suwayomi.url)).check()
            assertTrue(text.contains("v2.4.9") && text.contains("POSTGRESQL"), text)
            assertEquals("/api/v1/karasu/health", suwayomi.requests.single().path)
        }
    }

    @Test
    fun `in Suwayomi mode the companion is off while the shelf is on, even with a container address left behind`() {
        preferences.useSuwayomi().set(true)
        preferences.serverUrl().set("http://container.invalid")
        preferences.fallbackServerUrl().set("http://fallback.invalid")

        val api = api(server("http://127.0.0.1:1"))
        assertFalse(api.isConfigured)
        assertTrue(api.isShelfConfigured)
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
