package com.audiobookbay.app.di

import com.audiobookbay.app.domain.repository.TorrentDownloadManager
import com.audiobookbay.app.torrent.DownloadManagerRouter
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Both engines are concrete `@Singleton` classes, so they are injected by type; the interface
 * resolves to the router that routes each download to the engine that owns it.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class EngineModule {

    @Binds
    @Singleton
    abstract fun bindTorrentDownloadManager(
        impl: DownloadManagerRouter,
    ): TorrentDownloadManager
}
