package com.sza.fastmediasorter.wear.di

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.google.gson.Gson
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeTunnelClient
import com.sza.fastmediasorter.wear.data.exchange.WearResourcePinStore
import com.sza.fastmediasorter.wear.data.network.StreamNetworkHoldManager
import com.sza.fastmediasorter.wear.data.network.WearEndpointResolver
import com.sza.fastmediasorter.wear.data.network.WearNetworkChannelMonitorImpl
import com.sza.fastmediasorter.wear.data.network.ftp.FtpConnectionTest
import com.sza.fastmediasorter.wear.data.network.ftp.FtpDataSource
import com.sza.fastmediasorter.wear.data.network.itunes.ITunesApiService
import com.sza.fastmediasorter.wear.data.network.sftp.SftpConnectionTest
import com.sza.fastmediasorter.wear.data.network.sftp.SftpDataSource
import com.sza.fastmediasorter.wear.data.network.smb.SmbDataSource
import com.sza.fastmediasorter.wear.data.preferences.NetworkSourceRepositoryImpl
import com.sza.fastmediasorter.wear.data.preferences.WearNowPlayingRepositoryImpl
import com.sza.fastmediasorter.wear.data.repository.AlbumArtRepositoryImpl
import com.sza.fastmediasorter.wear.data.repository.WearCastRepositoryImpl
import com.sza.fastmediasorter.wear.data.repository.WearFavoritesRepositoryImpl
import com.sza.fastmediasorter.wear.data.repository.WearFileReceiverRepositoryImpl
import com.sza.fastmediasorter.wear.data.repository.WearFileSenderRepositoryImpl
import com.sza.fastmediasorter.wear.data.repository.WearLocalFolderRepositoryImpl
import com.sza.fastmediasorter.wear.data.repository.WearMediaRepositoryImpl
import com.sza.fastmediasorter.wear.data.repository.WearOpenOnPhoneRepositoryImpl
import com.sza.fastmediasorter.wear.data.repository.WearOpenUrlOnPhoneRepositoryImpl
import com.sza.fastmediasorter.wear.data.wear.AndroidWearEnvironmentDataSource
import com.sza.fastmediasorter.wear.data.wear.AndroidWearHardwareDataSource
import com.sza.fastmediasorter.wear.data.wear.AndroidWearHealthDataSource
import com.sza.fastmediasorter.wear.data.wear.AndroidWearPressureSampler
import com.sza.fastmediasorter.wear.data.wear.AndroidWearSystemInfoDataSource
import com.sza.fastmediasorter.wear.domain.game.GameBoardGenerator
import com.sza.fastmediasorter.wear.domain.repository.AlbumArtRepository
import com.sza.fastmediasorter.wear.domain.repository.NetworkSourceRepository
import com.sza.fastmediasorter.wear.domain.repository.StreamNetworkHold
import com.sza.fastmediasorter.wear.domain.repository.WearCastRepository
import com.sza.fastmediasorter.wear.domain.repository.WearEnvironmentDataSource
import com.sza.fastmediasorter.wear.domain.repository.WearFavoritesRepository
import com.sza.fastmediasorter.wear.domain.repository.WearFileReceiverRepository
import com.sza.fastmediasorter.wear.domain.repository.WearFileSenderRepository
import com.sza.fastmediasorter.wear.domain.repository.WearHardwareDataSource
import com.sza.fastmediasorter.wear.domain.repository.WearHealthDataSource
import com.sza.fastmediasorter.wear.domain.repository.WearLocalFolderRepository
import com.sza.fastmediasorter.wear.domain.repository.WearMediaRepository
import com.sza.fastmediasorter.wear.domain.repository.WearNetworkChannelMonitor
import com.sza.fastmediasorter.wear.domain.repository.WearNowPlayingRepository
import com.sza.fastmediasorter.wear.domain.repository.WearOpenOnPhoneRepository
import com.sza.fastmediasorter.wear.domain.repository.WearOpenUrlOnPhoneRepository
import com.sza.fastmediasorter.wear.domain.repository.WearPreferencesRepository
import com.sza.fastmediasorter.wear.domain.repository.WearPressureSampler
import com.sza.fastmediasorter.wear.domain.repository.WearSystemInfoDataSource
import dagger.Lazy
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import javax.inject.Qualifier
import javax.inject.Singleton

/** Applied to connect, read and write alike: one number, because a watch waits for all three the same. */
private const val HTTP_TIMEOUT_SECONDS = 10L

/**
 * Qualifier for EncryptedSharedPreferences.
 */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class EncryptedPrefs

/**
 * Hilt DI module for Wear OS app.
 * Provides repositories, ExoPlayer, and system services.
 */
@Module
@InstallIn(SingletonComponent::class)
object WearAppModule {

    @Provides
    @Singleton
    fun provideContentResolver(
        @ApplicationContext context: Context
    ): android.content.ContentResolver {
        return context.contentResolver
    }

    /**
     * S0725: NOT @Singleton. Audio and video player VMs each own a private ExoPlayer so each can
     * release() it in onCleared without killing the other's instance. A process-lived singleton was
     * never released (native HandlerThread / AudioTrack / codecs leaked for the whole process) and was
     * shared between two owners that could not safely release it. Per-VM ownership matches the per-screen
     * player lifecycle (audio and video are separate screens with no cross-screen playback continuity).
     *
     * S2166: a third owner exists now - `WearPlaybackService` builds its own player for background
     * playback. That does not reopen the design S0725 rejected, and the distinction is the whole of
     * ADR-2: the rejected player was one instance shared between two owners, neither of which could
     * safely release it, while the service's player has a single owner that releases it in
     * `onDestroy`. Long-lived is not the same as shared.
     */
    @Provides
    fun provideExoPlayer(
        @ApplicationContext context: Context
    ): androidx.media3.exoplayer.ExoPlayer {
        // S0896: requests audio focus like every app_v2 player host (see e.g.
        // ui/player/helpers/PlayerSetupHelper.kt); without setAudioAttributes(..) it never did.
        val audioAttributes = androidx.media3.common.AudioAttributes.Builder()
            .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MUSIC)
            .setUsage(androidx.media3.common.C.USAGE_MEDIA)
            .build()
        val handleAudioFocus = true
        val renderersFactory = androidx.media3.exoplayer.DefaultRenderersFactory(context)
            .setEnableDecoderFallback(true)
        val mediaSourceFactory = com.sza.fastmediasorter.wear.data.network.WearStreamDataSourceFactoryProvider
            .createMediaSourceFactory(context)
        return androidx.media3.exoplayer.ExoPlayer.Builder(context, renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .setAudioAttributes(audioAttributes, handleAudioFocus)
            .setHandleAudioBecomingNoisy(true)
            .setStuckBufferingDetectionTimeoutMs(
                com.sza.fastmediasorter.wear.domain.playback.WEAR_PLAYER_STUCK_BUFFERING_TIMEOUT_MS
            )
            .build()
    }

    @Provides
    @Singleton
    fun provideWearMediaRepository(
        contentResolver: android.content.ContentResolver,
        preferencesRepository: WearPreferencesRepository
    ): WearMediaRepository {
        return WearMediaRepositoryImpl(contentResolver, preferencesRepository)
    }

    @Provides
    @Singleton
    fun provideWearLocalFolderRepository(
        @ApplicationContext context: Context,
        contentResolver: android.content.ContentResolver
    ): WearLocalFolderRepository {
        return WearLocalFolderRepositoryImpl(context, contentResolver)
    }

    @Provides
    @Singleton
    fun provideWearNowPlayingRepository(
        @ApplicationContext context: Context
    ): WearNowPlayingRepository {
        return WearNowPlayingRepositoryImpl(context)
    }

    // S1710: GameBoardGenerator takes a defaulted attempt budget that Dagger cannot bind, so it
    // is constructed here rather than injected. Stateless, hence shared.
    @Provides
    @Singleton
    fun provideGameBoardGenerator(): GameBoardGenerator = GameBoardGenerator()

    @Provides
    @Singleton
    fun provideGson(): Gson = Gson()

    @Provides
    @Singleton
    fun provideRetrofit(gson: Gson): Retrofit {
        return Retrofit.Builder()
            .baseUrl("https://itunes.apple.com/")
            .addConverterFactory(GsonConverterFactory.create(gson))
            .build()
    }

    @Provides
    @Singleton
    fun provideITunesApiService(retrofit: Retrofit): ITunesApiService {
        return retrofit.create(ITunesApiService::class.java)
    }

    @Provides
    @Singleton
    fun provideAlbumArtRepository(
        iTunesApiService: ITunesApiService
    ): AlbumArtRepository {
        return AlbumArtRepositoryImpl(iTunesApiService)
    }

    @Provides
    @Singleton
    @EncryptedPrefs
    fun provideEncryptedSharedPreferences(
        @ApplicationContext context: Context
    ): SharedPreferences {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        return EncryptedSharedPreferences.create(
            context,
            "network_sources_encrypted",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    @Provides
    @Singleton
    fun provideSmbDataSource(endpointResolver: WearEndpointResolver): SmbDataSource {
        return SmbDataSource(endpointResolver)
    }

    @Provides
    @Singleton
    fun provideFtpConnectionTest(endpointResolver: WearEndpointResolver): FtpConnectionTest =
        FtpConnectionTest(endpointResolver)

    @Provides
    @Singleton
    fun provideSftpConnectionTest(endpointResolver: WearEndpointResolver): SftpConnectionTest =
        SftpConnectionTest(endpointResolver)

    @Provides
    @Singleton
    fun provideFtpDataSource(endpointResolver: WearEndpointResolver): FtpDataSource =
        FtpDataSource(endpointResolver)

    @Provides
    @Singleton
    fun provideSftpDataSource(
        endpointResolver: WearEndpointResolver,
        pinStore: WearResourcePinStore,
        tunnelClient: WearExchangeTunnelClient
    ): SftpDataSource = SftpDataSource(endpointResolver, pinStore, tunnelClient)

    @Provides
    @Singleton
    fun provideNetworkSourceRepository(
        @EncryptedPrefs encryptedPrefs: SharedPreferences,
        // S3368: handed on as Lazy - the impl's only readers of the three protocol stacks sit behind
        // a connection test, so constructing this singleton must not build them into every start.
        endpointResolver: Lazy<WearEndpointResolver>,
        ftpConnectionTest: Lazy<FtpConnectionTest>,
        sftpConnectionTest: Lazy<SftpConnectionTest>
    ): NetworkSourceRepository {
        return NetworkSourceRepositoryImpl(
            encryptedPrefs = encryptedPrefs,
            // S3830: a fresh instance per connection test, never the shared SMB singleton.
            newSmbProbe = { SmbDataSource(endpointResolver.get()) },
            ftpConnectionTest = ftpConnectionTest,
            sftpConnectionTest = sftpConnectionTest
        )
    }

    @Provides
    @Singleton
    fun provideWearFavoritesRepository(impl: WearFavoritesRepositoryImpl): WearFavoritesRepository = impl

    @Provides
    @Singleton
    fun provideWearFileReceiverRepository(
        impl: WearFileReceiverRepositoryImpl
    ): WearFileReceiverRepository = impl

    @Provides
    @Singleton
    fun provideWearFileSenderRepository(
        impl: WearFileSenderRepositoryImpl
    ): WearFileSenderRepository = impl

    @Provides
    @Singleton
    fun provideWearCastRepository(
        impl: WearCastRepositoryImpl
    ): WearCastRepository = impl

    @Provides
    @Singleton
    fun provideWearOpenOnPhoneRepository(
        impl: WearOpenOnPhoneRepositoryImpl
    ): WearOpenOnPhoneRepository = impl

    @Provides
    @Singleton
    fun provideWearOpenUrlOnPhoneRepository(
        impl: WearOpenUrlOnPhoneRepositoryImpl
    ): WearOpenUrlOnPhoneRepository = impl

    @Provides
    @Singleton
    fun provideWearSystemInfoDataSource(
        impl: AndroidWearSystemInfoDataSource
    ): WearSystemInfoDataSource = impl

    @Provides
    @Singleton
    fun provideWearHealthDataSource(
        impl: AndroidWearHealthDataSource
    ): WearHealthDataSource = impl

    @Provides
    @Singleton
    fun provideWearHardwareDataSource(
        impl: AndroidWearHardwareDataSource
    ): WearHardwareDataSource = impl

    @Provides
    @Singleton
    fun provideWearEnvironmentDataSource(
        impl: AndroidWearEnvironmentDataSource
    ): WearEnvironmentDataSource = impl

    @Provides
    @Singleton
    fun provideWearPressureSampler(
        impl: AndroidWearPressureSampler
    ): WearPressureSampler = impl

    // S2142: the capability policy reads this to decide whether a MediaStore row may be written at
    // all, so it has to answer on every device - including the 28-29 band, where the answer is "no".
    @Provides
    @Singleton
    fun provideWearMediaStoreConsent(
        impl: com.sza.fastmediasorter.wear.data.files.WearMediaStoreConsentImpl
    ): com.sza.fastmediasorter.wear.domain.files.WearMediaStoreConsent = impl

    @Provides
    @Singleton
    fun provideOkHttpClient(): okhttp3.OkHttpClient {
        return okhttp3.OkHttpClient.Builder()
            .connectTimeout(HTTP_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(HTTP_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
            .writeTimeout(HTTP_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    @Provides
    @Singleton
    fun provideWearStreamChannelRepository(
        impl: com.sza.fastmediasorter.wear.data.repository.WearStreamChannelRepositoryImpl
    ): com.sza.fastmediasorter.wear.domain.repository.WearStreamChannelRepository = impl

    @Provides
    @Singleton
    fun provideWearStreamCollectionRepository(
        impl: com.sza.fastmediasorter.wear.data.repository.WearStreamCollectionRepositoryImpl
    ): com.sza.fastmediasorter.wear.domain.repository.WearStreamCollectionRepository = impl

    @Provides
    @Singleton
    fun provideWearNetworkChannelMonitor(
        impl: WearNetworkChannelMonitorImpl
    ): WearNetworkChannelMonitor = impl

    @Provides
    @Singleton
    fun provideStreamNetworkHold(impl: StreamNetworkHoldManager): StreamNetworkHold = impl

    // S2146: the play counter behind the list's default order. Singleton because it owns the scope
    // its fire-and-forget write runs on - a per-injection instance would leak one scope per caller.
    @Provides
    @Singleton
    fun provideWearStreamUsageRepository(
        impl: com.sza.fastmediasorter.wear.data.repository.WearStreamUsageRepositoryImpl
    ): com.sza.fastmediasorter.wear.domain.repository.WearStreamUsageRepository = impl

    @Provides
    @Singleton
    fun provideWearListPositionStore(): com.sza.ui.wear.WearListPositionStore =
        com.sza.ui.wear.WearListPositionStore()
}
