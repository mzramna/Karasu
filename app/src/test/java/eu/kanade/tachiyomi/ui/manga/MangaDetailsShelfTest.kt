package eu.kanade.tachiyomi.ui.manga

import io.mockk.every
import io.mockk.mockk
import karasu.data.koreader.KoreaderApi
import karasu.data.suwayomi.ServerSyncApi
import karasu.domain.koreader.KoreaderPreferences
import karasu.domain.suwayomi.interactor.InMemoryPreferenceStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module

class MangaDetailsShelfTest {

    private val preferences = KoreaderPreferences(InMemoryPreferenceStore())
    private val server = mockk<ServerSyncApi>()

    @AfterEach
    fun tearDown() = stopKoin()

    @Test
    fun `the send button is offered whenever the shelf is configured, in either mode`() {
        startKoin {
            modules(
                module {
                    single { preferences }
                    single { KoreaderApi(preferences, mockk(), server) }
                },
            )
        }
        val presenter = MangaDetailsPresenter(1L, mockk(), mockk(), mockk(), mockk(), mockk(), mockk())

        every { server.isConfigured } returns true
        assertFalse(presenter.hasShelf(), "no container address")

        preferences.useSuwayomi().set(true)
        assertTrue(presenter.hasShelf(), "Suwayomi mode needs no container address")

        every { server.isConfigured } returns false
        preferences.serverUrl().set("http://container.invalid") // hidden and unused in this mode
        assertFalse(presenter.hasShelf())

        preferences.useSuwayomi().set(false)
        assertTrue(presenter.hasShelf())
    }
}
