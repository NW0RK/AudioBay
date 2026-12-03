package com.audiobookbay.app.data.storage

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import com.audiobookbay.app.di.IoDispatcher
import com.audiobookbay.app.domain.model.DownloadEngine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Which acquisition engine new downloads use.
 *
 * The choice is read when a download starts and then stored with that download, so switching
 * later never restarts or migrates a transfer that is already in progress.
 */
@Singleton
class DownloadEngineSettings @Inject constructor(
    private val preferences: DataStore<Preferences>,
    private val keys: TorBoxKeySettings,
    @IoDispatcher private val io: CoroutineDispatcher,
) {
    val torBoxEnabled: Flow<Boolean> = preferences.data
        .map { it[TORBOX] ?: false }
        .distinctUntilChanged()

    /** Only a saved key can turn TorBox on, so a half-configured account cannot silently take over. */
    suspend fun setTorBoxEnabled(enabled: Boolean) = withContext(io) {
        if (enabled) check(keys.configured.value) { "Add a TorBox API key first" }
        preferences.edit { it[TORBOX] = enabled }
    }

    /** Resolves the engine for a download that is starting now. */
    suspend fun currentEngine(): DownloadEngine = withContext(io) {
        val enabled = torBoxEnabled.first()
        if (enabled && keys.key().isNotBlank()) DownloadEngine.TORBOX else DownloadEngine.BUILT_IN
    }

    companion object {
        internal val TORBOX = booleanPreferencesKey("torbox_downloads")
    }
}
