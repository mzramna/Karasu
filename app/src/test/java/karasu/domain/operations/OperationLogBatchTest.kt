package karasu.domain.operations

import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import karasu.domain.category.CategoryRepository
import karasu.domain.category.interactor.SetMangaCategories
import karasu.domain.chapter.ChapterRepository
import karasu.domain.chapter.interactor.UpdateChapter
import karasu.domain.chapter.models.ChapterUpdate
import karasu.domain.manga.MangaRepository
import karasu.domain.suwayomi.ServerPreferences
import karasu.domain.suwayomi.interactor.InMemoryPreferenceStore
import eu.kanade.tachiyomi.data.database.models.Category
import io.mockk.coEvery
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** A batch of writes costs one save of the log, however many rows it touches. */
class OperationLogBatchTest {

    private val real = ServerPreferences(InMemoryPreferenceStore()).apply { enabled().set(true) }
    private val stored = spyk(real.operationLog())
    private val preferences = spyk(real) { every { operationLog() } returns stored }
    private val log = OperationLog(preferences) { 100L }

    @Test
    fun `updating many chapters saves the log once`() = runBlocking {
        UpdateChapter(mockk<ChapterRepository>(relaxed = true), log)
            .awaitAll(listOf(1L, 2L, 3L).map { ChapterUpdate(id = it, read = true) })

        assertEquals(listOf(1L, 2L, 3L), log.pending().mapNotNull { it.chapterId }.sorted())
        verify(exactly = 1) { stored.set(any()) }
    }

    @Test
    fun `adding and removing categories of a work saves the log once`() = runBlocking {
        val categories = mockk<CategoryRepository>()
        coEvery { categories.getAllByMangaId(9) } returns listOf(1, 2).map { n -> Category.create("c$n").apply { id = n } }

        SetMangaCategories(mockk<MangaRepository>(relaxed = true), categories, log).await(9, listOf(2, 3, 4))

        assertEquals(
            mapOf(1L to OpAction.REMOVE, 3L to OpAction.SET, 4L to OpAction.SET),
            log.pending().associate { it.categoryId!! to it.action },
        )
        verify(exactly = 1) { stored.set(any()) }
    }
}
