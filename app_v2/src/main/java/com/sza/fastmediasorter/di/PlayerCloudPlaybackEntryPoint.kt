package com.sza.fastmediasorter.di

import com.sza.fastmediasorter.domain.usecase.PrepareCloudPlaybackStreamUseCase
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** VideoPlayerManager is constructed by its host, so cloud playback preparation enters the graph at playback time. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface PlayerCloudPlaybackEntryPoint {
    fun prepareCloudPlaybackStreamUseCase(): PrepareCloudPlaybackStreamUseCase
}
