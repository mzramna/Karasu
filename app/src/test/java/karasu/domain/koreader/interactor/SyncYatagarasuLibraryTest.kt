package karasu.domain.koreader.interactor

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SyncYatagarasuLibraryTest {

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
