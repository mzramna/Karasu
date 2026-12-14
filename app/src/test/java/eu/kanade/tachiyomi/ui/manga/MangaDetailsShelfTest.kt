package eu.kanade.tachiyomi.ui.manga

import io.mockk.mockk
import karasu.data.koreader.KoreaderApi
import karasu.domain.koreader.KoreaderPreferences
import karasu.domain.sync.InMemoryPreferenceStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module

class MangaDetailsShelfTest {

    private val preferences = KoreaderPreferences(InMemoryPreferenceStore())

    @AfterEach
    fun tearDown() = stopKoin()

    @Test
    fun `the send button is offered whenever the Yatagarasu shelf has an address`() {
        startKoin {
            modules(
                module {
                    single { preferences }
                    single { KoreaderApi(preferences, mockk()) }
                },
            )
        }
        val presenter = MangaDetailsPresenter(1L, mockk(), mockk(), mockk(), mockk(), mockk(), mockk())

        assertFalse(presenter.hasShelf(), "no container address")

        preferences.fallbackServerUrl().set("http://container.invalid")
        assertTrue(presenter.hasShelf(), "the fallback address is enough")
    }
}
