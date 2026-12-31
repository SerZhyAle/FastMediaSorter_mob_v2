package com.sza.fastmediasorter.wear.di

import android.content.Context
import com.sza.fastmediasorter.wear.BuildConfig
import com.sza.fastmediasorter.wear.data.exchange.EncryptedWearBroadcastPassStore
import com.sza.fastmediasorter.wear.data.exchange.EncryptedWearExchangeE2eStore
import com.sza.fastmediasorter.wear.data.exchange.EncryptedWearExchangeEntryStore
import com.sza.fastmediasorter.wear.data.exchange.EncryptedWearResourcePinStore
import com.sza.fastmediasorter.wear.data.exchange.GmsWearCircleAutoJoinSender
import com.sza.fastmediasorter.wear.data.exchange.KeystoreWearExchangeCircleStore
import com.sza.fastmediasorter.wear.data.exchange.PinnedWearRelayStatusProbe
import com.sza.fastmediasorter.wear.data.exchange.SocketWearLanEndpointProbe
import com.sza.fastmediasorter.wear.data.exchange.TlsWearExchangeConnector
import com.sza.fastmediasorter.wear.data.exchange.WearBroadcastPassStore
import com.sza.fastmediasorter.wear.data.exchange.WearCircleAutoJoinSender
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeCircleStore
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeConnector
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeDeviceNamePolicy
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeDeviceProfile
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeE2eStore
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeEntryStore
import com.sza.fastmediasorter.wear.data.exchange.WearLanEndpointProbe
import com.sza.fastmediasorter.wear.data.exchange.WearRelayStatusProbe
import com.sza.fastmediasorter.wear.data.exchange.WearResourcePinStore
import com.sza.fastmediasorter.wear.data.exchange.WearServerClipboardRepositoryImpl
import com.sza.fastmediasorter.wear.data.repository.WearAccountBroadcastRepositoryImpl
import com.sza.fastmediasorter.wear.domain.repository.WearAccountBroadcastRepository
import com.sza.fastmediasorter.wear.domain.repository.WearServerClipboardRepository
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent

/** S4158: binds the watch's exchange entries - the TLS connector, the encrypted store, the device profile. */
@Module
@InstallIn(SingletonComponent::class)
abstract class WearExchangeModule {

    @Binds
    abstract fun bindConnector(impl: TlsWearExchangeConnector): WearExchangeConnector

    @Binds
    abstract fun bindEntryStore(impl: EncryptedWearExchangeEntryStore): WearExchangeEntryStore

    // S4240: the watch's device keys and trusted peer keys, in the same encrypted file.
    @Binds
    abstract fun bindE2eStore(impl: EncryptedWearExchangeE2eStore): WearExchangeE2eStore

    // FMSAND-6069: watch circle secrets in dedicated Keystore-backed backup-excluded storage.
    @Binds
    abstract fun bindCircleStore(impl: KeystoreWearExchangeCircleStore): WearExchangeCircleStore

    // FMSAND-6069: one-shot Data Layer sender requesting circle handover when watch opens after phone links.
    @Binds
    abstract fun bindCircleAutoJoinSender(impl: GmsWearCircleAutoJoinSender): WearCircleAutoJoinSender

    // S4228: the PINs of protected exchange folders, in the same encrypted file.
    @Binds
    abstract fun bindResourcePinStore(impl: EncryptedWearResourcePinStore): WearResourcePinStore

    // S4261: the descriptor and pass of a broadcast handed off from the phone, in the same encrypted file.
    @Binds
    abstract fun bindBroadcastPassStore(impl: EncryptedWearBroadcastPassStore): WearBroadcastPassStore

    // S4229: the account's broadcast list and the probe that tells a reachable LAN endpoint from a far one.
    @Binds
    abstract fun bindLanEndpointProbe(impl: SocketWearLanEndpointProbe): WearLanEndpointProbe

    // S4692: the status line of a pending link's relay, read over the pinned connector.
    @Binds
    abstract fun bindRelayStatusProbe(impl: PinnedWearRelayStatusProbe): WearRelayStatusProbe

    @Binds
    abstract fun bindAccountBroadcastRepository(
        impl: WearAccountBroadcastRepositoryImpl,
    ): WearAccountBroadcastRepository

    // S4227: the clipboard on the exchange server, over the watchs own Wi-Fi or LTE.
    @Binds
    abstract fun bindServerClipboardRepository(
        impl: WearServerClipboardRepositoryImpl,
    ): WearServerClipboardRepository
}

/** S4158: how the watch names itself in `enroll`; read from the build and the device, never from settings. */
@Module
@InstallIn(SingletonComponent::class)
object WearExchangeProfileModule {

    @Provides
    fun provideDeviceProfile(@ApplicationContext context: Context): WearExchangeDeviceProfile =
        WearExchangeDeviceProfile(
            deviceName = WearExchangeDeviceNamePolicy.defaultDeviceName(context),
            productVersion = BuildConfig.VERSION_NAME,
        )
}
