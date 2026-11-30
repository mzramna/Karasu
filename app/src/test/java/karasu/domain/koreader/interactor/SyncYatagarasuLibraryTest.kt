package karasu.domain.koreader.interactor

import eu.kanade.tachiyomi.data.database.models.Track
import karasu.domain.koreader.models.SyncTrack
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SyncYatagarasuLibraryTest {

    private val local = Track.create(2L).apply {
        media_id = 10L
        last_chapter_read = 3f
    }

    private fun remote(mediaId: Long, read: Double) =
        SyncTrack(trackerId = 2, remoteId = mediaId, lastChapterRead = read)

    @Test
    fun `a synced track matches by tracker only and a different local link is kept`() {
        // No local link: inserted.
        assertNull(SyncYatagarasuLibrary.localTrackFor(emptyList(), remote(10L, 5.0)))
        assertSame(local, SyncYatagarasuLibrary.localTrackFor(listOf(local), remote(99L, 5.0)))
        assertTrue(SyncYatagarasuLibrary.advancesTrack(local, remote(10L, 5.0)))
        assertFalse(SyncYatagarasuLibrary.advancesTrack(local, remote(10L, 2.0)))
        assertFalse(SyncYatagarasuLibrary.advancesTrack(local, remote(99L, 5.0)))
    }

    @Test
    fun `a tracker is restored only on opt-in and when it was never logged in here`() {
        val restore = SyncYatagarasuLibrary.Companion::canRestoreTracker
        assertTrue(restore(true, emptySet(), false, 2L))
        assertTrue(restore(true, setOf("1"), false, 2L))
        assertFalse(restore(false, emptySet(), false, 2L))
        assertFalse(restore(true, setOf("2"), false, 2L))
        assertFalse(restore(true, emptySet(), true, 2L))
    }
}
