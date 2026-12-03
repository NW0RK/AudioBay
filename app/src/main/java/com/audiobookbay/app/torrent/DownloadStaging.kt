package com.audiobookbay.app.torrent

import android.content.Context
import android.os.Environment
import com.audiobookbay.app.domain.model.DownloadEngine
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import java.io.File

/**
 * Private staging owned by this app, split per download engine.
 *
 * Each engine writes into app-specific storage and then publishes verified audio through SAF.
 * Keeping the roots separate means an interrupted TorBox transfer and an interrupted torrent
 * transfer can never delete or overwrite each other's files.
 */
@Singleton
class DownloadStaging @Inject constructor(@ApplicationContext private val context: Context) {

    fun root(engine: DownloadEngine): File =
        File(context.filesDir, if (engine == DownloadEngine.TORBOX) "torbox-staging" else "torrent-staging")

    /** Creates a per-download folder inside this app's staging, refusing paths outside it. */
    fun directory(engine: DownloadEngine, name: String): File {
        val base = root(engine).apply { check(isDirectory || mkdirs()) { "Cannot create download folder" } }
        val target = File(base, name).canonicalFile
        require(target.toPath().startsWith(base.canonicalFile.toPath())) { "Downloads must use app-specific storage" }
        check(target.isDirectory || target.mkdirs()) { "Cannot create download folder" }
        return target
    }

    /** All roots this app may clean, including the legacy external location older builds restored. */
    fun roots(): List<File> = listOfNotNull(
        File(context.filesDir, "torrent-staging").canonicalFile,
        File(context.filesDir, "torbox-staging").canonicalFile,
        context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)?.let { File(it, "torrents").canonicalFile },
    )
}
