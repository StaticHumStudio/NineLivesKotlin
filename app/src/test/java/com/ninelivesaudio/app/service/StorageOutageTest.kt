package com.ninelivesaudio.app.service

import android.content.ContextWrapper
import android.content.SharedPreferences
import com.ninelivesaudio.app.data.remote.MemoryPrefs
import com.ninelivesaudio.app.domain.model.AppSettings
import com.ninelivesaudio.app.service.download.settingsReadyForDrain
import com.ninelivesaudio.app.startUpOnceSettingsAreReadable
import com.ninelivesaudio.app.ui.settings.SavedFingerprint
import com.ninelivesaudio.app.ui.settings.savedFingerprint
import java.io.File
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Encrypted storage that cannot be opened at launch, and comes back later. */
class StorageOutageTest {

    @get:Rule val folder = TemporaryFolder()

    private val disk = MemoryPrefs()
    private var broken = false

    private fun manager(prefs: SharedPreferences = disk): SettingsManager {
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

    /** What an earlier, healthy launch left on disk. */
    private fun signedInDisk() = runBlocking {
        val before = manager()
        before.updateSettings { it.copy(serverUrl = "https://abs.local", onboardingComplete = true) }
        before.saveAuthToken("token", "https://abs.local")
        before.saveAuthUserIdIfCurrent("token", "user-1")
        before.saveCurrentPlaybackBookId("book-1")
        before.saveTrustedCertificateFingerprint("abs.local", "AA:BB")
        before.getDeviceId()
    }

    @Test
    fun `reads during an outage answer nothing, and the real values after it`() = runBlocking {
        val realDeviceId = signedInDisk()
        val stored = disk.stored
        broken = true
        val settings = manager()
        settings.loadSettings()

        assertTrue(settings.storageUnavailable.value)
        assertNull(settings.getCurrentPlaybackBookId())
        assertNull(settings.getAuthUserId())
        val temporary = settings.getDeviceId()
        assertNotEquals(realDeviceId, temporary)
        assertEquals("one temporary id for the whole process", temporary, settings.getDeviceId())

        broken = false
        settings.loadSettings()

        assertFalse(settings.storageUnavailable.value)
        assertEquals("https://abs.local", settings.currentSettings.serverUrl)
        assertTrue(settings.hasAuthToken.value)
        assertEquals("book-1", settings.getCurrentPlaybackBookId())
        assertEquals("user-1", settings.getAuthUserId())
        assertEquals(realDeviceId, settings.getDeviceId())
        assertEquals("nothing on disk changed", stored, disk.stored)
    }

    @Test
    fun `one unreadable entry does not throw either`() = runBlocking {
        val oneBadEntry = object : SharedPreferences by disk {
            override fun getString(key: String, defValue: String?): String? =
                if (key == "app_settings") disk.getString(key, defValue) else throw SecurityException("bad entry")
        }
        val settings = manager(oneBadEntry)
        settings.loadSettings()
        val stored = disk.stored

        assertNull(settings.getCurrentPlaybackBookId())
        assertNull(settings.getAuthUserId())
        assertEquals(settings.getDeviceId(), settings.getDeviceId())
        assertEquals("the unreadable device id stays on disk", stored, disk.stored)
    }

    @Test
    fun `a stopping player neither crashes nor forgets the book it could not read`() = runBlocking {
        signedInDisk()
        broken = true
        val settings = manager()
        settings.loadSettings()
        settings.clearCurrentPlaybackBookId()
        settings.saveCurrentPlaybackBookId("book-2")

        // Storage answers again, but nothing has read it yet.
        broken = false
        settings.clearCurrentPlaybackBookId()

        assertEquals("book-1", settings.getCurrentPlaybackBookId())
        settings.loadSettings()
        settings.clearCurrentPlaybackBookId()
        assertNull(settings.getCurrentPlaybackBookId())
    }

    @Test
    fun `a failed fingerprint read is never reported as no fingerprint`() {
        signedInDisk()
        broken = true
        try {
            manager().getTrustedCertificateFingerprint("abs.local")
            fail("a failed read answered as first contact")
        } catch (_: SecurityException) {
        }
    }

    @Test
    fun `Settings shows an unreadable fingerprint as unreadable, and Reset clears only that one`() {
        signedInDisk()
        disk.edit().putString("trusted_cert_fingerprint_::1", "CC:DD").commit()
        val oneBadFingerprint = object : SharedPreferences by disk {
            override fun getString(key: String, defValue: String?): String? =
                if (key == "trusted_cert_fingerprint_::1" && disk.contains(key)) throw SecurityException("bad entry")
                else disk.getString(key, defValue)
        }
        val settings = manager(oneBadFingerprint)
        assertEquals(SavedFingerprint.UNREADABLE, settings.savedFingerprint("::1"))

        settings.clearTrustedCertificateFingerprint("::1")
        assertEquals(SavedFingerprint.NONE, settings.savedFingerprint("::1"))
        assertEquals(SavedFingerprint.SAVED, settings.savedFingerprint("abs.local"))
        assertEquals(SavedFingerprint.NONE, settings.savedFingerprint(null))
    }

    @Test
    fun `a load cancelled before the token is known does not count as loaded`() = runBlocking {
        signedInDisk()
        val settings = manager()
        val caller = launch(start = CoroutineStart.LAZY) { settings.loadSettings() }
        disk.afterRead = { key -> if (key == "auth_token") caller.cancel() }
        caller.join()
        assertFalse(settings.isLoaded.value)

        disk.afterRead = {}
        settings.loadSettings()
        assertTrue(settings.isLoaded.value)
        assertTrue(settings.hasAuthToken.value)
    }

    @Test
    fun `startup waits out the outage and then runs exactly once`() = runBlocking {
        signedInDisk()
        broken = true
        val settings = manager()
        val seen = mutableListOf<AppSettings>()
        val startup = launch(start = CoroutineStart.UNDISPATCHED) {
            startUpOnceSettingsAreReadable({ settings.loadSettings() }, settings.storageUnavailable) {
                seen += settings.currentSettings
            }
        }
        while (!settings.isLoaded.value) yield()

        settings.loadSettings() // Retry, still broken
        yield()
        assertTrue(seen.isEmpty())

        broken = false
        settings.loadSettings() // Retry
        startup.join()
        settings.loadSettings() // Retry tapped twice, or another caller
        yield()
        assertEquals(listOf("https://abs.local"), seen.map { it.serverUrl })
    }

    @Test
    fun `an ordinary startup loads first and then runs at once`() = runBlocking {
        signedInDisk()
        val settings = manager()
        val order = mutableListOf<String>()
        startUpOnceSettingsAreReadable({ settings.loadSettings(); order += "load" }, settings.storageUnavailable) {
            order += "start"
        }
        assertEquals(listOf("load", "start"), order)
    }

    @Test
    fun `a download drain stands down during an outage and runs after it`() = runBlocking {
        signedInDisk()
        broken = true
        val settings = manager()
        var stoodDown = 0
        suspend fun ready() = settingsReadyForDrain(
            loadSettings = { settings.loadSettings() },
            storageUnavailable = { settings.storageUnavailable.value },
            standDown = { stoodDown++ },
        )

        assertFalse(ready())
        assertEquals(1, stoodDown)

        broken = false
        assertTrue(ready())
        assertEquals(1, stoodDown)
    }
}
