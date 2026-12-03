package com.audiobookbay.app.torrent

import com.audiobookbay.app.data.local.dao.DownloadDao
import com.audiobookbay.app.data.storage.DownloadEngineSettings
import com.audiobookbay.app.domain.model.DownloadEngine
import com.audiobookbay.app.domain.model.DownloadItem
import com.audiobookbay.app.domain.model.DownloadMetadata
import com.audiobookbay.app.domain.model.TorrentFile
import com.audiobookbay.app.domain.model.TorrentInfo
import com.audiobookbay.app.domain.repository.TorrentDownloadManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import timber.log.Timber
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Sends each download to the engine that owns it.
 *
 * The engine is chosen once, when a download starts, and then stored with that download. Pause,
 * resume, file selection and removal are routed by the stored engine, so switching the setting
 * later never restarts or migrates work that is already in progress.
 */
@Singleton
class DownloadManagerRouter @Inject constructor(
    private val torrent: TorrentDownloadManagerImpl,
    private val torBox: TorBoxDownloadManager,
    private val settings: DownloadEngineSettings,
    private val dao: DownloadDao,
) : TorrentDownloadManager {

    private val startedWith = ConcurrentHashMap<String, DownloadEngine>()

    private fun engineOf(engine: DownloadEngine): TorrentDownloadManager =
        if (engine == DownloadEngine.TORBOX) torBox else torrent

    override suspend fun initialize() {
        torrent.initialize()
        // TorBox has no native session, but loading its saved queue marks interrupted transfers
        // as paused instead of leaving them looking active after a restart.
        torBox.initialize()
    }

    override suspend fun shutdown() {
        torrent.shutdown()
        torBox.shutdown()
    }

    /**
     * Stops each engine only if it has nothing left to transfer. Called when the foreground
     * service goes idle, so a fresh start always builds a clean session.
     */
    internal suspend fun shutdownIfIdle() {
        torrent.shutdownIfIdle()
        torBox.shutdownIfIdle()
    }

    override suspend fun startDownload(
        audiobookId: String,
        magnetUri: String,
        metadata: DownloadMetadata,
        selectedFiles: List<Int>?,
    ): Result<DownloadItem> = route {
        val engine = settings.currentEngine()
        engineOf(engine).startDownload(audiobookId, magnetUri, metadata, selectedFiles).onSuccess { item ->
            startedWith[item.infoHash] = engine
        }
    }

    override suspend fun startDownloadFromFile(
        audiobookId: String,
        torrentFile: File,
        metadata: DownloadMetadata,
        selectedFiles: List<Int>?,
    ): Result<DownloadItem> = route {
        val engine = settings.currentEngine()
        engineOf(engine).startDownloadFromFile(audiobookId, torrentFile, metadata, selectedFiles).onSuccess { item ->
            startedWith[item.infoHash] = engine
        }
    }

    override suspend fun updateMetadata(infoHash: String, metadata: DownloadMetadata): Result<Unit> =
        owner(infoHash) { it.updateMetadata(infoHash, metadata) }

    override suspend fun pauseDownload(infoHash: String): Result<Unit> = owner(infoHash) { it.pauseDownload(infoHash) }

    override suspend fun resumeDownload(infoHash: String): Result<Unit> = owner(infoHash) { it.resumeDownload(infoHash) }

    override suspend fun cancelDownload(infoHash: String, deleteFiles: Boolean): Result<Unit> = route {
        startedWith.remove(infoHash)
        val result = ownerOrNull(infoHash) { it.cancelDownload(infoHash, deleteFiles) }
        // Fall back to the built-in engine so a stale queue row can always be removed.
        result ?: torrent.cancelDownload(infoHash, deleteFiles)
    }

    override suspend fun fetchTorrentMetadata(magnetUri: String, timeoutMs: Long): Result<TorrentInfo> = route {
        // Metadata preview follows the current choice; TorBox can only answer for torrents it holds.
        val engine = settings.currentEngine()
        if (engine == DownloadEngine.TORBOX) {
            torBox.fetchTorrentMetadata(magnetUri, timeoutMs)
        } else torrent.fetchTorrentMetadata(magnetUri, timeoutMs)
    }

    /**
     * One queue for both engines, ordered by when each download was added. Keeping a single flow
     * means the screen, the notification and the foreground service never see duplicates.
     */
    override fun observeDownloads(): Flow<List<DownloadItem>> =
        combine(torrent.observeDownloads(), torBox.observeDownloads()) { builtIn, debrid ->
            (builtIn + debrid).sortedByDescending { it.addedTimestamp }
        }

    override fun observeDownload(infoHash: String): Flow<DownloadItem?> =
        combine(torrent.observeDownload(infoHash), torBox.observeDownload(infoHash)) { builtIn, debrid ->
            // TorBox rows are stored with their engine, so only one side ever returns an item.
            debrid ?: builtIn
        }

    override suspend fun listFiles(infoHash: String): Result<List<TorrentFile>> =
        dispatch(infoHash) { it.listFiles(infoHash) }

    override suspend fun setFilePriorities(infoHash: String, filePriorities: Map<Int, Boolean>): Result<Unit> =
        dispatch(infoHash) { it.setFilePriorities(infoHash, filePriorities) }

    /** Wi-Fi-only is enforced by the built-in engine; TorBox reads the same stored setting. */
    override suspend fun updateNetworkSettings(wifiOnly: Boolean, maxDownloadSpeedBytes: Long, maxUploadSpeedBytes: Long) {
        torrent.updateNetworkSettings(wifiOnly, maxDownloadSpeedBytes, maxUploadSpeedBytes)
        torBox.updateNetworkSettings(wifiOnly, maxDownloadSpeedBytes, maxUploadSpeedBytes)
    }

    private suspend fun ownerOrNull(
        infoHash: String,
        block: suspend (TorrentDownloadManager) -> Result<Unit>,
    ): Result<Unit>? {
        val engine = startedWith[infoHash] ?: rowEngine(infoHash) ?: return null
        return block(engineOf(engine))
    }

    private suspend fun <T> dispatch(
        infoHash: String,
        block: suspend (TorrentDownloadManager) -> Result<T>,
    ): Result<T> {
        val engine = startedWith[infoHash] ?: rowEngine(infoHash)
            ?: return Result.failure(IllegalStateException("Download not found"))
        return block(engineOf(engine))
    }

    private suspend fun owner(infoHash: String, block: suspend (TorrentDownloadManager) -> Result<Unit>): Result<Unit> =
        ownerOrNull(infoHash, block)
            ?: Result.failure(IllegalStateException("Download not found"))

    /** Reads the stored engine for a queue row, falling back to the built-in engine. */
    private suspend fun rowEngine(infoHash: String): DownloadEngine? = try {
        dao.getDownloadByInfoHash(infoHash)?.let { row ->
            runCatching { DownloadEngine.valueOf(row.engine) }.getOrDefault(DownloadEngine.BUILT_IN)
        }
    } catch (e: Exception) {
        Timber.w(e, "Cannot read the engine for a download")
        null
    }

    private suspend fun <T> route(block: suspend () -> Result<T>): Result<T> = try {
        block()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e, "Download routing failed")
        Result.failure(e)
    }
}
