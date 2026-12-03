package com.audiobookbay.app.ui.screens.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.audiobookbay.app.data.remote.TorBoxApi
import com.audiobookbay.app.data.storage.DownloadEngineSettings
import com.audiobookbay.app.data.storage.DownloadFolderSettings
import com.audiobookbay.app.data.storage.DownloadNetworkSettings
import com.audiobookbay.app.domain.repository.TorrentDownloadManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import timber.log.Timber
import javax.inject.Inject

/** Result of checking a stored TorBox key against the account. */
sealed interface TorBoxStatus {
    data object Idle : TorBoxStatus
    data object Checking : TorBoxStatus
    data object Missing : TorBoxStatus
    data class Ready(val plan: String, val expires: String?) : TorBoxStatus
    data object Invalid : TorBoxStatus
    data object Unreachable : TorBoxStatus
}

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val folders: DownloadFolderSettings,
    private val manager: TorrentDownloadManager,
    network: DownloadNetworkSettings,
    private val keys: com.audiobookbay.app.data.storage.ApiKeySettings,
    private val searchFormatting: com.audiobookbay.app.data.storage.SearchFormattingSettings,
    private val discovery: com.audiobookbay.app.domain.repository.RecommendationRepository? = null,
    private val torBoxKeys: com.audiobookbay.app.data.storage.TorBoxKeySettings? = null,
    private val engines: DownloadEngineSettings? = null,
    private val torBox: TorBoxApi? = null,
) : ViewModel() {
    private val _historyClearFailed = MutableStateFlow(false)
    val historyClearFailed = _historyClearFailed.asStateFlow()
    fun clearRecommendationHistory() { viewModelScope.launch {
        try { discovery?.clear(); _historyClearFailed.value = false }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { _historyClearFailed.value = true }
    } }
    val formatSearchResults = searchFormatting.enabled.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
    private val _formatSearchSaveFailed = MutableStateFlow(false)
    val formatSearchSaveFailed = _formatSearchSaveFailed.asStateFlow()
    fun setFormatSearchResults(enabled: Boolean) { viewModelScope.launch {
        try { searchFormatting.setEnabled(enabled); _formatSearchSaveFailed.value = false }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { _formatSearchSaveFailed.value = true }
    } }
    val keyConfigured = keys.configured
    private val _keyBusy = MutableStateFlow(false)
    val keyBusy = _keyBusy.asStateFlow()
    private val _keyError = MutableStateFlow(false)
    val keyError = _keyError.asStateFlow()
    private val _keyFailure = MutableStateFlow<com.audiobookbay.app.data.storage.ApiKeyFailure?>(null)
    val keyFailure = _keyFailure.asStateFlow()
    private val _keySaved = MutableStateFlow(false)
    val keySaved = _keySaved.asStateFlow()

    // --- TorBox (debrid) ---
    val torBoxConfigured = torBoxKeys?.configured ?: MutableStateFlow(false)
    val torBoxEnabled = (engines?.torBoxEnabled ?: flowOf(false))
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
    private val _torBoxBusy = MutableStateFlow(false)
    val torBoxBusy = _torBoxBusy.asStateFlow()
    private val _torBoxSaved = MutableStateFlow(false)
    val torBoxSaved = _torBoxSaved.asStateFlow()
    private val _torBoxError = MutableStateFlow<Int?>(null)
    val torBoxError = _torBoxError.asStateFlow()
    private val _torBoxFailure = MutableStateFlow<com.audiobookbay.app.data.storage.ApiKeyFailure?>(null)
    val torBoxFailure = _torBoxFailure.asStateFlow()
    private val _torBoxStatus = MutableStateFlow<TorBoxStatus>(TorBoxStatus.Idle)
    val torBoxStatus = _torBoxStatus.asStateFlow()

    /** Checks the stored key against the account so a wrong key is not discovered mid-download. */
    fun checkTorBox() {
        val client = torBox ?: return
        val stored = torBoxKeys ?: return
        if (!stored.configured.value) { _torBoxStatus.value = TorBoxStatus.Missing; return }
        if (_torBoxStatus.value == TorBoxStatus.Checking) return
        _torBoxStatus.value = TorBoxStatus.Checking
        viewModelScope.launch {
            try {
                val account = client.verify(stored.key())
                _torBoxStatus.value = TorBoxStatus.Ready(account.planName, account.expiresAt?.take(10))
            } catch (e: CancellationException) {
                throw e
            } catch (e: com.audiobookbay.app.data.remote.TorBoxException) {
                _torBoxStatus.value = if (e.status == 401) TorBoxStatus.Invalid else TorBoxStatus.Unreachable
            } catch (_: Exception) {
                _torBoxStatus.value = TorBoxStatus.Unreachable
            }
        }
    }

    fun saveTorBoxKey(input: String, verify: Boolean) {
        val stored = torBoxKeys ?: return
        if (_torBoxBusy.value) return
        _torBoxBusy.value = true
        _torBoxError.value = null
        _torBoxFailure.value = null
        _torBoxSaved.value = false
        viewModelScope.launch {
            try {
                stored.save(input)
                _torBoxSaved.value = true
                if (stored.configured.value) {
                    if (input.isNotBlank()) checkTorBox()
                } else {
                    // Removing the key turns the engine off so a download cannot start without one.
                    runCatching { engines?.setTorBoxEnabled(false) }
                    _torBoxStatus.value = TorBoxStatus.Missing
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val category = (e as? com.audiobookbay.app.data.storage.ApiKeySaveException)?.failure
                    ?: com.audiobookbay.app.data.storage.ApiKeyFailure.STORAGE
                Timber.w("TorBox key save failed: %s", category.name)
                _torBoxFailure.value = category
            } finally {
                _torBoxBusy.value = false
            }
        }
    }

    fun setTorBoxEnabled(enabled: Boolean) {
        val settings = engines ?: return
        _torBoxError.value = null
        viewModelScope.launch {
            try {
                settings.setTorBoxEnabled(enabled)
                _torBoxSaved.value = false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _torBoxError.value = 0
            }
        }
    }

    fun saveApiKey(input: String) {
        if (_keyBusy.value) return
        _keyBusy.value = true
        _keyError.value = false
        _keyFailure.value = null
        _keySaved.value = false
        viewModelScope.launch {
            try {
                keys.save(input)
                _keySaved.value = true
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val category = (e as? com.audiobookbay.app.data.storage.ApiKeySaveException)?.failure
                    ?: com.audiobookbay.app.data.storage.ApiKeyFailure.STORAGE
                timber.log.Timber.w("API key save failed: %s", category.name)
                _keyFailure.value = category
                _keyError.value = true
            }
            finally { _keyBusy.value = false }
        }
    }
    val folder = folders.folder.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val wifiOnly = network.wifiOnly.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
    private val _error = MutableStateFlow(false)
    val error = _error.asStateFlow()
    private val _networkError = MutableStateFlow(false)
    val networkError = _networkError.asStateFlow()
    private val _busy = MutableStateFlow(false)
    val busy = _busy.asStateFlow()
    fun label(uri: String?) = folders.display(uri)
    fun select(uri: String) {
        if (_busy.value) return
        _busy.value = true; _error.value = false
        viewModelScope.launch {
            try { folders.select(uri) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { _error.value = true }
            finally { _busy.value = false }
        }
    }
    fun setWifiOnly(enabled: Boolean) {
        _networkError.value = false
        viewModelScope.launch {
            try { manager.updateNetworkSettings(enabled, maxDownloadSpeedBytes = 0, maxUploadSpeedBytes = 0) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { _networkError.value = true }
        }
    }
}
