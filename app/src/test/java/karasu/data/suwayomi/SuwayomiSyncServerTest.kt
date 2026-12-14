package karasu.data.suwayomi

import karasu.domain.suwayomi.ServerPreferences
import karasu.domain.sync.InMemoryPreferenceStore
import karasu.domain.sync.models.SyncManga
import karasu.domain.sync.models.SyncPayload
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The Suwayomi adapter reconciles in the app; these pin the library rules that decide what is added or removed. */
class SuwayomiSyncServerTest {

    private val preferences = ServerPreferences(InMemoryPreferenceStore())

    /** A server whose library is empty and that knows the work only from browsing (a row not in its library). */
    private fun browsedOnly(): FakeServer {
        var inLibrary = false
        return FakeServer { request ->
            val body = request.body
            val data = when {
                "KarasuCategories" in body -> """{"categories":{"nodes":[]}}"""
                "KarasuLibrary" in body -> if (inLibrary) {
                    """{"mangas":{"nodes":[{"id":7,"sourceId":"3","url":"/m"}],"pageInfo":{"hasNextPage":false}}}"""
                } else {
                    """{"mangas":{"nodes":[],"pageInfo":{"hasNextPage":false}}}"""
                }
                "KarasuFindManga" in body -> """{"mangas":{"nodes":[{"id":7,"inLibrary":$inLibrary}]}}"""
                "KarasuSetInLibrary" in body -> {
                    inLibrary = body.contains(""""inLibrary":true""")
                    """{"updateManga":{"clientMutationId":null}}"""
                }
                "KarasuManga" in body -> """{"manga":{"id":7,"sourceId":"3","url":"/m"}}"""
                "KarasuExtensionStores" in body -> """{"extensionStores":{"nodes":[]}}"""
                "KarasuInstalledExtensions" in body -> """{"extensions":{"nodes":[]}}"""
                else -> "{}"
            }
            FakeServer.Reply(200, """{"data":$data}""")
        }
    }

    private fun server(fake: FakeServer): SuwayomiSyncServer {
        val reachability = ServerReachability()
        val api = ServerSyncApi(
            ServerTransport({ ServerConfig(fake.url, "", "", "") }, OkHttpClient(), reachability),
            reachability,
        )
        return SuwayomiSyncServer(api, preferences) { 10_000L }
    }

    private val work = SyncManga(sourceId = 3, url = "/m", title = "Work", updatedAt = 1_000L)

    @Test
    fun `a work the server only browsed is added to its library, not taken off the device`() = runBlocking {
        browsedOnly().use { fake ->
            val result = server(fake).reconcile(SyncPayload(lastSyncAt = 5_000L, mangas = listOf(work)))

            assertEquals(listOf("/m"), result.mangas.map { it.url })
            assertTrue(fake.requests.any { "KarasuSetInLibrary" in it.body && """"inLibrary":true""" in it.body })
            assertEquals(setOf("3|/m"), preferences.state.serverLibraryKeys().get())
        }
    }

    @Test
    fun `a work that was in the server's library at the last sync and is not anymore was removed there`() = runBlocking {
        preferences.state.serverLibraryKeys().set(setOf("3|/m"))
        browsedOnly().use { fake ->
            val result = server(fake).reconcile(SyncPayload(lastSyncAt = 5_000L, mangas = listOf(work)))

            assertTrue(result.mangas.isEmpty(), "the device applies the server's removal")
            assertFalse(fake.requests.any { "KarasuSetInLibrary" in it.body })
            assertEquals(emptySet<String>(), preferences.state.serverLibraryKeys().get())
        }
    }
}
