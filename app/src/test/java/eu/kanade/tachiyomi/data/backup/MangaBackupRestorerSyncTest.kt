package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaBackupRestorer
import eu.kanade.tachiyomi.data.database.models.Chapter
import eu.kanade.tachiyomi.data.database.models.create
import eu.kanade.tachiyomi.domain.manga.models.Manga
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import org.koin.dsl.module
import org.koin.core.context.stopKoin
import org.koin.core.context.startKoin
import org.junit.jupiter.api.AfterEach
import io.mockk.every
import eu.kanade.tachiyomi.data.library.CustomMangaManager
import karasu.domain.chapter.ChapterRepository
import karasu.domain.chapter.interactor.GetChapter
import karasu.domain.chapter.interactor.UpdateChapter
import karasu.domain.manga.interactor.GetManga
import karasu.domain.manga.interactor.SetExcludedScanlators
import karasu.domain.operations.OperationLog
import karasu.domain.sync.InMemoryPreferenceStore
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class MangaBackupRestorerSyncTest {

    @AfterEach
    fun tearDown() = stopKoin()

    @Test
    fun `progress restored from a backup is not logged as something the user just did`() = runBlocking {
        val log = OperationLog(InMemoryPreferenceStore(), { true })
        val repository = mockk<ChapterRepository>(relaxed = true)
        val getManga = mockk<GetManga>()
        val getChapter = mockk<GetChapter>()
        coEvery { getManga.awaitByUrlAndSource("/m", 3L) } returns Manga.create("/m", "Title", 3L).apply { id = 1L }
        coEvery { getChapter.awaitAllRaw(1L, any()) } returns listOf(
            Chapter.create().apply { id = 10; url = "/c1"; name = "c1" },
        )
        // the app's manga model asks Injekt for the custom titles, and the scanlator filter is restored through it too
        startKoin {
            modules(
                module {
                    single<CustomMangaManager> { mockk { every { getManga(any()) } returns null } }
                    single<SetExcludedScanlators> { mockk(relaxed = true) }
                },
            )
        }
        val restorer = MangaBackupRestorer(
            customMangaManager = mockk(relaxed = true),
            handler = mockk(relaxed = true),
            getCategories = mockk(relaxed = true),
            setMangaCategories = mockk(relaxed = true),
            getChapter = getChapter,
            insertChapter = mockk(relaxed = true),
            updateChapter = UpdateChapter(repository, log),
            getManga = getManga,
            insertManga = mockk(relaxed = true),
            updateManga = mockk(relaxed = true),
            getHistory = mockk(relaxed = true),
            upsertHistory = mockk(relaxed = true),
            getTrack = mockk(relaxed = true),
            insertTrack = mockk(relaxed = true),
            getExcludedScanlators = mockk(relaxed = true),
            mergedSources = mockk(relaxed = true),
            extrasStore = mockk(relaxed = true),
            mangaNotes = mockk(relaxed = true),
            pageBookmarks = mockk(relaxed = true),
        )

        val errors = mutableListOf<Throwable>()

        restorer.restoreManga(
            BackupManga(
                source = 3L, url = "/m", title = "Title",
                chapters = listOf(BackupChapter(url = "/c1", name = "c1", read = true, lastPageRead = 3)),
            ),
            emptyList(),
            onComplete = {},
            onError = { _, e -> errors += e },
        )

        assertEquals(emptyList<Throwable>(), errors)
        coVerify { repository.updateAll(any()) }
        assertEquals(0, log.all().size)
    }
}
