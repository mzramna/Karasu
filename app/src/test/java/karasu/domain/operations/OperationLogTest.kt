package karasu.domain.operations

import karasu.domain.sync.InMemoryPreferenceStore
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class OperationLogTest {

    @Test
    fun `nothing is recorded while no sync server is in use`() = runBlocking {
        val log = OperationLog(InMemoryPreferenceStore(), { false }) { 100L }
        log.record(OpEntity.PROGRESS, OpAction.SET, chapterId = 1)

        assertEquals(emptyList<LocalOp>(), log.all())
    }

    @Test
    fun `the target tells two extension repos apart`() = runBlocking {
        val log = OperationLog(InMemoryPreferenceStore(), { true }) { 100L }
        log.record(OpEntity.EXTENSION_REPO, OpAction.SET, name = "https://a/repo")
        log.record(OpEntity.EXTENSION_REPO, OpAction.SET, name = "https://b/repo")

        assertEquals(2, log.all().size)
        assertEquals(100L, log.latest(OpEntity.EXTENSION_REPO, name = "https://a/repo"))
        assertNull(log.latest(OpEntity.EXTENSION_REPO, name = "https://c/repo"))
    }

    @Test
    fun `the latest change of a chapter is the one that dates it`() = runBlocking {
        var now = 100L
        val log = OperationLog(InMemoryPreferenceStore(), { true }) { now }
        log.record(OpEntity.PROGRESS, OpAction.SET, chapterId = 1)
        now = 300L
        log.record(OpEntity.PROGRESS, OpAction.SET, chapterId = 1)

        assertEquals(300L, log.latest(OpEntity.PROGRESS, chapterId = 1))
        assertNull(log.latest(OpEntity.PROGRESS, chapterId = 2))
    }

    @Test
    fun `old operations are pruned`() = runBlocking {
        var now = 100L
        val log = OperationLog(InMemoryPreferenceStore(), { true }) { now }
        log.record(OpEntity.PROGRESS, OpAction.SET, chapterId = 1)
        now = 10_000L
        log.record(OpEntity.PROGRESS, OpAction.SET, chapterId = 2)

        log.prune(olderThanMillis = 1_000L)

        assertEquals(listOf(2L), log.all().map { it.chapterId })
    }

    @Test
    fun `the last operation on a repository says whether it was added or removed`() = runBlocking {
        var now = 100L
        val log = OperationLog(InMemoryPreferenceStore(), { true }) { now }
        log.record(OpEntity.EXTENSION_REPO, OpAction.SET, name = "https://a/repo")
        now = 200L
        log.record(OpEntity.EXTENSION_REPO, OpAction.REMOVE, name = "https://a/repo")

        val last = log.lastOp(OpEntity.EXTENSION_REPO, "https://a/repo")

        assertEquals(OpAction.REMOVE, last?.action)
        assertEquals(200L, last?.ts)
        assertNull(log.lastOp(OpEntity.EXTENSION_REPO, "https://other/repo"))
    }
}
