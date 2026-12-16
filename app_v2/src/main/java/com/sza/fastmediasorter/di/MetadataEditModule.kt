package com.sza.fastmediasorter.di

import com.sza.fastmediasorter.data.repository.MediaMetadataRepositoryImpl
import com.sza.fastmediasorter.domain.repository.MediaMetadataRepository
import com.sza.fastmediasorter.domain.usecase.GetSettingsSnapshotUseCase
import com.sza.fastmediasorter.domain.usecase.metadata.ApplyAudioTagsEditUseCase
import com.sza.fastmediasorter.domain.usecase.metadata.ApplyPhotoMetadataEditUseCase
import com.sza.fastmediasorter.domain.usecase.metadata.GetWritableMetadataDestinationsUseCase
import com.sza.fastmediasorter.domain.usecase.metadata.InspectMediaMetadataUseCase
import com.sza.fastmediasorter.ui.share.SendToMenuManager
import dagger.Binds
import dagger.Module
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
internal abstract class MetadataEditModule {

    @Binds
    @Singleton
    abstract fun bindMediaMetadataRepository(
        impl: MediaMetadataRepositoryImpl,
    ): MediaMetadataRepository
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface MetadataEditEntryPoint {
    fun inspectMediaMetadataUseCase(): InspectMediaMetadataUseCase
    fun applyPhotoMetadataEditUseCase(): ApplyPhotoMetadataEditUseCase
    fun applyAudioTagsEditUseCase(): ApplyAudioTagsEditUseCase
    fun getWritableMetadataDestinationsUseCase(): GetWritableMetadataDestinationsUseCase
    fun getSettingsSnapshotUseCase(): GetSettingsSnapshotUseCase
    fun sendToMenuManager(): SendToMenuManager
}
