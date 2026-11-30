package karasu.domain.operations

import karasu.domain.suwayomi.ServerPreferences
import karasu.domain.suwayomi.interactor.InMemoryPreferenceStore
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class OperationLogTest {

    private fun enabledPreferences() = ServerPreferences(InMemoryPreferenceStore()).apply { enabled().set(true) }

    @Test
    fun `nothing is recorded while the sync is off`() = runBlocking {
        val log = OperationLog(ServerPreferences(InMemoryPreferenceStore())) { 100L }
        log.record(OpEntity.PROGRESS, OpAction.SET, chapterId = 1)

        assertEquals(emptyList<LocalOp>(), log.all())
    }

    @Test
    fun `the target tells two extension repos apart`() = runBlocking {
        val log = OperationLog(enabledPreferences()) { 100L }
        log.record(OpEntity.EXTENSION_REPO, OpAction.SET, name = "https://a/repo")
        log.record(OpEntity.EXTENSION_REPO, OpAction.SET, name = "https://b/repo")

        assertEquals(2, log.pending().size)
        assertEquals(100L, log.latest(OpEntity.EXTENSION_REPO, name = "https://a/repo"))
        assertNull(log.latest(OpEntity.EXTENSION_REPO, name = "https://c/repo"))
    }

    @Test
    fun `operations the server confirmed are forgotten and the others stay`() = runBlocking {
        val log = OperationLog(enabledPreferences()) { 100L }
        log.record(OpEntity.EXTENSION_REPO, OpAction.SET, name = "https://a/repo")
        log.record(OpEntity.EXTENSION_REPO, OpAction.SET, name = "https://b/repo")
        val sent = log.pending().first { it.name == "https://a/repo" }

        log.remove(listOf(sent.id))

        assertEquals(listOf("https://b/repo"), log.all().map { it.name })
        assertNull(log.latest(OpEntity.EXTENSION_REPO, name = "https://a/repo"), "its record is the server's now")
    }

    @Test
    fun `a big sync does not push the user's operations out, and is itself capped`() = runBlocking {
        val log = OperationLog(enabledPreferences()) { 100L }
        log.record(OpEntity.PROGRESS, OpAction.SET, chapterId = 0)

        log.recordFromSync((1L..10_001L).map { LocalOp(entity = OpEntity.PROGRESS, action = OpAction.SET, chapterId = it) })

        val (synced, user) = log.all().partition { it.fromSync }
        assertEquals(listOf(0L), user.map { it.chapterId })
        assertEquals(10_000, synced.size)
        assertNull(log.latest(OpEntity.PROGRESS, chapterId = 10_001), "what the sync did settles no conflict")
    }

    @Test
    fun `the last operation on a repository says whether it was added or removed`() = runBlocking {
        var now = 100L
        val log = OperationLog(enabledPreferences()) { now }
        log.record(OpEntity.EXTENSION_REPO, OpAction.SET, name = "https://a/repo")
        now = 200L
        log.record(OpEntity.EXTENSION_REPO, OpAction.REMOVE, name = "https://a/repo")

        val last = log.lastOp(OpEntity.EXTENSION_REPO, "https://a/repo")

        assertEquals(OpAction.REMOVE, last?.action)
        assertEquals(200L, last?.ts)
        assertNull(log.lastOp(OpEntity.EXTENSION_REPO, "https://other/repo"))
    }
}
