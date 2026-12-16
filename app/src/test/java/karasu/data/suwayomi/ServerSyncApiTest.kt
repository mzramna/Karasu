package karasu.data.suwayomi

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The client speaks only the official Suwayomi-Server API: GraphQL plus the chapter download route. */
class ServerSyncApiTest {

    private fun api(server: FakeServer, secondary: String = "", on: Boolean = true): ServerSyncApi {
        val reachability = ServerReachability()
        return ServerSyncApi(
            transport = ServerTransport(
                config = { ServerConfig(server.url, secondary, "", "") },
                baseClient = OkHttpClient(),
                reachability = reachability,
            ),
            reachability = reachability,
            isSwitchedOn = { on },
        )
    }

    private fun reply(body: String, code: Int = 200) = FakeServer.Reply(code, body)

    @Test
    fun `health asks the server about itself through graphql`() = runBlocking {
        FakeServer { reply("""{"data":{"aboutServer":{"name":"Suwayomi","version":"v2.1.0","buildType":"Stable"}}}""") }.use { server ->
            val result = api(server).health()
            assertEquals("v2.1.0", result.version)
            assertEquals(ServerOrigin.PRIMARY, result.origin)
            assertTrue(result.latencyMs >= 0)
            assertEquals("/api/graphql", server.requests.single().path)
            assertTrue(server.requests.single().body.contains("aboutServer"))
        }
    }

    @Test
    fun `a 401 on health says to check the credentials`() {
        FakeServer { reply("", 401) }.use { server ->
            val e = assertThrows(ServerApiException::class.java) { runBlocking { api(server).health() } }
            assertEquals(401, e.code)
            assertTrue(e.message!!.contains("username and password"))
        }
    }

    @Test
    fun `graphql errors are raised even on an HTTP 200`() {
        FakeServer { reply("""{"data":null,"errors":[{"message":"nope"}]}""") }.use { server ->
            val e = assertThrows(ServerApiException::class.java) { runBlocking { api(server).categories() } }
            assertTrue(e.message!!.contains("nope"))
        }
    }

    @Test
    fun `the library walk follows pages and decodes categories, chapters and meta`() = runBlocking {
        var page = 0
        FakeServer {
            page++
            val next = page == 1
            reply(
                """{"data":{"mangas":{"nodes":[{"id":$page,"sourceId":"3","url":"/m$page","inLibraryAt":"1700000000",
                   "categories":{"nodes":[{"id":4}]},
                   "meta":[{"key":"karasu.notes","value":"n"}],
                   "chapters":{"nodes":[{"id":9,"url":"/c","isRead":true,"isBookmarked":true,"lastPageRead":12,"lastReadAt":"5"}]}}],
                   "pageInfo":{"hasNextPage":$next}}}}""",
            )
        }.use { server ->
            val seen = mutableListOf<RemoteManga>()
            api(server).forEachLibraryPage { seen += it }
            assertEquals(listOf("/m1", "/m2"), seen.map { it.url })
            val first = seen.first()
            assertEquals(setOf(4), first.categoryIds)
            assertEquals(1_700_000_000L, first.inLibraryAt)
            assertEquals("n", first.meta["karasu.notes"])
            assertEquals(12, first.chapters.single().lastPageRead)
            assertTrue(first.chapters.single().isBookmarked)
            assertTrue(server.requests[1].body.contains(""""offset":1"""))
        }
    }

    @Test
    fun `chapter updates go out in one aliased document per batch`() = runBlocking {
        FakeServer { reply("""{"data":{}}""") }.use { server ->
            api(server).updateChapters(
                listOf(
                    ServerSyncApi.ChapterPatch(10, isRead = true, isBookmarked = false, lastPageRead = 3),
                    ServerSyncApi.ChapterPatch(11, isRead = false, isBookmarked = true, lastPageRead = 8),
                ),
            )
            val body = server.requests.single().body
            assertTrue(body.contains("c0: updateChapter"))
            assertTrue(body.contains("c1: updateChapter"))
            assertTrue(body.contains(""""id1":11"""))
            assertTrue(body.contains(""""lastPageRead":8"""))
            assertTrue(body.contains(""""isBookmarked":true"""))
        }
    }

    @Test
    fun `a work is looked up by source and url, the source sent as a string`() = runBlocking {
        FakeServer { reply("""{"data":{"mangas":{"nodes":[{"id":7,"inLibrary":false}]}}}""") }.use { server ->
            val found = api(server).findManga(9223372036854775807L, "/manga/x")!!
            assertEquals(7, found.id)
            assertFalse(found.inLibrary)
            assertTrue(server.requests.single().body.contains(""""sourceId":"9223372036854775807""""))
        }
    }

    @Test
    fun `a work the server never saw is null`() = runBlocking {
        FakeServer { reply("""{"data":{"mangas":{"nodes":[]}}}""") }.use { server ->
            assertNull(api(server).findManga(1L, "/m"))
        }
    }

    @Test
    fun `a chapter archive comes from the official download route, and 404 is null`() = runBlocking {
        var stored = false
        FakeServer { if (stored) FakeServer.Reply(200, "CBZ", "application/zip") else reply("", 404) }.use { server ->
            val api = api(server)
            assertNull(api.download("/api/v1/chapter/5/download") { _, _ -> "never" })
            stored = true
            val text = api.download("/api/v1/chapter/5/download") { stream, length -> stream.readBytes().decodeToString() + ":$length" }
            assertEquals("CBZ:3", text)
            assertEquals("/api/v1/chapter/5/download", server.requests.last().path)
        }
    }

    @Test
    fun `background work needs both the switch and an address`() {
        FakeServer { reply("{}") }.use { server ->
            assertTrue(api(server).isEnabled)
            assertFalse(api(server, on = false).isEnabled)
            assertTrue(api(server, on = false).isConfigured)
        }
    }

    @Test
    fun `installed extensions are filtered and named ones asked with a filter`() = runBlocking {
        FakeServer {
            reply("""{"data":{"extensions":{"nodes":[{"pkgName":"eu.a","isInstalled":true},{"pkgName":"eu.b","isInstalled":false}]}}}""")
        }.use { server ->
            val api = api(server)
            assertEquals(listOf("eu.a"), api.installedExtensions().map { it.pkgName })
            assertEquals(listOf("eu.a", "eu.b"), api.extensionsNamed(listOf("eu.a", "eu.b")).map { it.pkgName })
            assertEquals(emptyList<Any>(), api.extensionsNamed(emptyList()), "nothing to ask, nothing sent")
            assertEquals(2, server.requests.size)
            assertTrue(server.requests[1].body.contains(""""pkgNames":["eu.a","eu.b"]"""))
        }
    }

    @Test
    fun `an extension is installed on the server by its package name`() = runBlocking {
        FakeServer { reply("""{"data":{"updateExtension":{"extension":{"pkgName":"eu.a"}}}}""") }.use { server ->
            api(server).installExtension("eu.a")
            assertTrue(server.requests[0].body.contains("updateExtension"))
            assertTrue(server.requests[0].body.contains(""""id":"eu.a""""))
        }
    }

    @Test
    fun `a server path keeps the subpath the server is mounted under`() {
        val base = okhttp3.HttpUrl.Builder().scheme("http").host("h").addPathSegment("suwayomi").build()
        assertEquals("http://h/suwayomi/api/v1/chapter/1/download", base.resolvePath("/api/v1/chapter/1/download").toString())
        assertEquals("http://h/suwayomi/api/graphql", base.graphqlEndpoint().toString())
    }
}
