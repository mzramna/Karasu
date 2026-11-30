package karasu.domain.suwayomi.interactor

import eu.kanade.tachiyomi.data.database.models.MangaImpl
import karasu.data.suwayomi.ServerConfig
import karasu.data.suwayomi.ServerReachability
import karasu.data.suwayomi.ServerSyncApi
import karasu.data.suwayomi.ServerTransport
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/**
 * The app's real sync code against the fake Suwayomi (`scripts/fake-suwayomi/server.py`) with its standard data: if the
 * standard data arrives, and what the app sends arrives, the app works. The fake serves its own expectations
 * (`/__expected`, derived from the dataset), so the data lives in one place.
 *
 * Runs only with `KARASU_FAKE_URL` set (and `KARASU_FAKE_USER` / `KARASU_FAKE_PASS`, default karasu / standard):
 *   python3 scripts/fake-suwayomi/server.py --port 4601 &
 *   KARASU_FAKE_URL=http://127.0.0.1:4601 ./gradlew :app:testStandardDebugUnitTest --tests '*FakeSuwayomiStandardDatasetTest'
 */
class FakeSuwayomiStandardDatasetTest {

    private val url = System.getenv("KARASU_FAKE_URL").orEmpty()
    private val user = System.getenv("KARASU_FAKE_USER") ?: "karasu"
    private val pass = System.getenv("KARASU_FAKE_PASS") ?: "standard"
    private val http = OkHttpClient()

    private fun api(deviceId: String): ServerSyncApi {
        val reachability = ServerReachability()
        return ServerSyncApi(
            transport = ServerTransport({ ServerConfig(url, "", user, pass, deviceId) }, http, reachability),
            reachability = reachability,
        )
    }

    private fun reset() {
        val request = Request.Builder().url("$url/__reset").post(okhttp3.RequestBody.create(null, ByteArray(0))).build()
        http.newCall(request).execute().use { check(it.isSuccessful) { "the fake server did not reset: ${it.code}" } }
    }

    private fun get(path: String): JsonObject {
        val response = http.newCall(Request.Builder().url("$url$path").build()).execute()
        return response.use { Json.parseToJsonElement(it.body!!.string()).jsonObject }
    }

    private fun names(array: JsonArray) = array.map { it.jsonPrimitive.content }

    @Test
    fun `the standard data arrives on the app, and what the app does arrives on the server`() {
        assumeTrue(url.isNotEmpty(), "KARASU_FAKE_URL is not set")
        reset() // always from the standard data
        val expected = get("/__expected")
        val phone = LiveDevice("phone", api = api("standard-phone"))

        // ---- the server's standard data reaches the app
        val first = phone.sync()
        assertTrue(first.errors.isEmpty(), "no errors: ${first.errors}")

        val works = expected["mangas"]!!.jsonArray.map { it.jsonObject }
        assertEquals(works.map { it["url"]!!.jsonPrimitive.content }.toSet(), phone.mangas.map { it.url }.toSet(), "the works")
        for (work in works) {
            val workUrl = work["url"]!!.jsonPrimitive.content
            // `title` asks the app's custom-title manager (Injekt); the title the server sent is the raw one
            assertEquals(work["title"]!!.jsonPrimitive.content, (phone.mangaByUrl(workUrl) as MangaImpl).ogTitle, "title of $workUrl")
            assertEquals(names(work["categories"]!!.jsonArray).toSet(), phone.categoryNamesOfUrl(workUrl), "categories of $workUrl")
            val chapters = phone.chaptersByUrl(workUrl).sortedBy { it.url }
            val wanted = work["chapters"]!!.jsonArray.map { it.jsonObject }.sortedBy { it["url"]!!.jsonPrimitive.content }
            assertEquals(wanted.map { it["url"]!!.jsonPrimitive.content }, chapters.map { it.url }, "chapters of $workUrl")
            assertEquals(wanted.map { it["name"]!!.jsonPrimitive.content }, chapters.map { it.name }, "chapter names of $workUrl")
            assertEquals(wanted.map { it["isRead"]!!.jsonPrimitive.boolean }, chapters.map { it.read }, "read state of $workUrl")
        }
        assertEquals(names(expected["categories"]!!.jsonArray).toSet(), phone.categoryNames(), "the categories the server has")

        // ---- a second sync has nothing to do
        val second = phone.sync()
        assertTrue(second.isIdle && second.errors.isEmpty(), "nothing to do the second time: $second")

        // ---- what the app does arrives on the server
        phone.createCategory("Phone-Only")
        phone.setCategoriesByUrl("/std/gamma", "Phone-Only")
        phone.readByUrl("/std/alpha", "/std/alpha/c2", page = 2)
        val third = phone.sync()
        assertTrue(third.errors.isEmpty(), "no errors: ${third.errors}")

        val state = get("/__state")
        val serverCategories = state["categories"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertTrue("Phone-Only" in serverCategories, "the category made on the app is on the server: $serverCategories")
        fun serverWork(workUrl: String) = state["mangas"]!!.jsonArray.map { it.jsonObject }.first { it["url"]!!.jsonPrimitive.content == workUrl }
        assertEquals(setOf("Phone-Only"), names(serverWork("/std/gamma")["categories"]!!.jsonArray).toSet(), "Gamma is in it on the server")
        val alphaC2 = serverWork("/std/alpha")["chapters"]!!.jsonArray.map { it.jsonObject }.first { it["url"]!!.jsonPrimitive.content == "/std/alpha/c2" }
        assertTrue(alphaC2["isRead"]!!.jsonPrimitive.boolean, "the chapter read on the app is read on the server")
        assertEquals(2, alphaC2["lastPageRead"]!!.jsonPrimitive.content.toInt(), "and on the page the app left it")
        assertTrue("standard-phone" in names(state["devices"]!!.jsonArray), "the server saw the app announce itself")
    }
}
