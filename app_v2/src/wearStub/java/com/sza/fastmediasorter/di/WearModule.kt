package com.sza.fastmediasorter.di

import com.sza.fastmediasorter.broadcast.NoOpWatchCameraSessionAnnouncer
import com.sza.fastmediasorter.broadcast.WatchCameraSessionAnnouncer
import com.sza.fastmediasorter.data.wear.NoOpTouristSpotSyncPublisher
import com.sza.fastmediasorter.data.wear.NoOpTouristTileSyncPublisher
import com.sza.fastmediasorter.data.wear.NoOpWatchBatteryReportRepository
import com.sza.fastmediasorter.data.wear.NoOpWatchFaceInstallRepository
import com.sza.fastmediasorter.data.wear.NoOpWatchHikeInbox
import com.sza.fastmediasorter.data.wear.NoOpWearCircleHandoverGateway
import com.sza.fastmediasorter.data.wear.NoOpWearFileTransferRepository
import com.sza.fastmediasorter.data.wear.NoOpWearWatchMediaScanner
import com.sza.fastmediasorter.data.wear.NoOpWearableDataLayerRepository
import com.sza.fastmediasorter.domain.repository.NoOpPhoneBatteryReportSender
import com.sza.fastmediasorter.domain.repository.PhoneBatteryReportSender
import com.sza.fastmediasorter.domain.repository.TouristSpotSyncPublisher
import com.sza.fastmediasorter.domain.repository.TouristTileSyncPublisher
import com.sza.fastmediasorter.domain.repository.WatchBatteryReportRepository
import com.sza.fastmediasorter.domain.repository.WatchFaceInstallRepository
import com.sza.fastmediasorter.domain.repository.WearCircleHandoverGateway
import com.sza.fastmediasorter.domain.repository.WearFileTransferRepository
import com.sza.fastmediasorter.domain.repository.WearableDataLayerRepository
import com.sza.fastmediasorter.domain.scanner.WearWatchMediaScanner
import com.sza.fastmediasorter.domain.tourist.WatchHikeInbox
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Hilt binding for the `wearStub` source set (S0403) - mounted into every flavor with no Wear
 * companion, FOSS included (see `sourceSets` in `app_v2/build.gradle.kts`). Binds the inert Wear
 * repositories, scanner, camera-session announcer and battery-report sender.
 *
 * legacy is here by product decision, not by identity: its release id matches the watch app, but
 * the companion stays out of the build for old and weak phones.
 *
 * Paired with the same-named module in `src/wearGms/java/` (the GMS impl binding). AGP mounts
 * exactly one of the two per flavor (see `app_v2/build.gradle.kts` `sourceSets`), mirroring
 * `NoOpXrModule`/`XrModule`, so no duplicate-binding conflict is possible.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class WearModule {

    @Binds
    @Singleton
    abstract fun bindWearableDataLayerRepository(
        impl: NoOpWearableDataLayerRepository
    ): WearableDataLayerRepository

    @Binds
    @Singleton
    abstract fun bindWearWatchMediaScanner(
        impl: NoOpWearWatchMediaScanner
    ): WearWatchMediaScanner

    @Binds
    @Singleton
    abstract fun bindWearFileTransferRepository(
        impl: NoOpWearFileTransferRepository
    ): WearFileTransferRepository

    @Binds
    @Singleton
    abstract fun bindWatchCameraSessionAnnouncer(
        impl: NoOpWatchCameraSessionAnnouncer
    ): WatchCameraSessionAnnouncer

    @Binds
    @Singleton
    abstract fun bindPhoneBatteryReportSender(
        impl: NoOpPhoneBatteryReportSender
    ): PhoneBatteryReportSender

    @Binds
    @Singleton
    abstract fun bindWatchFaceInstallRepository(
        impl: NoOpWatchFaceInstallRepository
    ): WatchFaceInstallRepository

    @Binds
    @Singleton
    abstract fun bindWatchBatteryReportRepository(
        impl: NoOpWatchBatteryReportRepository
    ): WatchBatteryReportRepository

    @Binds
    @Singleton
    abstract fun bindTouristSpotSyncPublisher(
        impl: NoOpTouristSpotSyncPublisher
    ): TouristSpotSyncPublisher

    @Binds
    @Singleton
    abstract fun bindWatchHikeInbox(
        impl: NoOpWatchHikeInbox
    ): WatchHikeInbox

    @Binds
    @Singleton
    abstract fun bindTouristTileSyncPublisher(
        impl: NoOpTouristTileSyncPublisher
    ): TouristTileSyncPublisher

    @Binds
    @Singleton
    abstract fun bindWearCircleHandoverGateway(
        impl: NoOpWearCircleHandoverGateway
    ): WearCircleHandoverGateway
}
