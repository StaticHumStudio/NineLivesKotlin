package com.ninelivesaudio.app.ui.library

import android.content.ContextWrapper
import com.ninelivesaudio.app.data.remote.FakeAudiobookshelf
import com.ninelivesaudio.app.data.remote.Generation
import com.ninelivesaudio.app.data.remote.MemoryPrefs
import com.ninelivesaudio.app.data.remote.SignedInApp
import com.ninelivesaudio.app.domain.model.AppSettings
import com.ninelivesaudio.app.entitlement.FreeTier
import com.ninelivesaudio.app.service.SettingsManager
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The Library opens the way the listener left it: sort, grouping and Hide finished. */
class LibraryRememberedChoicesTest {

    @get:Rule val folder = TemporaryFolder()

    private val disk = MemoryPrefs()
    private var broken = false

    /** A second one over the same disk is a restart. */
    private fun manager(prefs: MemoryPrefs = disk): SettingsManager {
        val files = folder.newFolder()
        val context = object : ContextWrapper(null) {
            override fun getFilesDir(): File = files
            override fun getExternalFilesDir(type: String?): File = files
        }
        return SettingsManager(context) {
            if (broken) throw SecurityException("Could not decrypt the keyset")
            prefs
        }
    }

    private suspend fun SettingsManager.save(change: (AppSettings) -> AppSettings) =
        saveLibraryChoice(::updateSettings, change, onFailure = {})

    private fun opened(settings: AppSettings) = LibraryViewModel.UiState().withSavedChoices(settings)

    private val picked: (AppSettings) -> AppSettings = {
        it.copy(
            librarySortMode = SortMode.RECENTLY_ADDED.name,
            libraryViewMode = ViewMode.SERIES.name,
            libraryHideFinished = true,
        )
    }

    private fun assertPicked(state: LibraryViewModel.UiState) {
        assertEquals(SortMode.RECENTLY_ADDED, state.sortMode)
        assertEquals(ViewMode.SERIES, state.viewMode)
        assertTrue(state.hideFinished)
    }

    @Test
    fun `an install that never chose opens on the same defaults as before`() {
        assertEquals(LibraryViewModel.UiState(), opened(AppSettings()))
    }

    @Test
    fun `a choice is back after a restart`() = runBlocking {
        manager().save(picked)

        assertPicked(opened(manager().loadSettings()))
    }

    @Test
    fun `only the three choices are restored`() {
        val defaults = LibraryViewModel.UiState()
        assertEquals(
            defaults.copy(sortMode = SortMode.RECENTLY_ADDED, viewMode = ViewMode.SERIES, hideFinished = true),
            opened(picked(AppSettings())),
        )
    }

    // A rename of an entry would silently send everyone who picked it back to
    // the default, so the saved names are spelled out here.
    @Test
    fun `the saved names never change`() {
        assertEquals(
            listOf(
                "RECENTLY_ADDED", "TITLE_AZ", "TITLE_ZA", "AUTHOR_AZ", "AUTHOR_ZA", "PROGRESS_HIGH",
                "PROGRESS_LOW", "DURATION_LONG", "DURATION_SHORT", "RECENTLY_PLAYED", "UNPLAYED_FIRST",
            ),
            SortMode.entries.map { it.name },
        )
        assertEquals(listOf("ALL", "SERIES", "AUTHOR", "GENRE"), ViewMode.entries.map { it.name })
    }

    @Test
    fun `a name this build does not know shows the default and stays on disk`() = runBlocking {
        manager().save { it.copy(librarySortMode = "BY_MOOD", libraryViewMode = "SHELF") }

        val restarted = manager()
        val state = opened(restarted.loadSettings())
        assertEquals(SortMode.RECENTLY_PLAYED, state.sortMode)
        assertEquals(ViewMode.ALL, state.viewMode)

        restarted.save { it.copy(libraryHideFinished = true) }
        assertEquals("BY_MOOD", manager().loadSettings().librarySortMode)
    }

    @Test
    fun `a locked grouping shows the flat shelf and comes back after an unlock`() = runBlocking {
        manager().save(picked)

        val state = opened(manager().loadSettings())
        assertEquals(ViewMode.ALL, FreeTier.effectiveViewMode(state.viewMode, isUnlocked = false))
        assertEquals(ViewMode.SERIES, FreeTier.effectiveViewMode(state.viewMode, isUnlocked = true))
    }

    @Test
    fun `one choice made before the settings were read leaves the others alone`() = runBlocking {
        manager().save(picked)

        manager().save { it.copy(librarySortMode = SortMode.TITLE_AZ.name) }

        val state = opened(manager().loadSettings())
        assertEquals(SortMode.TITLE_AZ, state.sortMode)
        assertEquals(ViewMode.SERIES, state.viewMode)
        assertTrue(state.hideFinished)
    }

    @Test
    fun `a choice while storage is out neither crashes nor touches the saved one`() = runBlocking {
        manager().save(picked)
        val stored = disk.stored
        broken = true
        val settings = manager()
        settings.loadSettings()
        val failures = mutableListOf<Exception>()

        saveLibraryChoice(settings::updateSettings, { it.copy(librarySortMode = SortMode.TITLE_AZ.name) }) { failures += it }

        assertEquals(1, failures.size)
        assertEquals(stored, disk.stored)
        broken = false
        assertPicked(opened(settings.loadSettings()))
    }

    @Test
    fun `backing out of the app right after a tap still saves it`() = runBlocking {
        val writeMayRun = CompletableDeferred<Unit>()
        var saved = AppSettings()
        val tap = launch(start = CoroutineStart.UNDISPATCHED) {
            saveLibraryChoice({ change -> writeMayRun.await(); saved = change(saved) }, picked, onFailure = {})
        }

        launch { writeMayRun.complete(Unit) }
        tap.cancelAndJoin()

        assertPicked(opened(saved))
    }

    @Test
    fun `a failed login keeps a choice made before it and one made during it`() = runBlocking {
        FakeAudiobookshelf(Generation.BOTH).use { server ->
            val app = SignedInApp()
            app.settings.save { it.copy(librarySortMode = SortMode.RECENTLY_ADDED.name) }

            assertFalse(app.api.isAuthenticated)
            app.api.login(server.url, "reader", "wrong")
            assertEquals(SortMode.RECENTLY_ADDED, opened(app.settings.currentSettings).sortMode)

            server.beforeAuthorizeAnswer = {
                runBlocking { app.settings.save { it.copy(libraryViewMode = ViewMode.SERIES.name, libraryHideFinished = true) } }
            }
            assertFalse(app.api.loginWithToken(server.url, "not-a-token"))

            assertPicked(opened(app.settings.currentSettings))
            assertEquals("the login itself was undone", "", app.settings.currentSettings.serverUrl)
        }
    }

    @Test
    fun `signing out keeps the choices`() = runBlocking {
        FakeAudiobookshelf(Generation.BOTH).use { server ->
            val app = SignedInApp()
            app.api.login(server.url, "reader", "secret")
            app.settings.save(picked)

            app.api.logout()

            assertPicked(opened(app.settings.currentSettings))
        }
    }
}
