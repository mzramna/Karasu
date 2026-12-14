package karasu.domain.sync.interactor

import eu.kanade.tachiyomi.data.database.models.Track
import karasu.domain.sync.models.SyncChapter
import karasu.domain.sync.models.SyncMangaKey
import karasu.domain.sync.models.SyncTrack
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SyncLibraryTest {

    private val local = Track.create(2L).apply {
        media_id = 10L
        last_chapter_read = 3f
    }

    private fun remote(mediaId: Long, read: Double) =
        SyncTrack(trackerId = 2, remoteId = mediaId, lastChapterRead = read)

    @Test
    fun `a synced track matches by tracker only and a different local link is kept`() {
        // No local link: inserted.
        assertNull(SyncLibrary.localTrackFor(emptyList(), remote(10L, 5.0)))
        assertSame(local, SyncLibrary.localTrackFor(listOf(local), remote(99L, 5.0)))
        assertTrue(SyncLibrary.advancesTrack(local, remote(10L, 5.0)))
        assertFalse(SyncLibrary.advancesTrack(local, remote(10L, 2.0)))
        assertFalse(SyncLibrary.advancesTrack(local, remote(99L, 5.0)))
    }

    @Test
    fun `a tracker is restored only on opt-in and when it was never logged in here`() {
        val restore = SyncLibrary.Companion::canRestoreTracker
        assertTrue(restore(true, emptySet(), false, 2L))
        assertTrue(restore(true, setOf("1"), false, 2L))
        assertFalse(restore(false, emptySet(), false, 2L))
        assertFalse(restore(true, setOf("2"), false, 2L))
        assertFalse(restore(true, emptySet(), true, 2L))
    }

    @Test
    fun `a chapter the server changed after this device keeps the server's state, marking unread included`() {
        val remote = SyncChapter(url = "/c", read = false, bookmark = false, lastPageRead = 0, updatedAt = 200)
        assertEquals(Triple(false, false, 0), SyncLibrary.mergeChapter(true, true, 9, localTs = 100, remote = remote))
    }

    @Test
    fun `otherwise nothing read is lost`() {
        val remote = SyncChapter(url = "/c", read = false, bookmark = true, lastPageRead = 4, updatedAt = 0)
        assertEquals(Triple(true, true, 9), SyncLibrary.mergeChapter(true, false, 9, localTs = 0, remote = remote))
        assertEquals(Triple(true, true, 9), SyncLibrary.mergeChapter(true, false, 9, localTs = 300, remote = remote.copy(updatedAt = 300)))
    }

    @Test
    fun `a work key is the source and the url, and a url may contain the separator`() {
        val key = SyncLibrary.naturalKey(3L, "/m|x")
        assertEquals(SyncMangaKey(3L, "/m|x"), SyncLibrary.parseKey(key))
        assertNull(SyncLibrary.parseKey("nope"))
        assertNull(SyncLibrary.parseKey("x|/m"))
    }
}
