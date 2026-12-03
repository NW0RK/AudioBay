package com.audiobookbay.app

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.audiobookbay.app.data.storage.DownloadEngineSettings
import com.audiobookbay.app.data.storage.TorBoxKeySettings
import com.audiobookbay.app.data.storage.normalizeTorBoxKey
import com.audiobookbay.app.domain.model.DownloadEngine
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DownloadEngineSettingsTest {
    @get:Rule val temporaryFolder = TemporaryFolder()
    private lateinit var scope: CoroutineScope
    private lateinit var dataStore: DataStore<Preferences>
    private val keys = mockk<TorBoxKeySettings>()

    @Before fun setUp() {
        scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        dataStore = PreferenceDataStoreFactory.create(scope = scope) {
            File(temporaryFolder.root, "engine.preferences_pb")
        }
        every { keys.configured } returns MutableStateFlow(true)
        coEvery { keys.key() } returns "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
    }

    @After fun tearDown() { scope.cancel() }

    private fun settings() = DownloadEngineSettings(dataStore, keys, Dispatchers.IO)

    @Test fun newDownloadsUseTheBuiltInEngineUntilTorBoxIsEnabled() = runBlocking {
        val settings = settings()
        assertEquals(DownloadEngine.BUILT_IN, settings.currentEngine())
        settings.setTorBoxEnabled(true)
        assertEquals(DownloadEngine.TORBOX, settings.currentEngine())
        settings.setTorBoxEnabled(false)
        assertEquals(DownloadEngine.BUILT_IN, settings.currentEngine())
        assertEquals(false, settings.torBoxEnabled.first())
    }

    @Test fun enablingTorBoxWithoutAKeyIsRefused() {
        every { keys.configured } returns MutableStateFlow(false)
        assertThrows(IllegalStateException::class.java) {
            runBlocking { settings().setTorBoxEnabled(true) }
        }
    }

    /** A key that was cleared after the switch was flipped must not leave TorBox in charge. */
    @Test fun missingKeyFallsBackToTheBuiltInEngine() = runBlocking {
        coEvery { keys.key() } returns ""
        val settings = settings()
        settings.setTorBoxEnabled(true)
        assertEquals(DownloadEngine.BUILT_IN, settings.currentEngine())
    }
}

class TorBoxKeyValidationTest {
    @Test fun stripsPastedPrefixesAndQuotes() {
        val key = "1a2b3c4d-5e6f-7a8b-9c0d-1e2f3a4b5c6d"
        assertEquals(key, normalizeTorBoxKey("  $key  "))
        assertEquals(key, normalizeTorBoxKey("\uFEFF\"$key\"\n"))
        assertEquals(key, normalizeTorBoxKey("Bearer $key"))
        assertEquals("", normalizeTorBoxKey("   "))
    }

    @Test fun rejectsLabelsAndUnsafeCharacters() {
        listOf("API key: abc", "abc\ndef", "a".repeat(129), "ключ").forEach { value ->
            assertThrows(IllegalArgumentException::class.java) { normalizeTorBoxKey(value) }
        }
    }
}
