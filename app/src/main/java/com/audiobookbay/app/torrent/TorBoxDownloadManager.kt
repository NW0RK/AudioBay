package com.audiobookbay.app.torrent

import android.content.Context
import android.util.AtomicFile
import com.audiobookbay.app.data.local.dao.DownloadDao
import com.audiobookbay.app.data.local.entity.DownloadEntity
import com.audiobookbay.app.data.local.entity.DownloadHistoryEntity
import com.audiobookbay.app.data.remote.TorBoxApi
import com.audiobookbay.app.data.remote.TorBoxException
import com.audiobookbay.app.data.remote.TorBoxFile
import com.audiobookbay.app.data.remote.TorBoxTorrent
import com.audiobookbay.app.data.remote.await
import com.audiobookbay.app.data.storage.BookFolders
import com.audiobookbay.app.data.storage.BookPublisher
import com.audiobookbay.app.data.storage.DownloadNetworkSettings
import com.audiobookbay.app.data.storage.PublicationFile
import com.audiobookbay.app.data.storage.TorBoxKeySettings
import com.audiobookbay.app.di.IoDispatcher
import com.audiobookbay.app.domain.model.*
import com.audiobookbay.app.domain.repository.TorrentDownloadManager
import com.audiobookbay.app.torrent.service.TorrentDownloadService
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Request
import timber.log.Timber
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
private data class SavedTorBox(
    val item: DownloadItem,
    /** TorBox's own torrent ID; the account is the authority for these files. */
    val torrentId: Long,
    val magnet: String? = null,
    val selected: List<Long>? = null,
    /** Torrent file indices chosen before TorBox listed the files; resolved to IDs later. */
    val selectedIndices: List<Int>? = null,
    val files: List<TorrentFile>? = null,
    val verifiedFiles: List<PublicationFile>? = null,
)

/** Internal signal: the transfer stopped on purpose (Wi-Fi-only) and already saved its state. */
private class PausedTransfer : Exception()

/**
 * Downloads audiobooks through TorBox: TorBox fetches the torrent on its servers, then this engine
 * pulls the finished files over HTTPS into private staging and hands them to [BookPublisher].
 *
 * Publishing, verification and cleanup are shared with the built-in torrent engine, so the shared
 * audiobook folder ends up identical whichever engine was used.
 */
@Singleton
class TorBoxDownloadManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val api: TorBoxApi,
    private val keys: TorBoxKeySettings,
    private val dao: DownloadDao,
    private val json: Json,
    private val publisher: BookPublisher,
    private val networkSettings: DownloadNetworkSettings,
    private val networkStatus: NetworkStatus,
    private val staging: DownloadStaging,
    @IoDispatcher private val io: CoroutineDispatcher,
) : TorrentDownloadManager {
    private val scope = CoroutineScope(SupervisorJob() + io)
    private val lock = Mutex()
    @Volatile private var wifiOnly = false
    private var loaded = false
    private val runtimeItems = MutableStateFlow<Map<String, DownloadItem?>>(emptyMap())
    private var watcher: Job? = null
    private val active = ConcurrentHashMap<String, Job>()
    private val records = mutableMapOf<String, SavedTorBox>()
    private val publications = ConcurrentHashMap<String, Job>()
    private val stateDir get() = File(context.filesDir, "torbox-state")

    init {
        scope.launch {
            networkSettings.wifiOnly
                .catch { Timber.w(it, "Cannot observe Wi-Fi-only setting") }
                .collect { enabled ->
                    lock.withLock {
                        wifiOnly = enabled
                        if (!enabled || networkStatus.isUnmetered()) {
                            records.values.filter { it.item.status == DownloadStatus.WAITING_FOR_WIFI }
                                .forEach { startTransferLocked(it) }
                        }
                    }
                }
        }
        // While anything waits for Wi-Fi, re-check the connection so it resumes on its own.
        scope.launch {
            while (isActive) {
                delay(5_000)
                lock.withLock {
                    if (wifiOnly && networkStatus.isUnmetered()) {
                        records.values.filter { it.item.status == DownloadStatus.WAITING_FOR_WIFI }
                            .forEach { startTransferLocked(it) }
                    }
                }
            }
        }
    }

    override suspend fun initialize() = withContext(io) {
        lock.withLock {
            loadRecordsLocked()
            wifiOnly = networkSettings.wifiOnly.first()
        }
    }

    override suspend fun shutdown() = withContext(io) {
        lock.withLock {
            active.values.forEach { it.cancel() }
            active.clear()
            publications.values.forEach { it.cancel() }
            publications.clear()
            records.values.filter { it.item.status in TRANSFER_STATUSES || it.item.status == DownloadStatus.PUBLISHING }
                .forEach { saved ->
                    runCatching {
                        persist(saved.copy(item = saved.item.copy(
                            status = if (saved.item.status == DownloadStatus.PUBLISHING) DownloadStatus.PUBLICATION_FAILED else DownloadStatus.PAUSED,
                            downloadSpeedBytesPerSec = 0, uploadSpeedBytesPerSec = 0,
                            errorMessage = if (saved.item.status == DownloadStatus.PUBLISHING) "Publication interrupted" else saved.item.errorMessage,
                        )))
                    }.onFailure { Timber.e(it, "Cannot persist paused TorBox download") }
                }
            loaded = true
        }
    }

    /**
     * Stops inactive transfers when the foreground service goes idle, so a later start builds a
     * fresh session instead of reusing one whose jobs already ended.
     */
    internal suspend fun shutdownIfIdle() = withContext(io) {
        lock.withLock {
            if (records.values.none { it.item.status in TRANSFER_STATUSES || it.item.status == DownloadStatus.PUBLISHING } &&
                active.values.none { it.isActive } && publications.values.none { it.isActive }
            ) {
                active.clear()
                publications.clear()
                loaded = true
            }
        }
    }

    override suspend fun startDownload(
        audiobookId: String,
        magnetUri: String,
        metadata: DownloadMetadata,
        selectedFiles: List<Int>?,
    ): Result<DownloadItem> = untracked {
        check(magnetUri.startsWith("magnet:?")) { "Enter a magnet link beginning with magnet:?" }
        val hash = magnetHash(magnetUri) ?: error("The magnet link has no usable info hash")
        BookFolders.name(metadata.author); BookFolders.name(metadata.title)
        add(audiobookId, metadata, magnet = magnetUri, torrentFile = null, knownHash = hash, selected = selectedFiles)
    }

    override suspend fun startDownloadFromFile(
        audiobookId: String,
        torrentFile: File,
        metadata: DownloadMetadata,
        selectedFiles: List<Int>?,
    ): Result<DownloadItem> = untracked {
        require(torrentFile.length() in 1..(10 * 1024 * 1024)) { "Torrent file is empty or too large" }
        BookFolders.name(metadata.author); BookFolders.name(metadata.title)
        add(audiobookId, metadata, magnet = null, torrentFile = torrentFile.readBytes(), knownHash = null, selected = selectedFiles)
    }

    /**
     * Adds a torrent to the account, then registers it here. The lock is deliberately not held
     * across the TorBox request, so pausing or removing another download is never blocked by a
     * slow upload.
     */
    private suspend fun add(
        audiobookId: String,
        metadata: DownloadMetadata,
        magnet: String?,
        torrentFile: ByteArray?,
        knownHash: String?,
        selected: List<Int>?,
    ): DownloadItem {
        val key = lock.withLock { loadRecordsLocked(); key() }
        val name = metadata.title.trim()
        // Re-adding a book the account already holds would create a second copy against the quota.
        val existing = knownHash?.let { hash ->
            runCatching { api.torrents(key) }.getOrNull()
                ?.firstOrNull { it.hash?.equals(hash, ignoreCase = true) == true }
        }
        val torrentId = existing?.id ?: if (magnet != null) api.addMagnet(key, magnet, name)
        else api.addTorrentFile(key, checkNotNull(torrentFile), name)
        val hash = (existing?.hash ?: knownHash ?: "torbox-$torrentId").lowercase()
        return lock.withLock {
            records[hash]?.let { return@withLock it.item }
            val directory = staging.root(DownloadEngine.TORBOX).apply { check(isDirectory || mkdirs()) }
            val item = DownloadItem(
                id = hash, audiobookId = audiobookId, title = name, infoHash = hash,
                destinationPath = File(directory, hash).apply { check(isDirectory || mkdirs()) }.path,
                status = DownloadStatus.PREPARING, author = metadata.author.trim(),
                destinationTreeUri = metadata.destinationTreeUri, engine = DownloadEngine.TORBOX,
            )
            val saved = SavedTorBox(item, torrentId, magnet = magnet, selectedIndices = selected)
            // Registering the transfer also saves the row, so the queue never shows a starting
            // download without a job behind it.
            startTransferLocked(saved)
            TorrentDownloadService.start(context)
            records[hash]?.item ?: item
        }
    }

    override suspend fun updateMetadata(infoHash: String, metadata: DownloadMetadata): Result<Unit> = operation {
        loadRecordsLocked()
        val saved = records[infoHash] ?: error("Download not found")
        check(saved.item.status != DownloadStatus.PUBLISHING && saved.item.publishedFolderUri == null) { "Cannot rename a publishing or published book" }
        BookFolders.name(metadata.author); BookFolders.name(metadata.title)
        persist(saved.copy(item = saved.item.copy(
            author = metadata.author.trim(), title = metadata.title.trim(), destinationTreeUri = metadata.destinationTreeUri,
        )))
    }

    override suspend fun pauseDownload(infoHash: String): Result<Unit> = operation {
        loadRecordsLocked()
        val saved = records[infoHash] ?: error("Download not found")
        active.remove(infoHash)?.cancel()
        if (saved.item.status in TRANSFER_STATUSES) {
            persist(saved.copy(item = saved.item.copy(
                status = DownloadStatus.PAUSED, downloadSpeedBytesPerSec = 0, uploadSpeedBytesPerSec = 0,
            )))
        }
    }

    override suspend fun resumeDownload(infoHash: String): Result<Unit> = operation {
        loadRecordsLocked()
        val saved = records[infoHash] ?: error("Download not found")
        require(!saved.item.author.isNullOrBlank() && !saved.item.destinationTreeUri.isNullOrBlank()) {
            "Enter author, title and shared folder before resuming"
        }
        check(saved.item.publishedFolderUri == null) { "Book is already published" }
        key()
        TorrentDownloadService.start(context)
        if (saved.verifiedFiles != null) {
            persist(saved.copy(item = saved.item.copy(status = DownloadStatus.PUBLISHING, errorMessage = null)))
            publications[infoHash]?.cancel()
            publications.remove(infoHash)
            startPublication(saved)
            return@operation
        }
        startTransferLocked(saved.copy(item = saved.item.copy(
            status = DownloadStatus.QUEUED, errorMessage = null, downloadSpeedBytesPerSec = 0,
        )))
    }

    override suspend fun cancelDownload(infoHash: String, deleteFiles: Boolean): Result<Unit> = operation {
        loadRecordsLocked()
        active.remove(infoHash)?.cancel()
        publications.remove(infoHash)?.cancel()
        val saved = records.remove(infoHash)
        runtimeItems.update { it + (infoHash to null) }
        dao.deleteDownloadByInfoHash(infoHash)
        AtomicFile(File(stateDir, "$infoHash.json")).delete()
        // Shared copies stay on the phone and nothing is deleted from the TorBox account: removing a
        // queue item must never change the user's quota. Only unfinished private staging may go.
        if (deleteFiles) saved?.let { stagingDirectory(it) }?.let { runCatching { it.deleteRecursively() } }
    }

    override suspend fun fetchTorrentMetadata(magnetUri: String, timeoutMs: Long): Result<TorrentInfo> = untracked {
        val hash = magnetHash(magnetUri) ?: error("The magnet link has no usable info hash")
        val torrent = awaitTorrent(hash, timeoutMs)
            ?: throw TorBoxException("TorBox does not have this torrent yet. Start the download to let TorBox fetch it.")
        TorrentInfo(
            infoHash = torrent.hash.orEmpty(), magnetUri = magnetUri, totalSizeBytes = torrent.sizeBytes,
            seeders = torrent.seeds, leechers = torrent.peers,
            files = torrent.files.mapIndexed { index, file ->
                TorrentFile(index, file.name, file.sizeBytes, TorrentFiles.isAudio(file.name))
            },
        )
    }

    /** TorBox only exposes a file list once it holds the metadata, so poll briefly instead of failing. */
    private suspend fun awaitTorrent(hash: String, timeoutMs: Long): TorBoxTorrent? {
        val key = lock.withLock { key() }
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(1_000, 120_000)
        while (true) {
            val torrent = runCatching { api.torrents(key) }.getOrNull()
                ?.firstOrNull { it.hash?.equals(hash, ignoreCase = true) == true }
            if (torrent != null && torrent.files.isNotEmpty()) return torrent
            if (System.currentTimeMillis() >= deadline) return torrent
            delay(2_000)
        }
    }

    override fun observeDownloads(): Flow<List<DownloadItem>> = combine(dao.observeAllDownloads(), runtimeItems) { rows, runtime ->
        val items = rows.associate { it.infoHash to it.toDomain() }.toMutableMap()
        runtime.forEach { (hash, item) -> if (item == null) items.remove(hash) else items[hash] = item }
        items.values.filter { it.engine == DownloadEngine.TORBOX }
            .sortedByDescending { it.addedTimestamp }.map(::visibleState)
    }

    override fun observeDownload(infoHash: String): Flow<DownloadItem?> = combine(dao.observeDownloadByInfoHash(infoHash), runtimeItems) { row, runtime ->
        val item = if (runtime.containsKey(infoHash)) runtime[infoHash] else row?.toDomain()
        // Only own TorBox rows: the shared table also holds downloads owned by the torrent engine.
        item?.takeIf { it.engine == DownloadEngine.TORBOX }?.let(::visibleState)
    }

    /** A transfer stops when its job is gone, so never claim it is still running. */
    private fun visibleState(item: DownloadItem): DownloadItem =
        if (item.status in TRANSFER_STATUSES && active[item.infoHash]?.isActive != true)
            item.copy(status = DownloadStatus.PAUSED, downloadSpeedBytesPerSec = 0, uploadSpeedBytesPerSec = 0)
        else item

    override suspend fun listFiles(infoHash: String): Result<List<TorrentFile>> = untracked {
        val (saved, key) = lock.withLock { loadRecordsLocked(); (records[infoHash] ?: error("Download not found")) to key() }
        saved.files?.let { return@untracked it }
        val torrent = api.torrent(key, saved.torrentId) ?: throw TorBoxException("TorBox no longer has this download.")
        if (torrent.files.isEmpty()) throw TorBoxException("TorBox is still preparing this book. Try again shortly.")
        lock.withLock {
            val current = records[infoHash] ?: return@withLock describe(torrent, saved.selected, saved.selectedIndices)
            val descriptor = describe(torrent, current.selected, current.selectedIndices)
            persist(current.copy(files = descriptor, selected = descriptor.filter { it.isSelectedForDownload }
                .map { torrent.files[it.index].id }.takeIf { ids -> ids.isNotEmpty() } ?: current.selected))
            descriptor
        }
    }

    override suspend fun setFilePriorities(infoHash: String, filePriorities: Map<Int, Boolean>): Result<Unit> = untracked {
        val (saved, key) = lock.withLock { loadRecordsLocked(); (records[infoHash] ?: error("Download not found")) to key() }
        val torrent = api.torrent(key, saved.torrentId) ?: throw TorBoxException("TorBox no longer has this download.")
        if (torrent.files.size <= (filePriorities.keys.maxOrNull() ?: -1)) {
            throw TorBoxException("TorBox is still preparing this book. Try again shortly.")
        }
        lock.withLock {
            val current = records[infoHash] ?: error("Download not found")
            val known = current.files?.takeIf { it.size == torrent.files.size } ?: describe(torrent, current.selected)
            val updated = FileSelectionPolicy.apply(known, filePriorities)
            val chosen = updated.filter { it.isSelectedForDownload }.map { torrent.files[it.index].id }
            val queued = current.copy(
                selected = chosen.sorted(),
                files = updated,
                item = current.item.copy(status = DownloadStatus.QUEUED, downloadSpeedBytesPerSec = 0),
            )
            persist(queued)
            // Restart so a newly enabled track is fetched now rather than on the next resume.
            if (active[infoHash]?.isActive == true) {
                active.remove(infoHash)?.cancel()
                startTransferLocked(queued)
            }
        }
    }

    override suspend fun updateNetworkSettings(wifiOnly: Boolean, maxDownloadSpeedBytes: Long, maxUploadSpeedBytes: Long): Unit = withContext(io) {
        require(maxDownloadSpeedBytes >= 0 && maxUploadSpeedBytes >= 0)
        lock.withLock {
            this@TorBoxDownloadManager.wifiOnly = wifiOnly
            networkSettings.setWifiOnly(wifiOnly)
        }
    }

    /** Starts a transfer unless one is already running. Must be called with [lock] held. */
    private suspend fun startTransferLocked(saved: SavedTorBox) {
        val hash = saved.item.infoHash
        if (active[hash]?.isActive == true || records[hash]?.verifiedFiles != null) return
        // Register the job before the first state is saved: the queue flow must never observe a
        // starting download with no job behind it, or the service would decide it is idle.
        val job = scope.launch(start = CoroutineStart.LAZY) { transfer(hash) }
        active[hash] = job
        if (records[hash] == null) persist(saved)
        job.start()    }

    private suspend fun transfer(hash: String) {
        try {
            val saved = lock.withLock { records[hash] } ?: return
            val key = key()
            lock.withLock {
                records[hash]?.let { persist(it.copy(item = it.item.copy(status = DownloadStatus.QUEUED, errorMessage = null))) }
            }
            val torrent = awaitReady(key, saved.torrentId, hash)
            downloadFiles(key, torrent, hash)
            publish(hash)
        } catch (e: CancellationException) {
            throw e
        } catch (e: PausedTransfer) {
            // State is already saved as waiting for Wi-Fi; the watcher restarts this later.
        } catch (e: Exception) {
            withContext(NonCancellable) { lock.withLock { fail(hash, e) } }
        } finally {
            // Remove only this job: a restart may already have installed a newer one.
            val job = currentCoroutineContext()[Job]
            withContext(NonCancellable) { if (job != null) active.remove(hash, job) }
        }
    }

    /** Polls TorBox until its server-side fetch is finished. */
    private suspend fun awaitReady(key: String, torrentId: Long, hash: String): TorBoxTorrent {
        while (true) {
            currentCoroutineContext().ensureActive()
            requireUnmetered(hash)
            val torrent = api.torrent(key, torrentId) ?: throw TorBoxException("TorBox no longer has this download.")
            lock.withLock {
                val current = records[hash] ?: return torrent
                persist(current.copy(item = current.item.copy(
                    status = if (torrent.ready) DownloadStatus.DOWNLOADING else DownloadStatus.PREPARING,
                    progress = torrent.progress, totalBytes = torrent.sizeBytes,
                    seeders = torrent.seeds, peers = torrent.peers, etaSeconds = torrent.eta, errorMessage = null,
                )))
            }
            if (torrent.ready) return torrent
            delay(5_000)
        }
    }

    private suspend fun downloadFiles(key: String, torrent: TorBoxTorrent, hash: String) {
        val (chosen, total) = lock.withLock {
            val saved = records[hash] ?: return
            val ids = selectionLocked(torrent, saved)
            val files = torrent.files.filter { it.id in ids }
            check(files.isNotEmpty()) { "No audio files selected" }
            persist(saved.copy(
                selected = ids.sorted(),
                item = saved.item.copy(
                    status = DownloadStatus.DOWNLOADING, totalBytes = files.sumOf { it.sizeBytes },
                    seeders = torrent.seeds, peers = torrent.peers,
                ),
            ))
            files to files.sumOf { it.sizeBytes }.coerceAtLeast(1)
        }
        var done = 0L
        val staged = mutableListOf<String>()
        for (file in chosen) {
            currentCoroutineContext().ensureActive()
            requireUnmetered(hash)
            val torrentId = lock.withLock { records[hash]?.torrentId } ?: return
            val target = stagedFile(hash, file)
            val written = download(key, torrentId, file, target.target) { delta ->
                done += delta
                lock.withLock {
                    records[hash]?.let {
                        persist(it.copy(item = it.item.copy(
                            progress = (done.toDouble() / total).toFloat().coerceIn(0f, 1f),
                            bytesDownloaded = done, totalBytes = total, etaSeconds = -1,
                        )))
                    }
                }
            }
            check(file.sizeBytes <= 0 || written == file.sizeBytes) { "TorBox file size did not match its listing" }
            staged += target.relative
        }
        lock.withLock {
            val current = records[hash] ?: return
            val root = File(current.item.destinationPath)
            // Reuse the shared folder layout so the result is identical to a torrent download,
            // including stripping the torrent's own top-level folder.
            val files = BookFolders.files(root, staged, torrent.name.takeIf { it.isNotBlank() })
            files.forEach { require(isStaged(current, it.source)) { "TorBox did not deliver a selected track" } }
            persist(current.copy(
                item = current.item.copy(
                    status = DownloadStatus.PUBLISHING, progress = 1f, bytesDownloaded = total,
                    downloadSpeedBytesPerSec = 0, uploadSpeedBytesPerSec = 0,
                ),
                verifiedFiles = files,
            ))
        }
    }

    private fun isStaged(saved: SavedTorBox, source: String): Boolean = runCatching {
        val root = File(saved.item.destinationPath).canonicalFile
        val file = File(source).canonicalFile
        file.isFile && file.toPath().startsWith(root.toPath())
    }.getOrDefault(false)

    /** Defaults to every audio track, then persists TorBox file IDs so selection is stable. */
    private suspend fun selectionLocked(torrent: TorBoxTorrent, saved: SavedTorBox): Set<Long> {
        saved.selected?.takeIf { it.isNotEmpty() }?.let { ids ->
            // Drop IDs that no longer exist in the account before trusting the saved selection.
            val valid = ids.filter { id -> torrent.files.any { it.id == id } }.toSet()
            if (valid.isNotEmpty()) return valid
        }
        val indices = saved.files?.filter { it.isSelectedForDownload }?.map { it.index }?.takeIf { it.isNotEmpty() }
            ?: saved.selectedIndices?.takeIf { it.isNotEmpty() }
        val audio = TorrentFiles.selected(torrent.files.map { it.name }, indices)
        return audio.map { torrent.files[it].id }.toSet()
    }

    /** Stages a file at its torrent-relative path so the shared folder layout matches torrents. */
    private fun stagedFile(hash: String, file: TorBoxFile): StagedFile {
        val directory = staging.directory(DownloadEngine.TORBOX, hash)
        val parts = file.name.replace('\\', '/').split('/').filter { it.isNotBlank() && it != "." && it != ".." }
        require(parts.isNotEmpty()) { "Unsafe torrent file name" }
        val relative = parts.joinToString("/")
        val target = File(directory, parts.joinToString(File.separator)).canonicalFile
        require(target.toPath().startsWith(directory.canonicalFile.toPath())) { "Torrent path escapes download directory" }
        target.parentFile?.let { check(it.isDirectory || it.mkdirs()) { "Cannot create download folder" } }
        return StagedFile(target, relative)
    }

    private class StagedFile(val target: File, val relative: String)

    /** Streams one file with HTTP Range resume; only whole bytes on disk count as progress. */
    private suspend fun download(
        key: String,
        torrentId: Long,
        file: TorBoxFile,
        target: File,
        onProgress: suspend (Long) -> Unit,
    ): Long {
        val existing = if (target.isFile) target.length() else 0L
        if (file.sizeBytes > 0 && existing == file.sizeBytes) return existing
        val start = if (file.sizeBytes > 0 && existing < file.sizeBytes) existing else 0L
        // Links expire after a few hours, so always ask for a fresh one.
        val link = api.downloadLink(key, torrentId, file.id)
        val request = Request.Builder().url(link).apply { if (start > 0) header("Range", "bytes=$start-") }.build()
        val response = api.transfers.newCall(request).await()
        response.use {
            if (it.code == 416) return target.length()
            if (!it.isSuccessful) {
                throw TorBoxException(
                    if (it.code == 401 || it.code == 403) "The TorBox download link expired. Resume to try again."
                    else "TorBox could not send this file (HTTP ${it.code}).",
                    it.code,
                )
            }
            val body = it.body ?: throw TorBoxException("TorBox sent an empty file.")
            val append = it.code == 206
            RandomAccessFile(target, "rw").use { output ->
                output.seek(if (append) start else 0)
                body.byteStream().use { input ->
                    val buffer = ByteArray(128 * 1024)
                    var pending = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        pending += count
                        if (pending >= 1_000_000) {
                            onProgress(pending)
                            pending = 0
                        }
                    }
                    if (pending > 0) onProgress(pending)
                    output.fd.sync()
                }
            }
        }
        return target.length()
    }

    private suspend fun requireUnmetered(hash: String) {
        if (!wifiOnly || networkStatus.isUnmetered()) return
        lock.withLock {
            records[hash]?.let {
                persist(it.copy(item = it.item.copy(
                    status = DownloadStatus.WAITING_FOR_WIFI, downloadSpeedBytesPerSec = 0, uploadSpeedBytesPerSec = 0,
                )))
            }
        }
        throw PausedTransfer()
    }

    private suspend fun publish(hash: String) {
        startPublication(lock.withLock { records[hash] } ?: return)
    }

    private suspend fun startPublication(saved: SavedTorBox) {
        val hash = saved.item.infoHash
        val verified = saved.verifiedFiles ?: return
        // A publication already running for this book owns the outcome; never start a second one,
        // because the publisher rejects an already-finished book and that would look like a failure.
        if (publications[hash]?.isActive == true) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val publicationJob = currentCoroutineContext()[Job]
            try {
                val uri = publisher.publish(
                    hash, checkNotNull(saved.item.destinationTreeUri), checkNotNull(saved.item.author), saved.item.title,
                    verified,
                ) { progress ->
                    lock.withLock {
                        currentCoroutineContext().ensureActive()
                        records[hash]?.let { persist(it.copy(item = it.item.copy(publicationProgress = progress))) }
                    }
                }
                lock.withLock {
                    currentCoroutineContext().ensureActive()
                    records[hash]?.let {
                        dao.recordHistory(DownloadHistoryEntity(hash, it.item.audiobookId, it.item.title,
                            checkNotNull(it.item.author), System.currentTimeMillis()))
                        persist(it.copy(item = it.item.copy(
                            status = DownloadStatus.COMPLETED, publishedFolderUri = uri, publicationProgress = 1f,
                            progress = 1f, downloadSpeedBytesPerSec = 0, uploadSpeedBytesPerSec = 0,
                            completedTimestamp = System.currentTimeMillis(), errorMessage = null,
                        )))
                        runCatching { cleanStaging(it) }.onFailure { error -> Timber.w(error, "Staging cleanup deferred") }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Cannot publish shared audiobook")
                lock.withLock {
                    records[hash]?.let {
                        runCatching {
                            persist(it.copy(item = it.item.copy(
                                status = DownloadStatus.PUBLICATION_FAILED, errorMessage = e.message,
                                downloadSpeedBytesPerSec = 0, uploadSpeedBytesPerSec = 0,
                            )))
                        }.onFailure { failure -> Timber.e(failure, "Cannot persist publication error") }
                    }
                }
            } finally {
                withContext(NonCancellable) { lock.withLock { if (publications[hash] == publicationJob) publications.remove(hash) } }
            }
        }
        publications[hash] = job
        job.start()
    }

    private fun cleanStaging(saved: SavedTorBox) {
        val root = staging.root(DownloadEngine.TORBOX).canonicalFile
        val directory = File(saved.item.destinationPath).canonicalFile
        require(directory.toPath().startsWith(root.toPath())) { "Invalid staging location" }
        if (directory != root && directory.parentFile == root) {
            check(directory.deleteRecursively() || !directory.exists()) { "Cannot remove staging files" }
        } else {
            saved.verifiedFiles.orEmpty().forEach { entry ->
                val file = File(entry.source).canonicalFile
                require(file.toPath().startsWith(root.toPath()))
                check(!file.exists() || file.delete()) { "Cannot remove staged audio" }
            }
        }
    }

    private fun stagingDirectory(saved: SavedTorBox): File? = runCatching {
        File(saved.item.destinationPath).canonicalFile
    }.getOrNull()?.takeIf { it.toPath().startsWith(staging.root(DownloadEngine.TORBOX).canonicalFile.toPath()) }

    private suspend fun key(): String = keys.key().takeIf { it.isNotBlank() }
        ?: throw TorBoxException("Add your TorBox API key in Settings, then try again.")

    private suspend fun loadRecordsLocked() {
        if (loaded) return
        stateDir.mkdirs()
        stateDir.listFiles { file -> file.extension == "json" }.orEmpty().forEach { file ->
            try {
                val saved = json.decodeFromString<SavedTorBox>(AtomicFile(file).readFully().decodeToString())
                val item = saved.item.let {
                    if (it.status in setOf(DownloadStatus.COMPLETED, DownloadStatus.PUBLICATION_FAILED)) it
                    else it.copy(
                        status = if (it.status == DownloadStatus.PUBLISHING) DownloadStatus.PUBLICATION_FAILED else DownloadStatus.PAUSED,
                        downloadSpeedBytesPerSec = 0, uploadSpeedBytesPerSec = 0,
                    )
                }
                records[item.infoHash] = saved.copy(item = item)
                persist(saved.copy(item = item))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Cannot restore TorBox download state")
            }
        }
        loaded = true
    }

    private suspend fun persist(saved: SavedTorBox) {
        val item = saved.item
        records[item.infoHash] = saved
        runtimeItems.update { it + (item.infoHash to item) }
        stateDir.mkdirs()
        atomicWrite(File(stateDir, "${item.infoHash}.json"), json.encodeToString(saved).encodeToByteArray())
        dao.upsertDownload(DownloadEntity(
            item.id, item.audiobookId, item.title, item.infoHash, item.destinationPath, item.status.name,
            item.progress, item.bytesDownloaded, item.totalBytes, item.downloadSpeedBytesPerSec,
            item.uploadSpeedBytesPerSec, item.seeders, item.peers, item.etaSeconds, item.errorMessage,
            item.addedTimestamp, item.completedTimestamp, item.author, item.destinationTreeUri,
            item.publishedFolderUri, item.publicationProgress, item.engine.name,
        ))
    }

    private suspend fun fail(hash: String, error: Exception) {
        records[hash]?.let { saved ->
            runCatching {
                persist(saved.copy(item = saved.item.copy(
                    status = DownloadStatus.ERROR, errorMessage = error.message,
                    downloadSpeedBytesPerSec = 0, uploadSpeedBytesPerSec = 0,
                )))
            }.onFailure { Timber.e(it, "Cannot persist TorBox error") }
        }
        Timber.e(error, "TorBox download failed")
    }

    private fun atomicWrite(file: File, bytes: ByteArray) {
        val atomic = AtomicFile(file)
        val stream = atomic.startWrite()
        try { stream.write(bytes); atomic.finishWrite(stream) }
        catch (e: Exception) { atomic.failWrite(stream); throw e }
    }

    private suspend fun <T> operation(block: suspend () -> T): Result<T> = withContext(io) {
        try { Result.success(lock.withLock { block() }) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { Timber.e(e, "TorBox operation failed"); Result.failure(e) }
    }

    /** Like [operation] but lets the block take the lock in short sections around network calls. */
    private suspend fun <T> untracked(block: suspend () -> T): Result<T> = withContext(io) {
        try { Result.success(block()) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { Timber.e(e, "TorBox operation failed"); Result.failure(e) }
    }

    private fun describe(torrent: TorBoxTorrent, selectedIds: List<Long>?, selectedIndices: List<Int>? = null): List<TorrentFile> =
        torrent.files.mapIndexed { index, file ->
            val selected = when {
                selectedIds != null -> selectedIds.contains(file.id)
                selectedIndices != null -> index in selectedIndices
                else -> TorrentFiles.isAudio(file.name)
            }
            TorrentFile(index, file.name, file.sizeBytes, TorrentFiles.isAudio(file.name), selected)
        }

    private companion object {
        val TRANSFER_STATUSES = setOf(DownloadStatus.QUEUED, DownloadStatus.PREPARING, DownloadStatus.DOWNLOADING, DownloadStatus.CHECKING)

        fun magnetHash(magnet: String): String? =
            Regex("(?i)xt=urn:btih:([a-z0-9]{32,40})").find(magnet)?.groupValues?.get(1)?.lowercase()

        fun Int?.orZero(): Int = this ?: 0
    }
}
