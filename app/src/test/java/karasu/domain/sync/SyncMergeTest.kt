package karasu.domain.sync

import karasu.domain.sync.models.SyncChapter
import karasu.domain.sync.models.SyncMergedSource
import karasu.domain.sync.models.SyncTrack
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** The rules a Suwayomi sync applies in the app are the ones Yatagarasu applies on its side. */
class SyncMergeTest {

    private fun chapter(read: Boolean = false, bookmark: Boolean = false, page: Int = 0, at: Long = 0) =
        SyncChapter(url = "/c", read = read, bookmark = bookmark, lastPageRead = page, updatedAt = at)

    @Test
    fun `when both sides dated their change the newer one wins, unread included`() {
        assertEquals(chapter(read = false, at = 200), SyncMerge.chapter(chapter(read = true, page = 9, at = 100), chapter(read = false, at = 200)))
        assertEquals(chapter(read = true, page = 9, at = 300), SyncMerge.chapter(chapter(read = true, page = 9, at = 300), chapter(read = false, at = 200)))
    }

    @Test
    fun `without a date on both sides nothing read is lost`() {
        val merged = SyncMerge.chapter(chapter(read = true, page = 2, at = 100), chapter(bookmark = true, page = 7))
        assertEquals(chapter(read = true, bookmark = true, page = 7, at = 100), merged)
    }

    @Test
    fun `merged sources are a union, this side first`() {
        val a = SyncMergedSource(1, "/a")
        val b = SyncMergedSource(2, "/b")
        assertEquals(listOf(a, b), SyncMerge.mergedSources(listOf(a), listOf(b, a.copy(priority = 5))))
    }

    @Test
    fun `the tracker link that read further wins`() {
        val local = SyncTrack(trackerId = 1, remoteId = 10, lastChapterRead = 3.0)
        val server = SyncTrack(trackerId = 1, remoteId = 10, lastChapterRead = 8.0)
        val other = SyncTrack(trackerId = 2, remoteId = 20, lastChapterRead = 1.0)
        assertEquals(setOf(server, other), SyncMerge.tracks(listOf(local, other), listOf(server)).toSet())
    }

    @Test
    fun `categories are a union on the first sync, then the side that changed them wins`() {
        val client = listOf("Reading")
        val server = listOf("reading ", "Done")
        assertEquals(listOf("Reading", "Done"), SyncMerge.categories(client, 0, server, lastSyncAt = 0))
        assertEquals(client, SyncMerge.categories(client, clientChangedAt = 200, server, lastSyncAt = 100))
        assertEquals(server, SyncMerge.categories(client, clientChangedAt = 50, server, lastSyncAt = 100))
    }
}
