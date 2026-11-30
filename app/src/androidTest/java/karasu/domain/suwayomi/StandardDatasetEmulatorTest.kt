package karasu.domain.suwayomi

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.database.models.Category
import eu.kanade.tachiyomi.data.database.models.create
import karasu.domain.category.interactor.GetCategories
import karasu.domain.category.interactor.InsertCategories
import karasu.domain.category.interactor.SetMangaCategories
import karasu.domain.chapter.interactor.GetChapter
import karasu.domain.chapter.interactor.UpdateChapter
import karasu.domain.chapter.models.ChapterUpdate
import karasu.domain.manga.interactor.GetManga
import karasu.domain.suwayomi.interactor.SyncSuwayomiServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * The app, running on a real Android (an emulator), syncing with the fake Suwayomi (`scripts/fake-suwayomi/server.py`) and
 * its standard data: the test passes when the standard data arrives in the app's own database, and when what the app does
 * arrives at the server. The app is the real one: its dependency injection, its database, its HTTP stack.
 *
 * The fake server's address is the instrumentation argument `fakeUrl` (from the emulator the host is 10.0.2.2):
 *   ./gradlew :app:connectedStandardDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.fakeUrl=http://10.0.2.2:4600
 */
@RunWith(AndroidJUnit4::class)
class StandardDatasetEmulatorTest {

    private val args = InstrumentationRegistry.getArguments()
    private val url = args.getString("fakeUrl") ?: "http://10.0.2.2:4600"
    private val user = args.getString("fakeUser") ?: "karasu"
    private val pass = args.getString("fakePass") ?: "standard"
    private val http = OkHttpClient()

    private fun get(path: String): JsonObject =
        http.newCall(Request.Builder().url("$url$path").build()).execute().use { Json.parseToJsonElement(it.body!!.string()).jsonObject }

    private fun reset() {
        val request = Request.Builder().url("$url/__reset").post("{}".toRequestBody()).build()
        http.newCall(request).execute().use { check(it.isSuccessful) { "the fake server did not reset: ${it.code}" } }
    }

    private fun strings(array: kotlinx.serialization.json.JsonArray) = array.map { it.jsonPrimitive.content }

    @Test
    fun standardDataArrivesAndWhatTheAppDoesArrivesOnTheServer() = runBlocking(Dispatchers.IO) {
        reset() // always from the standard data
        val expected = get("/__expected")

        val preferences = Injekt.get<ServerPreferences>()
        preferences.enabled().set(true)
        preferences.primaryUrl().set(url)
        preferences.username().set(user)
        preferences.password().set(pass)
        preferences.syncCategories().set(true)
        preferences.syncProgress().set(true)
        preferences.syncHistory().set(true)

        val sync = Injekt.get<SyncSuwayomiServer>()
        val getManga = Injekt.get<GetManga>()
        val getChapter = Injekt.get<GetChapter>()
        val getCategories = Injekt.get<GetCategories>()

        // ---- the server's standard data reaches the app's database
        val first = sync.await()
        assertTrue("no errors: ${first.errors}", first.errors.isEmpty())

        val works = expected["mangas"]!!.jsonArray.map { it.jsonObject }
        val library = getManga.awaitFavorites()
        for (work in works) {
            val workUrl = work["url"]!!.jsonPrimitive.content
            val manga = library.firstOrNull { it.url == workUrl }
            assertTrue("the work $workUrl is in the library", manga != null)
            assertEquals("title of $workUrl", work["title"]!!.jsonPrimitive.content, manga!!.title)
            assertEquals(
                "categories of $workUrl",
                strings(work["categories"]!!.jsonArray).toSet(),
                getCategories.awaitByMangaId(manga.id).map { it.name }.toSet(),
            )
            val chapters = getChapter.awaitAllRaw(manga.id!!, false).sortedBy { it.url }
            val wanted = work["chapters"]!!.jsonArray.map { it.jsonObject }.sortedBy { it["url"]!!.jsonPrimitive.content }
            assertEquals("chapters of $workUrl", wanted.map { it["url"]!!.jsonPrimitive.content }, chapters.map { it.url })
            assertEquals("chapter names of $workUrl", wanted.map { it["name"]!!.jsonPrimitive.content }, chapters.map { it.name })
            assertEquals("read state of $workUrl", wanted.map { it["isRead"]!!.jsonPrimitive.boolean }, chapters.map { it.read })
        }
        assertEquals(works.size, library.count { work -> works.any { it["url"]!!.jsonPrimitive.content == work.url } })
        val categoryNames = getCategories.await().map { it.name }.toSet()
        assertTrue("the categories the server has: $categoryNames", categoryNames.containsAll(strings(expected["categories"]!!.jsonArray)))

        // ---- a second sync has nothing to do
        val second = sync.await()
        assertTrue("nothing to do the second time: $second", second.isIdle && second.errors.isEmpty())

        // ---- what the app does arrives on the server
        val gamma = getManga.awaitFavorites().first { it.url == "/std/gamma" }
        val categoryId = Injekt.get<InsertCategories>().awaitOne(Category.create("Phone-Only"))
        Injekt.get<SetMangaCategories>().await(gamma.id, listOf(categoryId!!))
        val alphaC2 = getChapter.awaitAllRaw(getManga.awaitFavorites().first { it.url == "/std/alpha" }.id!!, false).first { it.url == "/std/alpha/c2" }
        Injekt.get<UpdateChapter>().awaitAll(listOf(ChapterUpdate(id = alphaC2.id!!, read = true, lastPageRead = 2L)))
        val third = sync.await()
        assertTrue("no errors: ${third.errors}", third.errors.isEmpty())

        val state = get("/__state")
        val serverCategories = state["categories"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertTrue("the category made on the app is on the server: $serverCategories", "Phone-Only" in serverCategories)
        fun serverWork(workUrl: String) = state["mangas"]!!.jsonArray.map { it.jsonObject }.first { it["url"]!!.jsonPrimitive.content == workUrl }
        assertEquals("Gamma is in it on the server", setOf("Phone-Only"), strings(serverWork("/std/gamma")["categories"]!!.jsonArray).toSet())
        val serverAlphaC2 = serverWork("/std/alpha")["chapters"]!!.jsonArray.map { it.jsonObject }.first { it["url"]!!.jsonPrimitive.content == "/std/alpha/c2" }
        assertTrue("the chapter read on the app is read on the server", serverAlphaC2["isRead"]!!.jsonPrimitive.boolean)
        assertEquals("and on the page the app left it", 2, serverAlphaC2["lastPageRead"]!!.jsonPrimitive.content.toInt())
        assertTrue("the server saw the app announce itself", strings(state["devices"]!!.jsonArray).isNotEmpty())
    }
}
