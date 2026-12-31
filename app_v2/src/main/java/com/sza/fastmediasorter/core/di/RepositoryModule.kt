package com.sza.fastmediasorter.core.di

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.sza.fastmediasorter.core.serialization.InstantTypeAdapter
import com.sza.fastmediasorter.data.detector.RealDeviceProfileDetector
import com.sza.fastmediasorter.data.filler.FillerSessionJournal
import com.sza.fastmediasorter.data.filler.LocalFillerStorage
import com.sza.fastmediasorter.data.game.GameStateRepositoryImpl
import com.sza.fastmediasorter.data.local.ContentMediaAddressResolver
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeE2eKeyStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeTokenStore
import com.sza.fastmediasorter.data.remote.exchange.ExchangePinRecorder
import com.sza.fastmediasorter.data.remote.exchange.ExchangeResourcePeerStore
import com.sza.fastmediasorter.data.remote.exchange.ExchangeResourcePinStore
import com.sza.fastmediasorter.data.remote.exchange.PreferencesExchangeResourcePeerStore
import com.sza.fastmediasorter.data.remote.sftp.anywhere.DefaultExchangeTunnelRouter
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeConnector
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeTunnelRouter
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpExchangeProducerProvider
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpExchangeProducerSource
import com.sza.fastmediasorter.data.remote.sftp.anywhere.TlsExchangeConnector
import com.sza.fastmediasorter.data.repository.AutoSortRuleRepositoryImpl
import com.sza.fastmediasorter.data.repository.DischargeRateBatteryRuntimeEstimator
import com.sza.fastmediasorter.data.repository.FavoritesRepositoryImpl
import com.sza.fastmediasorter.data.repository.NetworkCredentialsRepositoryImpl
import com.sza.fastmediasorter.data.repository.PlatformDeviceMemorySource
import com.sza.fastmediasorter.data.repository.PlatformStorageVolumeSource
import com.sza.fastmediasorter.data.repository.PlaybackPositionRepositoryImpl
import com.sza.fastmediasorter.data.repository.RawSettingsRepositoryImpl
import com.sza.fastmediasorter.data.repository.RealDeviceProfileRepository
import com.sza.fastmediasorter.data.repository.ResourceRepositoryImpl
import com.sza.fastmediasorter.data.repository.ResumeStateRepositoryImpl
import com.sza.fastmediasorter.data.repository.ScheduledOperationRepositoryImpl
import com.sza.fastmediasorter.data.repository.SettingsRepositoryImpl
import com.sza.fastmediasorter.data.repository.StatisticsRepositoryImpl
import com.sza.fastmediasorter.data.repository.StorageVolumeRepositoryImpl
import com.sza.fastmediasorter.data.repository.StorageVolumeSource
import com.sza.fastmediasorter.data.repository.StreamingCacheRepositoryImpl
import com.sza.fastmediasorter.data.repository.ThumbnailCacheRepositoryImpl
import com.sza.fastmediasorter.data.repository.search.UnifiedSearchStore
import com.sza.fastmediasorter.data.repository.settings.DataStoreBroadcastPendingStore
import com.sza.fastmediasorter.data.repository.settings.DeviceExchangeAccountStore
import com.sza.fastmediasorter.data.repository.settings.KeystoreBroadcastLinkPasswordStore
import com.sza.fastmediasorter.data.repository.settings.KeystoreBroadcastPasswordStore
import com.sza.fastmediasorter.data.repository.settings.KeystoreDeviceExchangeCircleStore
import com.sza.fastmediasorter.data.repository.settings.KeystoreDeviceExchangeE2eKeyStore
import com.sza.fastmediasorter.data.repository.settings.KeystoreDeviceExchangeTokenStore
import com.sza.fastmediasorter.data.repository.settings.KeystoreExchangeResourcePinStore
import com.sza.fastmediasorter.data.repository.settings.KeystorePreparedBroadcastLinkStore
import com.sza.fastmediasorter.data.repository.settings.MainListSessionStore
import com.sza.fastmediasorter.data.repository.streams.RealStreamFrameIngestor
import com.sza.fastmediasorter.data.repository.wear.SharedPreferencesWearDeliveredResourceStore
import com.sza.fastmediasorter.data.repository.wear.SharedPreferencesWearResourceIdAliasStore
import com.sza.fastmediasorter.data.repository.wear.SharedPreferencesWearResourceStampStore
import com.sza.fastmediasorter.data.repository.wear.SharedPreferencesWearResourceTombstoneStore
import com.sza.fastmediasorter.data.repository.wear.SharedPreferencesWearSettingsMirrorStore
import com.sza.fastmediasorter.data.repository.wear.WearDeliveredResourceStore
import com.sza.fastmediasorter.data.repository.wear.WearResourceIdAliasStore
import com.sza.fastmediasorter.data.repository.wear.WearResourceStampStore
import com.sza.fastmediasorter.data.repository.wear.WearResourceTombstoneStore
import com.sza.fastmediasorter.data.repository.wear.WearSettingsMirrorStore
import com.sza.fastmediasorter.data.transfer.AutoSortTransferGatewayImpl
import com.sza.fastmediasorter.domain.detector.DeviceProfileDetector
import com.sza.fastmediasorter.domain.filler.FillerJournal
import com.sza.fastmediasorter.domain.filler.FillerPendingCleanup
import com.sza.fastmediasorter.domain.filler.FillerStorage
import com.sza.fastmediasorter.domain.filler.FillerTargetResolver
import com.sza.fastmediasorter.domain.game.GameStateRepository
import com.sza.fastmediasorter.domain.port.MediaAddressResolver
import com.sza.fastmediasorter.domain.repository.AutoSortRuleRepository
import com.sza.fastmediasorter.domain.repository.AutoSortTransferGateway
import com.sza.fastmediasorter.domain.repository.BatteryRuntimeEstimator
import com.sza.fastmediasorter.domain.repository.BroadcastLinkPasswordStore
import com.sza.fastmediasorter.domain.repository.BroadcastPasswordStore
import com.sza.fastmediasorter.domain.repository.BroadcastPendingStore
import com.sza.fastmediasorter.domain.repository.DeviceMemoryRepository
import com.sza.fastmediasorter.domain.repository.DeviceProfileRepository
import com.sza.fastmediasorter.domain.repository.FavoritesRepository
import com.sza.fastmediasorter.domain.repository.MainListSessionRepository
import com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository
import com.sza.fastmediasorter.domain.repository.PlaybackPositionRepository
import com.sza.fastmediasorter.domain.repository.PreparedBroadcastLinkStore
import com.sza.fastmediasorter.domain.repository.RawSettingsRepository
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.ResumeStateRepository
import com.sza.fastmediasorter.domain.repository.ScheduledOperationRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.repository.StatisticsRepository
import com.sza.fastmediasorter.domain.repository.StorageVolumeRepository
import com.sza.fastmediasorter.domain.repository.StreamingCacheRepository
import com.sza.fastmediasorter.domain.repository.ThumbnailCacheRepository
import com.sza.fastmediasorter.domain.repository.UnifiedSearchRepository
import com.sza.fastmediasorter.domain.streams.StreamFrameIngestor
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.time.Instant
import javax.inject.Singleton

// One binding per repository is the module's whole content; splitting it by count would scatter the graph.
@Suppress("TooManyFunctions")
@Module
@InstallIn(SingletonComponent::class)
abstract class RepositoryModule {

    companion object {
        // S1668: [InstantTypeAdapter] replaces the reflective walk over java.time.Instant's private fields that a
        // bare Gson() falls back to. That walk is refused under JPMS and is a non-SDK interface read on ART, where
        // failing silently costs the persisted boundAt of the primary account binding. The adapter emits the same
        // bytes, so blobs written by earlier builds keep parsing.
        @Provides
        @Singleton
        fun provideGson(): Gson = GsonBuilder()
            .registerTypeAdapter(Instant::class.java, InstantTypeAdapter())
            .create()
    }

    // S2093: the two older consumers inject the implementation directly; the merge use case takes the
    // interface so a test can hand it a plain fake instead of a mocked SharedPreferences.
    @Binds
    @Singleton
    abstract fun bindWearSettingsMirrorStore(
        impl: SharedPreferencesWearSettingsMirrorStore
    ): WearSettingsMirrorStore

    // S2502: the resource edit stamps the watch exchange ranks records by. Lives beside the settings
    // mirror above because it answers the same question for the other half of the exchange.
    @Binds
    @Singleton
    abstract fun bindWearResourceStampStore(
        impl: SharedPreferencesWearResourceStampStore
    ): WearResourceStampStore

    @Binds
    @Singleton
    abstract fun bindWearResourceTombstoneStore(
        impl: SharedPreferencesWearResourceTombstoneStore
    ): WearResourceTombstoneStore

    @Binds
    @Singleton
    abstract fun bindWearResourceIdAliasStore(
        impl: SharedPreferencesWearResourceIdAliasStore
    ): WearResourceIdAliasStore

    // S2909: what the watch was actually given, which is what decides whether a withdrawal has a
    // subject. Bound as an interface so the push leg's test can hand it a plain in-memory fake.
    @Binds
    @Singleton
    abstract fun bindWearDeliveredResourceStore(
        impl: SharedPreferencesWearDeliveredResourceStore
    ): WearDeliveredResourceStore

    // S2199: the resource list's remembered sort and filters. Bound as an interface because the
    // screen must not import the data layer - see the ui-imports-data gate (S2103).
    @Binds
    @Singleton
    abstract fun bindMainListSessionRepository(
        impl: MainListSessionStore
    ): MainListSessionRepository

    @Binds
    @Singleton
    abstract fun bindResourceRepository(
        impl: ResourceRepositoryImpl
    ): ResourceRepository

    @Binds
    @Singleton
    abstract fun bindSettingsRepository(
        impl: SettingsRepositoryImpl
    ): SettingsRepository

    @Binds
    @Singleton
    abstract fun bindRawSettingsRepository(
        impl: RawSettingsRepositoryImpl
    ): RawSettingsRepository

    @Binds
    @Singleton
    abstract fun bindStatisticsRepository(
        impl: StatisticsRepositoryImpl
    ): StatisticsRepository

    @Binds
    @Singleton
    abstract fun bindStorageVolumeSource(
        impl: PlatformStorageVolumeSource
    ): StorageVolumeSource

    @Binds
    @Singleton
    abstract fun bindFillerStorage(impl: LocalFillerStorage): FillerStorage

    @Binds
    @Singleton
    abstract fun bindFillerTargetResolver(impl: LocalFillerStorage): FillerTargetResolver

    @Binds
    @Singleton
    abstract fun bindFillerJournal(impl: FillerSessionJournal): FillerJournal

    @Binds
    @Singleton
    abstract fun bindFillerPendingCleanup(impl: FillerSessionJournal): FillerPendingCleanup

    @Binds
    @Singleton
    abstract fun bindStorageVolumeRepository(
        impl: StorageVolumeRepositoryImpl
    ): StorageVolumeRepository

    @Binds
    @Singleton
    abstract fun bindDeviceMemoryRepository(
        impl: PlatformDeviceMemorySource
    ): DeviceMemoryRepository

    @Binds
    @Singleton
    abstract fun bindBatteryRuntimeEstimator(
        impl: DischargeRateBatteryRuntimeEstimator
    ): BatteryRuntimeEstimator

    @Binds
    @Singleton
    abstract fun bindGameStateRepository(
        impl: GameStateRepositoryImpl
    ): GameStateRepository

    @Binds
    @Singleton
    abstract fun bindNetworkCredentialsRepository(
        impl: NetworkCredentialsRepositoryImpl
    ): NetworkCredentialsRepository

    @Binds
    @Singleton
    abstract fun bindFavoritesRepository(
        impl: FavoritesRepositoryImpl
    ): FavoritesRepository

    // S3161: the existence answer the watch-written favourite prune deletes by.
    @Binds
    @Singleton
    abstract fun bindMediaAddressResolver(
        impl: ContentMediaAddressResolver
    ): MediaAddressResolver

    @Binds
    @Singleton
    abstract fun bindPlaybackPositionRepository(
        impl: PlaybackPositionRepositoryImpl
    ): PlaybackPositionRepository

    @Binds
    @Singleton
    abstract fun bindThumbnailCacheRepository(
        impl: ThumbnailCacheRepositoryImpl
    ): ThumbnailCacheRepository

    @Binds
    @Singleton
    abstract fun bindMediaStoreRepository(
        impl: com.sza.fastmediasorter.data.repository.MediaStoreRepositoryImpl
    ): com.sza.fastmediasorter.domain.repository.MediaStoreRepository

    @Binds
    @Singleton
    abstract fun bindResumeStateRepository(
        impl: ResumeStateRepositoryImpl
    ): ResumeStateRepository

    @Binds
    @Singleton
    abstract fun bindStreamResumeStateRepository(
        impl: com.sza.fastmediasorter.data.repository.StreamResumeStateRepositoryImpl
    ): com.sza.fastmediasorter.domain.repository.StreamResumeStateRepository

    @Binds
    @Singleton
    abstract fun bindScheduledOperationRepository(
        impl: ScheduledOperationRepositoryImpl
    ): ScheduledOperationRepository

    @Binds
    @Singleton
    abstract fun bindScheduledRunJournalRepository(
        impl: com.sza.fastmediasorter.data.repository.ScheduledRunJournalRepositoryImpl
    ): com.sza.fastmediasorter.domain.repository.ScheduledRunJournalRepository

    // WearableDataLayerRepository is bound per-flavor by the seam modules (S0403):
    // src/wearGms/.../di/WearModule (GMS impl) or src/wearStub/.../di/WearModule (no-op).

    @Binds
    @Singleton
    abstract fun bindStreamingCacheRepository(
        impl: StreamingCacheRepositoryImpl
    ): StreamingCacheRepository

    @Binds
    @Singleton
    // Keeps fullscreen and headless capture on one accepted-frame ingest contract.
    abstract fun bindStreamFrameIngestor(
        impl: RealStreamFrameIngestor
    ): StreamFrameIngestor

    @Binds
    @Singleton
    abstract fun bindDeviceProfileRepository(
        impl: RealDeviceProfileRepository
    ): DeviceProfileRepository

    @Binds
    @Singleton
    abstract fun bindDeviceProfileDetector(
        impl: RealDeviceProfileDetector
    ): DeviceProfileDetector

    @Binds
    @Singleton
    abstract fun bindExchangeConnector(impl: TlsExchangeConnector): ExchangeConnector

    @Binds
    @Singleton
    abstract fun bindSftpExchangeProducerSource(impl: SftpExchangeProducerProvider): SftpExchangeProducerSource

    @Binds
    @Singleton
    abstract fun bindDeviceExchangeTokenStore(impl: KeystoreDeviceExchangeTokenStore): DeviceExchangeTokenStore

    @Binds
    @Singleton
    abstract fun bindDeviceExchangeE2eKeyStore(impl: KeystoreDeviceExchangeE2eKeyStore): DeviceExchangeE2eKeyStore

    @Binds
    @Singleton
    abstract fun bindDeviceExchangeCircleStore(impl: KeystoreDeviceExchangeCircleStore): DeviceExchangeCircleStore

    @Binds
    @Singleton
    abstract fun bindExchangeResourcePinStore(impl: KeystoreExchangeResourcePinStore): ExchangeResourcePinStore

    @Binds
    @Singleton
    abstract fun bindExchangeResourcePeerStore(
        impl: PreferencesExchangeResourcePeerStore,
    ): ExchangeResourcePeerStore

    @Binds
    @Singleton
    abstract fun bindBroadcastPasswordStore(impl: KeystoreBroadcastPasswordStore): BroadcastPasswordStore

    @Binds
    @Singleton
    abstract fun bindBroadcastPendingStore(impl: DataStoreBroadcastPendingStore): BroadcastPendingStore

    @Binds
    @Singleton
    abstract fun bindPreparedBroadcastLinkStore(
        impl: KeystorePreparedBroadcastLinkStore,
    ): PreparedBroadcastLinkStore

    @Binds
    @Singleton
    abstract fun bindBroadcastLinkPasswordStore(
        impl: KeystoreBroadcastLinkPasswordStore,
    ): BroadcastLinkPasswordStore

    @Binds
    @Singleton
    abstract fun bindExchangePinRecorder(impl: DeviceExchangeAccountStore): ExchangePinRecorder

    @Binds
    @Singleton
    abstract fun bindExchangeTunnelRouter(impl: DefaultExchangeTunnelRouter): ExchangeTunnelRouter

    @Binds
    @Singleton
    abstract fun bindAutoSortRuleRepository(
        impl: AutoSortRuleRepositoryImpl,
    ): AutoSortRuleRepository

    @Binds
    @Singleton
    abstract fun bindAutoSortTransferGateway(
        impl: AutoSortTransferGatewayImpl,
    ): AutoSortTransferGateway

    @Binds
    @Singleton
    abstract fun bindUnifiedSearchRepository(
        impl: UnifiedSearchStore,
    ): UnifiedSearchRepository
}
