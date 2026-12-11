package com.sza.fastmediasorter.di

import com.sza.fastmediasorter.core.screencapture.RemoteScreenshotPerformer
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds

/**
 * The remote capture seam resolves empty on builds without the capture engine: the screenCapture
 * source set contributes the only performer, and the remote `device screenshot` verb stays
 * unavailable there (REMOTE-CONTROL rule 20) - the same shape as MenuScreenshotLauncherModule.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class RemoteScreenshotPerformerModule {

    @Multibinds
    abstract fun performers(): Set<RemoteScreenshotPerformer>
}
