package karasu.domain.suwayomi.interactor

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertThrows
import eu.kanade.tachiyomi.data.database.models.Category
import eu.kanade.tachiyomi.data.database.models.Chapter
import android.app.Application
import eu.kanade.tachiyomi.data.database.models.create
import eu.kanade.tachiyomi.extension.ExtensionInstallerJob
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.domain.manga.models.Manga
import eu.kanade.tachiyomi.source.SourceManager
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import karasu.data.suwayomi.RemoteCategory
import karasu.data.suwayomi.RemoteExtension
import karasu.data.suwayomi.RemoteChapter
import karasu.data.suwayomi.RemoteManga
import karasu.data.suwayomi.ServerSyncApi
import karasu.domain.category.interactor.GetCategories
import karasu.domain.category.interactor.InsertCategories
import karasu.domain.category.interactor.SetMangaCategories
import karasu.domain.chapter.interactor.GetChapter
import karasu.domain.chapter.interactor.UpdateChapter
import karasu.domain.chapter.models.ChapterUpdate
import karasu.data.suwayomi.ServerApiException
import karasu.domain.extension.repo.interactor.CreateExtensionRepo
import karasu.domain.extension.repo.interactor.DeleteExtensionRepo
import karasu.domain.extension.repo.interactor.GetExtensionRepo
import karasu.domain.extension.repo.model.ExtensionRepo
import karasu.domain.history.interactor.GetHistory
import karasu.domain.history.interactor.UpsertHistory
import karasu.domain.category.interactor.UpdateCategories
import karasu.domain.operations.OpAction
import karasu.domain.operations.OpEntity
import karasu.domain.operations.OperationLog
import karasu.domain.manga.interactor.GetManga
import karasu.domain.manga.interactor.InsertManga
import karasu.domain.manga.interactor.UpdateManga
import karasu.domain.chapter.interactor.InsertChapter
import eu.kanade.tachiyomi.data.cache.CoverCache
import karasu.domain.manga.merged.MergedMangaRepository
import karasu.domain.manga.merged.interactor.MergedSources
import karasu.domain.suwayomi.ServerPreferences
import karasu.domain.suwayomi.models.DeletionEntry
import karasu.domain.suwayomi.models.PlannedRemoval
import karasu.domain.suwayomi.models.RemovalKind
import karasu.domain.suwayomi.models.RemovalSide
import karasu.domain.suwayomi.models.OperationsPage
import karasu.domain.suwayomi.models.DownloadPolicy
import karasu.domain.suwayomi.models.MangaLookup
import karasu.domain.suwayomi.models.MergedSource
import karasu.domain.suwayomi.models.MangaRef
import karasu.domain.suwayomi.models.MergedGroup
import karasu.domain.suwayomi.models.ServerOperation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class SyncSuwayomiServerTest {

    private val api = mockk<ServerSyncApi>(relaxed = true)
    private val preferences = ServerPreferences(InMemoryPreferenceStore())
    private val getManga = mockk<GetManga>(relaxed = true)
    private val getChapter = mockk<GetChapter>(relaxed = true)
    private val updateChapter = mockk<UpdateChapter>(relaxed = true)
    private val getCategories = mockk<GetCategories>(relaxed = true)
    private val insertCategories = mockk<InsertCategories>(relaxed = true)
    private val setMangaCategories = mockk<SetMangaCategories>(relaxed = true)
    private val mergedSources = mockk<MergedSources>(relaxed = true)
    private val mergedRepository = mockk<MergedMangaRepository>(relaxed = true)
    private val downloadManager = mockk<DownloadManager>(relaxed = true)
    private val sourceManager = mockk<SourceManager>(relaxed = true)
    private val getHistory = mockk<GetHistory>(relaxed = true)
    private val upsertHistory = mockk<UpsertHistory>(relaxed = true)
    private val updateCategories = mockk<UpdateCategories>(relaxed = true)
    private val operations = OperationLog(preferences)
    private val getExtensionRepo = mockk<GetExtensionRepo>(relaxed = true)
    private val createExtensionRepo = mockk<CreateExtensionRepo>(relaxed = true)
    private val deleteExtensionRepo = mockk<DeleteExtensionRepo>(relaxed = true)
    private val insertManga = mockk<InsertManga>(relaxed = true)
    private val insertChapter = mockk<InsertChapter>(relaxed = true)
    private val updateManga = mockk<UpdateManga>(relaxed = true)
    private val coverCache = mockk<CoverCache>(relaxed = true)
    private val extensionManager = mockk<ExtensionManager>(relaxed = true)
    private val app = mockk<Application>(relaxed = true)

    private val manga = Manga.create("/m", "Title", 3L).apply { id = 1L }

    private fun sync() = SyncSuwayomiServer(
        api, preferences, getManga, getChapter, updateChapter, getCategories, insertCategories,
        setMangaCategories, mergedSources, mergedRepository, downloadManager, sourceManager, getHistory, upsertHistory,
        updateCategories, operations, getExtensionRepo, createExtensionRepo, deleteExtensionRepo,
        insertManga, insertChapter, updateManga, coverCache, extensionManager, app,
    )

    private fun chapter(id: Long, url: String, read: Boolean = false, page: Int = 0): Chapter =
        Chapter.create().apply {
            this.id = id
            this.url = url
            this.read = read
            this.last_page_read = page
        }

    private fun category(id: Int, name: String): Category = Category.create(name).apply { this.id = id }

    /** Only the parts under test are switched on; everything else is a no-op. */
    @BeforeEach
    fun setUp() {
        every { api.isEnabled } returns true
        coEvery { api.downloadPolicy() } returns DownloadPolicy.SERVER_AND_CLIENTS
        preferences.enabled().set(true)
        preferences.applyRemoteDeletions().set(false)
        preferences.syncMergedSources().set(false)
        preferences.syncCategories().set(false)
        preferences.syncProgress().set(false)
        preferences.syncHistory().set(false)
        preferences.pushLocalDeletions().set(false)
        coEvery { getManga.awaitFavorites() } returns listOf(manga)
        coEvery { api.installedExtensions() } returns emptySet()
        coEvery { api.extensionsNamed(any()) } returns emptyList()
        every { extensionManager.installedExtensionsFlow } returns MutableStateFlow(emptyList())
        every { extensionManager.availableExtensionsFlow } returns MutableStateFlow(emptyList())
        every { extensionManager.untrustedExtensionsFlow } returns MutableStateFlow(emptyList())
    }

    @Test
    fun `an extension installed in the app is installed on the server`() = runBlocking {
        val mango = "eu.kanade.tachiyomi.extension.all.mango"
        coEvery { api.extensionsNamed(any()) } returns listOf(RemoteExtension(mango, isInstalled = false))
        val installed = mockk<Extension.Installed>(relaxed = true)
        every { installed.pkgName } returns mango
        every { extensionManager.installedExtensionsFlow } returns MutableStateFlow(listOf(installed))

        sync().await()

        coVerify { api.installExtension(mango) }
    }

    @Test
    fun `an untrusted extension stays untrusted even if the server has one of the same name`() = runBlocking {
        val mango = "eu.kanade.tachiyomi.extension.all.mango"
        coEvery { api.installedExtensions() } returns setOf(mango)
        val untrusted = mockk<Extension.Untrusted>(relaxed = true)
        every { untrusted.pkgName } returns mango
        every { untrusted.versionCode } returns 7L
        every { untrusted.signatureHash } returns "hash"
        every { extensionManager.untrustedExtensionsFlow } returns MutableStateFlow(listOf(untrusted))

        sync().await()

        coVerify(exactly = 0) { extensionManager.trust(any(), any(), any()) }
    }

    private fun serverLibrary(vararg remote: RemoteManga) {
        coEvery { api.forEachLibraryPage(any(), any()) } coAnswers {
            secondArg<suspend (List<RemoteManga>) -> Unit>().invoke(remote.toList())
        }
    }

    @Test
    fun `nothing runs while sync is off`() = runBlocking {
        every { api.isEnabled } returns false
        sync().await()
        coVerify(exactly = 0) { api.downloadPolicy() }
    }

    @Test
    fun `the download policy is remembered for the downloader`() = runBlocking {
        coEvery { api.downloadPolicy() } returns DownloadPolicy.SERVER_ONLY
        sync().await()
        assertEquals("SERVER_ONLY", preferences.serverDownloadPolicy().get())
    }

    @Test
    fun `progress only moves forward and each side gets what it lacks`() = runBlocking {
        preferences.syncProgress().set(true)
        coEvery { getChapter.awaitAllRaw(1L, false) } returns listOf(
            chapter(10, "/c1", read = false, page = 0), // read on the server
            chapter(11, "/c2", read = true, page = 5), // unread on the server
            chapter(12, "/c3", read = false, page = 2), // identical
            chapter(13, "/only-here"),
        )
        serverLibrary(
            RemoteManga(
                id = 100, sourceId = "3", url = "/m", categoryIds = emptySet(),
                chapters = listOf(
                    RemoteChapter(1001, "/c1", isRead = true, lastPageRead = 9),
                    RemoteChapter(1002, "/c2", isRead = false, lastPageRead = 1),
                    RemoteChapter(1003, "/c3", isRead = false, lastPageRead = 2),
                    RemoteChapter(1004, "/only-there", isRead = true, lastPageRead = 4),
                ),
            ),
        )

        val summary = sync().await()

        coVerify { updateChapter.awaitAll(listOf(ChapterUpdate(id = 10, read = true, lastPageRead = 9))) }
        coVerify { api.updateChapters(listOf(ServerSyncApi.ChapterPatch(1002, true, 5))) }
        assertEquals(1, summary.chaptersPulled)
        assertEquals(1, summary.chaptersPushed)
    }

    @Test
    fun `a page pulled from the server keeps the pages left coherent with the chapter's total`() = runBlocking {
        preferences.syncProgress().set(true)
        coEvery { getChapter.awaitAllRaw(1L, false) } returns listOf(
            chapter(10, "/server-knows"), // never opened here: the server's count is all there is
            chapter(11, "/stale", page = 5).apply { pages_left = 31 }, // the server's count wins over the local one
            chapter(12, "/local-knows", page = 2).apply { pages_left = 24 },
            chapter(13, "/unknown", page = 2).apply { pages_left = 3 }, // the old total no longer holds the page
        )
        serverLibrary(
            RemoteManga(
                id = 100, sourceId = "3", url = "/m", categoryIds = emptySet(),
                chapters = listOf(
                    RemoteChapter(1, "/server-knows", lastPageRead = 6, pageCount = 26),
                    RemoteChapter(2, "/stale", lastPageRead = 12, pageCount = 26),
                    RemoteChapter(3, "/local-knows", lastPageRead = 12),
                    RemoteChapter(4, "/unknown", lastPageRead = 9),
                ),
            ),
        )

        sync().await()

        coVerify {
            updateChapter.awaitAll(
                listOf(
                    ChapterUpdate(id = 10, lastPageRead = 6, pagesLeft = 20),
                    ChapterUpdate(id = 11, lastPageRead = 12, pagesLeft = 14),
                    ChapterUpdate(id = 12, lastPageRead = 12, pagesLeft = 14),
                    ChapterUpdate(id = 13, lastPageRead = 9, pagesLeft = 0),
                ),
            )
        }
    }

    @Test
    fun `a server library manga the device lacks is imported with its chapters`() = runBlocking {
        preferences.syncProgress().set(true)
        coEvery { getManga.awaitByUrlAndSource("/new", 7L) } returns null
        coEvery { insertManga.await(any()) } returns 55L
        coEvery { getChapter.awaitAllRaw(55L, false) } returns emptyList()
        serverLibrary(
            RemoteManga(
                id = 100, sourceId = "7", url = "/new", categoryIds = emptySet(), title = "New",
                chapters = listOf(RemoteChapter(1, "/c1", name = "Ch 1", chapterNumber = 1f)),
            ),
        )

        sync().await()

        coVerify { insertManga.await(withArg { it.url == "/new" && it.favorite }) }
        coVerify { insertChapter.awaitBulk(withArg { it.size == 1 && it[0].url == "/c1" && it[0].manga_id == 55L }) }
    }

    @Test
    fun `the server's cover of an imported manga is kept on the device`() = runBlocking {
        val path = "/api/v1/manga/100/thumbnail"
        preferences.syncProgress().set(true)
        coEvery { getManga.awaitByUrlAndSource("/new", 7L) } returns null
        coEvery { insertManga.await(any()) } returns 55L
        coEvery { getChapter.awaitAllRaw(55L, false) } returns emptyList()
        coEvery { coverCache.getCustomCoverFile(any<Manga>()) } returns java.io.File("/nonexistent/cover")
        coEvery { api.downloadCover(path) } returns byteArrayOf(1, 2, 3)
        serverLibrary(RemoteManga(100, "7", "/new", emptySet(), emptyList(), thumbnailUrl = path))

        sync().await()

        coVerify { coverCache.setCustomCoverToCache(any(), any()) }
    }

    @Test
    fun `a local manga the server does not have is left alone`() = runBlocking {
        preferences.syncProgress().set(true)
        serverLibrary(RemoteManga(100, "3", "/other", emptySet(), listOf(RemoteChapter(1, "/c", true, 3))))
        sync().await()
        coVerify(exactly = 0) { getChapter.awaitAllRaw(1L, any()) }
        coVerify(exactly = 0) { api.updateChapters(any()) }
    }

    @Test
    fun `the first run only learns where the deletion log ends`() = runBlocking {
        preferences.applyRemoteDeletions().set(true)
        coEvery { api.deletions(0) } returns listOf(
            DeletionEntry(3, "3", "/m", "/c1"),
            DeletionEntry(7, "3", "/m", "/c2"),
        )

        sync().await()

        assertEquals(7L, preferences.lastDeletionId().get())
        verify(exactly = 0) { downloadManager.deleteChapters(any(), any(), any(), any()) }
    }

    @Test
    fun `later runs delete the downloaded chapter and move the cursor`() = runBlocking {
        preferences.applyRemoteDeletions().set(true)
        preferences.lastDeletionId().set(7)
        val downloaded = chapter(10, "/c1")
        coEvery { api.deletions(7) } returns listOf(
            DeletionEntry(9, "3", "/m", "/c1"),
            DeletionEntry(10, "3", "/m", "/gone-locally"),
            DeletionEntry(11, "999", "/unknown", "/c"),
        )
        coEvery { getManga.awaitByUrlAndSource("/m", 3L) } returns manga
        coEvery { getChapter.awaitAllRaw(1L, false) } returns listOf(downloaded)
        every { downloadManager.isChapterDownloaded(downloaded, manga, true) } returns true

        val summary = sync().await()

        val deleted = slot<List<Chapter>>()
        verify(exactly = 1) { downloadManager.deleteChapters(capture(deleted), manga, any(), true) }
        assertEquals(listOf(downloaded), deleted.captured)
        assertEquals(11L, preferences.lastDeletionId().get())
        assertEquals(1, summary.deletionsApplied)
    }

    @Test
    fun `categories missing on either side are created there`() = runBlocking {
        preferences.syncCategories().set(true)
        coEvery { getCategories.await() } returns listOf(category(1, "Action"))
        coEvery { api.categories() } returns listOf(
            RemoteCategory(5, "Drama"),
            RemoteCategory(0, "Default", isDefault = true),
        )
        coEvery { api.createCategory("Action") } returns RemoteCategory(6, "Action")
        coEvery { insertCategories.awaitOne(any()) } returns 2L
        serverLibrary()

        val summary = sync().await()

        coVerify { api.createCategory("Action") }
        coVerify(exactly = 0) { api.createCategory("Default") }
        val inserted = slot<Category>()
        coVerify { insertCategories.awaitOne(capture(inserted)) }
        assertEquals("Drama", inserted.captured.name)
        assertEquals(1, summary.categoriesCreatedLocal)
        assertEquals(1, summary.categoriesCreatedRemote)
    }

    private fun linkSetup(localNames: List<String>, remoteIds: Set<Int>) {
        preferences.syncCategories().set(true)
        coEvery { getCategories.await() } returns listOf(category(1, "Action"), category(2, "Drama"))
        coEvery { api.categories() } returns listOf(RemoteCategory(4, "Action"), RemoteCategory(5, "Drama"))
        coEvery { getCategories.awaitByMangaId(1L) } returns localNames.map { name ->
            if (name == "Action") category(1, name) else category(2, name)
        }
        serverLibrary(RemoteManga(100, "3", "/m", remoteIds, emptyList()))
    }

    @Test
    fun `without history category links are unioned both ways`() = runBlocking {
        linkSetup(localNames = listOf("Action"), remoteIds = setOf(5))

        sync().await()

        coVerify { api.updateMangaCategories(100, listOf(4), emptyList()) }
        coVerify { setMangaCategories.await(1L, match { it.toSet() == setOf(1L, 2L) }) }
    }

    @Test
    fun `a link removed locally since the last sync is removed on the server too`() = runBlocking {
        // Both sides had Action and Drama; the user dropped Action here.
        preferences.categoryLinksSnapshot().set("""{"3|/m":["action","drama"]}""")
        linkSetup(localNames = listOf("Drama"), remoteIds = setOf(4, 5))

        sync().await()

        coVerify { api.updateMangaCategories(100, emptyList(), listOf(4)) }
        coVerify(exactly = 0) { setMangaCategories.await(any(), any()) }
        assertTrue(preferences.categoryLinksSnapshot().get().contains("drama"))
        assertFalse(preferences.categoryLinksSnapshot().get().contains("action"))
    }

    @Test
    fun `a manga taken out of the app's library leaves the server's library too`() = runBlocking {
        // Last sync the library held /m and /gone; now only /m is a favourite here.
        preferences.pushLocalDeletions().set(true)
        preferences.syncProgress().set(true)
        preferences.librarySnapshot().set("[\"3|/m\",\"3|/gone\"]")
        coEvery { api.lookupManga(3L, "/gone") } returns MangaLookup(mangaId = 44L)
        serverLibrary()

        sync().await()

        coVerify { api.removeFromLibrary(44L) }
        coVerify(exactly = 0) { api.removeFromLibrary(match { it != 44L }) }
    }

    @Test
    fun `a server without the history route does not stop the rest of the library sync`() = runBlocking {
        preferences.syncHistory().set(true)
        preferences.syncProgress().set(true)
        val c = chapter(10, "/c1")
        coEvery { getChapter.awaitAllRaw(1L, false) } returns listOf(c)
        coEvery { getHistory.awaitAllByMangaId(1L) } returns emptyList()
        // the server has the chapter read on the server, the app nothing
        serverLibrary(
            RemoteManga(7, "3", "/m", emptySet(), listOf(RemoteChapter(70, "/c1", isRead = false, lastPageRead = 0, lastReadAt = 0))),
        )
        // the app has history for it, so the sync wants to write it
        coEvery { getHistory.awaitAllByMangaId(1L) } returns listOf(
            eu.kanade.tachiyomi.data.database.models.History.create().apply { chapter_id = 10; last_read = 5_000_000 },
        )
        coEvery { api.putHistory(any()) } throws karasu.data.suwayomi.ServerApiException(404, "HTTP 404")

        val summary = sync().await()

        assertTrue(summary.errors.any { it.contains("history") }, "the user is told why history was not shared")
        coVerify(exactly = 1) { api.putHistory(any()) }
    }

    @Test
    fun `history is left alone when its switch is off`() = runBlocking {
        preferences.syncProgress().set(true)
        val c = chapter(10, "/c1")
        coEvery { getChapter.awaitAllRaw(1L, false) } returns listOf(c)
        serverLibrary(RemoteManga(7, "3", "/m", emptySet(), listOf(RemoteChapter(70, "/c1", lastReadAt = 99))))

        sync().await()

        coVerify(exactly = 0) { api.putHistory(any()) }
        coVerify(exactly = 0) { upsertHistory.await(any<Long>(), any(), any()) }
    }

    private fun installedHere(pkg: String) = mockk<Extension.Installed>(relaxed = true) { every { pkgName } returns pkg }

    private fun availableHere(pkg: String) = mockk<Extension.Available>(relaxed = true) {
        every { pkgName } returns pkg
        every { apkName } returns "$pkg.apk"
        every { name } returns pkg
        every { versionCode } returns 1L
        every { libVersion } returns 1.5
    }

    @Test
    fun `nothing is asked of the server about extensions this device lacks nothing for`() = runBlocking {
        coEvery { api.installedExtensions() } returns setOf("eu.same")
        every { extensionManager.installedExtensionsFlow } returns MutableStateFlow(listOf(installedHere("eu.same")))

        sync().await()

        coVerify(exactly = 1) { api.installedExtensions() }
        coVerify(exactly = 0) { api.extensionsNamed(any()) }
        coVerify(exactly = 0) { api.installExtension(any()) }
    }

    @Test
    fun `an extension the server's repositories do not offer is not pushed`() = runBlocking {
        every { extensionManager.installedExtensionsFlow } returns MutableStateFlow(listOf(installedHere("eu.private.build")))
        coEvery { api.extensionsNamed(setOf("eu.private.build")) } returns emptyList()

        val summary = sync().await()

        coVerify(exactly = 0) { api.installExtension(any()) }
        assertTrue(summary.errors.isEmpty(), "it is not an error: ${summary.errors}")
    }

    @Test
    fun `an extension the server cannot install is reported and the others still go`() = runBlocking {
        every { extensionManager.installedExtensionsFlow } returns MutableStateFlow(listOf(installedHere("eu.bad"), installedHere("eu.good")))
        coEvery { api.extensionsNamed(any()) } returns listOf(RemoteExtension("eu.bad", false), RemoteExtension("eu.good", false))
        coEvery { api.installExtension("eu.bad") } throws ServerApiException(500, "download failed")

        val summary = sync().await()

        coVerify(exactly = 1) { api.installExtension("eu.good") }
        assertTrue(summary.errors.single().contains("eu.bad"), "reported: ${summary.errors}")
    }

    @Test
    fun `the list of available extensions is read again when the one wanted is not in it`() = runBlocking {
        coEvery { api.installedExtensions() } returns setOf("eu.new.repo.ext")
        val flow = MutableStateFlow(listOf(availableHere("eu.old.repo.ext"))) // the list from before a repository arrived
        every { extensionManager.availableExtensionsFlow } returns flow
        every { extensionManager.getInstallInfo(any()) } returns null
        coEvery { extensionManager.findAvailableExtensions() } coAnswers { flow.value = listOf(availableHere("eu.old.repo.ext"), availableHere("eu.new.repo.ext")) }
        mockkObject(ExtensionInstallerJob.Companion)
        try {
            every { ExtensionInstallerJob.startJob(any(), any(), any()) } just Runs

            sync().await()

            coVerify(exactly = 1) { extensionManager.findAvailableExtensions() }
            verify(exactly = 1) { ExtensionInstallerJob.startJob(app, match { infos -> infos.single().pkgName == "eu.new.repo.ext" }, any()) }
        } finally {
            unmockkObject(ExtensionInstallerJob.Companion)
        }
    }

    @Test
    fun `the available extensions are not read again when the one wanted is already in the list`() = runBlocking {
        coEvery { api.installedExtensions() } returns setOf("eu.have")
        every { extensionManager.availableExtensionsFlow } returns MutableStateFlow(listOf(availableHere("eu.have")))
        every { extensionManager.getInstallInfo(any()) } returns null
        mockkObject(ExtensionInstallerJob.Companion)
        try {
            every { ExtensionInstallerJob.startJob(any(), any(), any()) } just Runs

            sync().await()

            coVerify(exactly = 0) { extensionManager.findAvailableExtensions() }
            verify(exactly = 1) { ExtensionInstallerJob.startJob(any(), any(), any()) }
        } finally {
            unmockkObject(ExtensionInstallerJob.Companion)
        }
    }

    // region extension repositories

    private fun repo(baseUrl: String) = ExtensionRepo(baseUrl, "name", null, "https://site", "fingerprint")

    private fun repos(local: List<String>, remote: List<String>, snapshot: String? = null) {
        coEvery { getExtensionRepo.getAll() } returns local.map(::repo)
        coEvery { api.extensionStores() } returns remote
        coEvery { createExtensionRepo.await(any()) } returns CreateExtensionRepo.Result.Success
        if (snapshot != null) preferences.extensionRepoSnapshot().set(snapshot)
    }

    @Test
    fun `the first run unites the repositories and removes nothing`() = runBlocking {
        preferences.applyRemoteDeletions().set(true)
        preferences.pushLocalDeletions().set(true)
        repos(local = listOf("https://a/repo"), remote = listOf("https://b/repo/repo.json"))

        val summary = sync().await()

        coVerify(exactly = 1) { api.addExtensionStore("https://a/repo/repo.json") }
        coVerify(exactly = 1) { createExtensionRepo.await("https://b/repo/repo.json") }
        coVerify(exactly = 0) { api.removeExtensionStore(any()) }
        coVerify(exactly = 0) { deleteExtensionRepo.await(any()) }
        assertEquals(1, summary.reposPulled)
        assertEquals(1, summary.reposPushed)
        assertEquals("""["https://a/repo","https://b/repo"]""", preferences.extensionRepoSnapshot().get())
    }

    @Test
    fun `a repository removed in the app leaves the server only with pushLocalDeletions`() = runBlocking {
        repos(local = emptyList(), remote = listOf("https://a/repo/index.min.json"), snapshot = """["https://a/repo"]""")

        sync().await()
        coVerify(exactly = 0) { api.removeExtensionStore(any()) }
        coVerify(exactly = 0) { createExtensionRepo.await(any()) }

        preferences.pushLocalDeletions().set(true)
        val summary = sync().await()
        coVerify(exactly = 1) { api.removeExtensionStore("https://a/repo/index.min.json") }
        assertEquals(1, summary.reposRemovedRemote)
        assertEquals("[]", preferences.extensionRepoSnapshot().get())
    }

    @Test
    fun `a repository removed on the server leaves the app only with applyRemoteDeletions`() = runBlocking {
        repos(local = listOf("https://a/repo"), remote = emptyList(), snapshot = """["https://a/repo"]""")

        sync().await()
        coVerify(exactly = 0) { deleteExtensionRepo.await(any()) }
        coVerify(exactly = 0) { api.addExtensionStore(any()) }

        preferences.applyRemoteDeletions().set(true)
        val summary = sync().await()
        coVerify(exactly = 1) { deleteExtensionRepo.await("https://a/repo") }
        assertEquals(1, summary.reposRemovedLocal)
        assertEquals("[]", preferences.extensionRepoSnapshot().get())
    }

    @Test
    fun `index and repo json spellings are the same repository`() = runBlocking {
        repos(local = listOf("https://a/repo/index.min.json"), remote = listOf("https://a/repo/repo.json"))

        val summary = sync().await()

        coVerify(exactly = 0) { api.addExtensionStore(any()) }
        coVerify(exactly = 0) { createExtensionRepo.await(any()) }
        assertEquals(0, summary.reposPulled + summary.reposPushed)
    }

    private val rawRepo = "https://raw.githubusercontent.com/keiyoushi/extensions/repo"
    private val githubRepo = "https://github.com/keiyoushi/extensions/raw/repo"

    private suspend fun assertRepositoriesUntouched() {
        repeat(3) { sync().await() }

        coVerify(exactly = 0) { api.addExtensionStore(any()) }
        coVerify(exactly = 0) { createExtensionRepo.await(any()) }
        coVerify(exactly = 0) { api.removeExtensionStore(any()) }
        coVerify(exactly = 0) { deleteExtensionRepo.await(any()) }
        assertEquals("""["$rawRepo"]""", preferences.extensionRepoSnapshot().get())
    }

    @Test
    fun `github raw and raw githubusercontent spellings are the same repository`() = runBlocking {
        preferences.applyRemoteDeletions().set(true)
        preferences.pushLocalDeletions().set(true)
        repos(local = listOf(rawRepo), remote = listOf("$githubRepo/index.pb"))

        assertRepositoriesUntouched()
    }

    @Test
    fun `an old snapshot in the github spelling removes nothing`() = runBlocking {
        preferences.applyRemoteDeletions().set(true)
        preferences.pushLocalDeletions().set(true)
        repos(local = listOf(rawRepo), remote = listOf("$githubRepo/index.pb"), snapshot = """["$githubRepo"]""")

        assertRepositoriesUntouched()
    }

    @Test
    fun `an old snapshot with a github spelling proves no removal on either side`() = runBlocking {
        preferences.applyRemoteDeletions().set(true)
        preferences.pushLocalDeletions().set(true)
        for (snapshot in listOf("""["$githubRepo"]""", """["$githubRepo","$rawRepo"]""")) {
            repos(local = emptyList(), remote = listOf("$githubRepo/index.pb"), snapshot = snapshot)
            sync().await()
            repos(local = listOf(rawRepo), remote = emptyList(), snapshot = snapshot)
            sync().await()
        }

        coVerify(exactly = 0) { api.removeExtensionStore(any()) }
        coVerify(exactly = 0) { deleteExtensionRepo.await(any()) }
        coVerify(exactly = 2) { createExtensionRepo.await("$githubRepo/index.pb") }
        coVerify(exactly = 2) { api.addExtensionStore("$rawRepo/repo.json") }
    }

    @Test
    fun `removing a repository removes every spelling the server has`() = runBlocking {
        preferences.pushLocalDeletions().set(true)
        repos(local = emptyList(), remote = listOf("$githubRepo/index.pb", "$rawRepo/repo.json"), snapshot = """["$rawRepo"]""")

        val summary = sync().await()

        coVerify(exactly = 1) { api.removeExtensionStore("$githubRepo/index.pb") }
        coVerify(exactly = 1) { api.removeExtensionStore("$rawRepo/repo.json") }
        assertEquals(1, summary.reposRemovedRemote)
    }

    @Test
    fun `a removal recorded in the github spelling still counts`() = runBlocking {
        preferences.pushLocalDeletions().set(true)
        operations.record(OpEntity.EXTENSION_REPO, OpAction.REMOVE, name = githubRepo)
        repos(local = emptyList(), remote = listOf("$githubRepo/index.pb"))

        sync().await()

        coVerify(exactly = 1) { api.removeExtensionStore("$githubRepo/index.pb") }
        coVerify(exactly = 0) { createExtensionRepo.await(any()) }
    }

    @Test
    fun `a repository the server added again under another spelling stays`() = runBlocking {
        preferences.pushLocalDeletions().set(true)
        operations.record(OpEntity.EXTENSION_REPO, OpAction.REMOVE, name = rawRepo)
        repos(local = emptyList(), remote = listOf("$githubRepo/index.pb"), snapshot = """["$rawRepo"]""")
        val later = operations.now() + 60_000
        coEvery { api.operations(any(), any(), any()) } returns OperationsPage(
            operations = listOf(ServerOperation("1", "other", later, OpEntity.EXTENSION_REPO, "repo:$rawRepo/repo.json", OpAction.SET)),
            lastSeq = 1,
        )

        sync().await()

        coVerify(exactly = 0) { api.removeExtensionStore(any()) }
        coVerify(exactly = 1) { createExtensionRepo.await("$githubRepo/index.pb") }
    }

    @Test
    fun `a graphql failure is an error of its part and the others still ran`() = runBlocking {
        preferences.applyRemoteDeletions().set(true)
        preferences.lastDeletionId().set(7)
        coEvery { api.deletions(7) } returns listOf(DeletionEntry(9, "3", "/m", "/c1"))
        coEvery { api.extensionStores() } throws ServerApiException(200, "GraphQL: boom")

        val summary = sync().await()

        assertEquals(1, summary.errors.size)
        assertTrue(summary.errors.single().startsWith("extension repos"))
        assertEquals(9L, preferences.lastDeletionId().get())
    }

    // endregion

    @Test
    fun `github's two addresses for a raw file are the same repository`() = runBlocking {
        preferences.applyRemoteDeletions().set(true)
        preferences.pushLocalDeletions().set(true)
        repos(
            local = listOf("https://raw.githubusercontent.com/keiyoushi/extensions/repo"),
            remote = listOf("https://github.com/keiyoushi/extensions/raw/repo/index.pb"),
        )

        val summary = sync().await()

        coVerify(exactly = 0) { api.addExtensionStore(any()) }
        coVerify(exactly = 0) { createExtensionRepo.await(any()) }
        coVerify(exactly = 0) { api.removeExtensionStore(any()) }
        coVerify(exactly = 0) { deleteExtensionRepo.await(any()) }
        assertEquals(0, summary.reposPulled + summary.reposPushed + summary.reposRemovedLocal + summary.reposRemovedRemote)
    }

    // region removals that wait for the user

    @Test
    fun `a downloaded chapter the server asked to delete is kept until the user approves it`() = runBlocking {
        preferences.applyRemoteDeletions().set(true)
        preferences.lastDeletionId().set(7)
        val downloaded = chapter(10, "/c1").apply { name = "Chapter 1" }
        coEvery { api.deletions(7) } returns listOf(DeletionEntry(9, "3", "/m", "/c1"), DeletionEntry(10, "999", "/unknown", "/c"))
        coEvery { getManga.awaitByUrlAndSource("/m", 3L) } returns manga
        coEvery { getChapter.awaitAllRaw(1L, false) } returns listOf(downloaded)
        every { downloadManager.isChapterDownloaded(downloaded, manga, true) } returns true

        val held = sync().await(approvedRemovals = emptySet())

        verify(exactly = 0) { downloadManager.deleteChapters(any(), any(), any(), any()) }
        val removal = held.heldRemovals.single()
        assertEquals(RemovalKind.DOWNLOADED_CHAPTER, removal.kind)
        assertEquals(RemovalSide.THIS_DEVICE, removal.side)
        assertEquals("delete-here:3|/m|/c1", removal.key)
        assertTrue(removal.label.contains("Title") && removal.label.contains("Chapter 1"), removal.label)
        assertEquals(7L, preferences.lastDeletionId().get(), "the cursor stays, so the deletion is found again")

        val done = sync().await(approvedRemovals = setOf("delete-here:3|/m|/c1"))

        verify(exactly = 1) { downloadManager.deleteChapters(listOf(downloaded), manga, any(), true) }
        assertTrue(done.heldRemovals.isEmpty())
        assertEquals(1, done.deletionsApplied)
        assertEquals(10L, preferences.lastDeletionId().get())
    }

    @Test
    fun `a link removal is kept until the user approves it, on either side`() = runBlocking {
        preferences.categoryLinksSnapshot().set("""{"3|/m":["action","drama"]}""")
        linkSetup(localNames = listOf("Drama"), remoteIds = setOf(4, 5))

        val held = sync().await(approvedRemovals = emptySet())

        coVerify(exactly = 0) { api.updateMangaCategories(any(), any(), any()) }
        val removal = held.heldRemovals.single()
        assertEquals(RemovalKind.CATEGORY_LINK, removal.kind)
        assertEquals(RemovalSide.SERVER, removal.side)
        assertEquals("link-server:3|/m|action", removal.key)
        assertTrue(preferences.categoryLinksSnapshot().get().contains("action"), "what was agreed stays")

        sync().await(approvedRemovals = setOf("link-server:3|/m|action"))

        coVerify(exactly = 1) { api.updateMangaCategories(100, emptyList(), listOf(4)) }
    }

    @Test
    fun `a work taken out of the library stays on the server until the user approves it`() = runBlocking {
        preferences.pushLocalDeletions().set(true)
        preferences.syncProgress().set(true)
        preferences.librarySnapshot().set("[\"3|/m\",\"3|/gone\"]")
        coEvery { api.lookupManga(3L, "/gone") } returns MangaLookup(mangaId = 44L)
        serverLibrary()

        val held = sync().await(approvedRemovals = emptySet())

        coVerify(exactly = 0) { api.removeFromLibrary(any()) }
        assertEquals("library-server:3|/gone", held.heldRemovals.single().key)
        assertTrue(preferences.librarySnapshot().get().contains("/gone"), "kept in the snapshot, or it would never be found again")

        sync().await(approvedRemovals = setOf("library-server:3|/gone"))

        coVerify(exactly = 1) { api.removeFromLibrary(44L) }
    }

    @Test
    fun `a repository removal is kept until the user approves it, in both directions`() = runBlocking {
        preferences.applyRemoteDeletions().set(true)
        preferences.pushLocalDeletions().set(true)
        // removed here: the server still has it
        repos(local = emptyList(), remote = listOf("https://a/repo/repo.json"), snapshot = """["https://a/repo"]""")

        val sending = sync().await(approvedRemovals = emptySet())

        coVerify(exactly = 0) { api.removeExtensionStore(any()) }
        assertEquals("repo-server:https://a/repo", sending.heldRemovals.single().key)
        assertEquals("""["https://a/repo"]""", preferences.extensionRepoSnapshot().get(), "still agreed on, so it is found again")

        // removed on the server: this device still has it
        repos(local = listOf("https://b/repo"), remote = emptyList(), snapshot = """["https://b/repo"]""")

        val receiving = sync().await(approvedRemovals = emptySet())

        coVerify(exactly = 0) { deleteExtensionRepo.await(any()) }
        assertEquals("repo-here:https://b/repo", receiving.heldRemovals.single().key)

        sync().await(approvedRemovals = setOf("repo-here:https://b/repo"))
        coVerify(exactly = 1) { deleteExtensionRepo.await("https://b/repo") }
    }

    @Test
    fun `a sync that holds a removal does not move the log cursor or acknowledge`() = runBlocking {
        preferences.pushLocalDeletions().set(true)
        preferences.lastOperationSeq().set(5)
        coEvery { api.operations(any(), any(), any()) } returns OperationsPage(lastSeq = 9, serverTime = 1, minSeq = 1)
        repos(local = emptyList(), remote = listOf("https://a/repo/repo.json"), snapshot = """["https://a/repo"]""")

        sync().await(approvedRemovals = emptySet())

        assertEquals(5L, preferences.lastOperationSeq().get(), "read again next time")
        assertEquals(0L, preferences.operationAckSeq().get(), "and not said to be applied")

        sync().await(approvedRemovals = setOf("repo-server:https://a/repo"))

        assertEquals(9L, preferences.lastOperationSeq().get())
    }

    @Test
    fun `without an approval set nothing is held and the sync removes as it always did`() = runBlocking {
        preferences.pushLocalDeletions().set(true)
        repos(local = emptyList(), remote = listOf("https://a/repo/repo.json"), snapshot = """["https://a/repo"]""")

        val summary = sync().await()

        coVerify(exactly = 1) { api.removeExtensionStore("https://a/repo/repo.json") }
        assertTrue(summary.heldRemovals.isEmpty())
    }

    // endregion

    @Test
    fun `two syncs never run at the same time`() = runBlocking {
        val running = java.util.concurrent.atomic.AtomicInteger()
        val peak = java.util.concurrent.atomic.AtomicInteger()
        coEvery { api.downloadPolicy() } coAnswers {
            peak.accumulateAndGet(running.incrementAndGet()) { a, b -> maxOf(a, b) }
            kotlinx.coroutines.delay(50)
            running.decrementAndGet()
            DownloadPolicy.SERVER_AND_CLIENTS
        }

        listOf(sync(), sync()).map { s -> async(Dispatchers.Default) { s.await() } }.awaitAll()

        assertEquals(1, peak.get())
    }


    @Test
    fun `a newer local operation does not move the page back when nobody unmarked the chapter`() = runBlocking {
        preferences.syncProgress().set(true)
        coEvery { getChapter.awaitAllRaw(1L, false) } returns listOf(chapter(10, "/c1", page = 2))
        serverLibrary(RemoteManga(7, "3", "/m", emptySet(), listOf(RemoteChapter(70, "/c1", lastPageRead = 7))))
        coEvery { api.operations(any(), any(), any()) } returns OperationsPage(
            lastSeq = 1, serverTime = operations.now(), minSeq = 1,
            operations = listOf(ServerOperation("1", "other", 1, OpEntity.PROGRESS, "progress:3|/m|/c1", OpAction.SET)),
        )
        operations.record(OpEntity.PROGRESS, OpAction.SET, chapterId = 10)

        sync().await()

        coVerify { updateChapter.awaitAll(listOf(ChapterUpdate(id = 10, lastPageRead = 7, pagesLeft = 0))) }
        coVerify(exactly = 0) { api.updateChapters(any()) }
    }


    @Test
    fun `a sync cut short does not move the log cursor`() = runBlocking {
        preferences.lastOperationSeq().set(5)
        coEvery { api.operations(any(), any(), any()) } returns OperationsPage(lastSeq = 9, serverTime = 1, minSeq = 1)
        coEvery { api.installedExtensions() } throws java.io.IOException("gone")

        assertThrows(java.io.IOException::class.java) { runBlocking { sync().await() } }

        assertEquals(5L, preferences.lastOperationSeq().get())
    }


    @Test
    fun `without the push option a work taken out of the library stays on the server and does not come back`() = runBlocking {
        preferences.syncProgress().set(true)
        preferences.librarySnapshot().set("[\"3|/m\",\"3|/gone\"]")
        coEvery { api.lookupManga(3L, "/gone") } returns MangaLookup(mangaId = 44L)
        coEvery { getManga.awaitByUrlAndSource("/gone", 3L) } returns null
        serverLibrary(RemoteManga(44, "3", "/gone", emptySet(), emptyList()))

        sync().await()

        coVerify(exactly = 0) { api.removeFromLibrary(any()) }
        coVerify(exactly = 0) { insertManga.await(any()) }
        assertTrue(preferences.librarySnapshot().get().contains("/gone"))
    }

    @Test
    fun `clearing the agreed state forgets which chapters were downloaded`() {
        preferences.downloadedSnapshot().set("""{"3|/m":["/c1"]}""")

        preferences.clearAgreedState()

        assertEquals("", preferences.downloadedSnapshot().get())
    }


    @Test
    fun `what another device's sync pushed does not beat what the user did here before it`() = runBlocking {
        preferences.syncProgress().set(true)
        preferences.progressSnapshot().set("""{"3|/m":{"/c1":11}}""") // agreed: read, page 5
        coEvery { getChapter.awaitAllRaw(1L, false) } returns listOf(chapter(10, "/c1")) // unmarked here
        serverLibrary(RemoteManga(7, "3", "/m", emptySet(), listOf(RemoteChapter(70, "/c1", isRead = true, lastPageRead = 3))))
        operations.record(OpEntity.PROGRESS, OpAction.SET, chapterId = 10)
        coEvery { api.operations(any(), any(), any()) } returns OperationsPage(
            lastSeq = 1, serverTime = operations.now(), minSeq = 1,
            operations = listOf(
                ServerOperation(
                    "1", "other", operations.now() + 60_000, OpEntity.PROGRESS, "progress:3|/m|/c1", OpAction.SET,
                    buildJsonObject { put("read", true); put("lastPageRead", 3); put("fromSync", true) },
                ),
            ),
        )

        sync().await()

        coVerify { api.updateChapters(listOf(ServerSyncApi.ChapterPatch(70, false, 0))) }
        coVerify(exactly = 0) { updateChapter.awaitAll(any()) }
    }

    @Test
    fun `deleting a category is not published`() = runBlocking {
        coEvery { api.operations(any(), any(), any()) } returns OperationsPage(lastSeq = 0, serverTime = 1, minSeq = 1)
        preferences.categoryMapSnapshot().set("""{"1":{"remoteId":4,"name":"Action"}}""")
        operations.record(OpEntity.CATEGORY, OpAction.REMOVE, categoryId = 1, name = "Action")

        sync().await()

        coVerify { api.publishOperations(emptyList(), any()) }
    }


    private fun threeChapters() = RemoteManga(
        100, "3", "/m", emptySet(),
        (1..3).map { RemoteChapter(it, "/c$it", name = "Ch $it", sourceOrder = it) },
    )

    @Test
    fun `an imported work numbers its chapters from the newest, as the app does`() = runBlocking {
        preferences.syncProgress().set(true)
        coEvery { getManga.awaitFavorites() } returns emptyList()
        coEvery { getManga.awaitByUrlAndSource("/m", 3L) } returns null
        coEvery { insertManga.await(any()) } returns 55L
        coEvery { getChapter.awaitAllRaw(55L, false) } returns emptyList()
        serverLibrary(threeChapters())
        val inserted = slot<List<Chapter>>()

        sync().await()

        coVerify { insertChapter.awaitBulk(capture(inserted)) }
        assertEquals(mapOf("/c1" to 2, "/c2" to 1, "/c3" to 0), inserted.captured.associate { it.url to it.source_order })
    }

    @Test
    fun `a work imported with the server's order is turned around without touching progress`() = runBlocking {
        preferences.syncProgress().set(true)
        coEvery { getChapter.awaitAllRaw(1L, false) } returns
            (1..3).map { n -> chapter(n.toLong(), "/c$n").apply { source_order = n } }
        serverLibrary(threeChapters())

        sync().await()

        coVerify(exactly = 1) {
            updateChapter.awaitAll(
                listOf(ChapterUpdate(id = 1, sourceOrder = 2), ChapterUpdate(id = 2, sourceOrder = 1), ChapterUpdate(id = 3, sourceOrder = 0)),
            )
        }
    }

    @Test
    fun `a work already in the app's order is not reordered`() = runBlocking {
        preferences.syncProgress().set(true)
        coEvery { getChapter.awaitAllRaw(1L, false) } returns
            (1..3).map { n -> chapter(n.toLong(), "/c$n").apply { source_order = 3 - n } }
        serverLibrary(threeChapters())

        sync().await()

        coVerify(exactly = 0) { updateChapter.awaitAll(any()) }
    }

    @Test
    fun `a merged source waiting for approval is named, or shown by id when unknown`() = runBlocking {
        preferences.syncMergedSources().set(true)
        preferences.mergedSnapshot().set("""{"3|/m":[{"sourceId":"5","url":"/a"},{"sourceId":"6","url":"/b"}]}""")
        coEvery { api.mergedGroups() } returns listOf(
            MergedGroup(primary = MangaRef("3", "/m"), sources = listOf(MergedSource("5", "/a"), MergedSource("6", "/b", 1))),
        )
        val known = mockk<eu.kanade.tachiyomi.source.Source> { every { name } returns "MangaDex" }
        every { sourceManager.get(5L) } returns known
        every { sourceManager.get(6L) } returns null

        val summary = sync().await(approvedRemovals = emptySet())

        assertEquals(listOf("Title: MangaDex", "Title: source 6"), summary.heldRemovals.map { it.label })
    }
}
