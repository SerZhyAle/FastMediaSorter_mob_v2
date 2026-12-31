package com.sza.fastmediasorter.domain.exchange

import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.usecase.exchange.ManageExchangeAccountsUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.WatchExchangeDirectoryDevicesUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.shareIn
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** How the directory of one command-carrying account entry stands. */
sealed interface SharedAccountDirectory {
    val entry: DeviceExchangeAccountEntry

    data class Checking(override val entry: DeviceExchangeAccountEntry) : SharedAccountDirectory

    data class Listed(
        override val entry: DeviceExchangeAccountEntry,
        val devices: List<SftpRendezvousDevice>,
    ) : SharedAccountDirectory

    data class Unreachable(override val entry: DeviceExchangeAccountEntry) : SharedAccountDirectory
}

/**
 * One live directory per command-carrying entry, shared by the target's device list, the controller's list and a
 * request still waiting for its answer. The server keeps one control stream per device (DEVICE-EXCHANGE 7.3), so an
 * entry the producer's tunnel holds is read from the tunnel, and a watcher stream is opened only for the others.
 */
@Singleton
class AccountDirectoryShareManager @Inject constructor(
    accounts: ManageExchangeAccountsUseCase,
    private val watchDevices: WatchExchangeDirectoryDevicesUseCase,
    private val tunnel: SftpServerTunnelManager,
    @ApplicationScope scope: CoroutineScope,
) {

    /** Alive only while somebody collects it; the last value is dropped with the last collector. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val directories: SharedFlow<List<SharedAccountDirectory>> = accounts.entries
        .map { held -> held.filter { it.acceptsCommands || it.takesPartInSchedule } }
        .distinctUntilChanged { old, new -> old.map(::streamKey) == new.map(::streamKey) }
        .flatMapLatest { entries ->
            if (entries.isEmpty()) {
                flowOf(emptyList<SharedAccountDirectory>())
            } else {
                combine(entries.map(::directoryOf)) { it.toList() }
            }
        }
        .shareIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), replay = 1)

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun directoryOf(entry: DeviceExchangeAccountEntry): Flow<SharedAccountDirectory> =
        combine(tunnel.ownedIdentity, tunnel.liveDirectory) { owned, dir ->
            owned == entry.identity || dir?.identity == entry.identity
        }
            .distinctUntilChanged()
            .flatMapLatest { held ->
                if (held) fromTunnel(entry) else fromWatcher(entry)
            }
            .onStart { emit(SharedAccountDirectory.Checking(entry)) }

    private fun fromTunnel(entry: DeviceExchangeAccountEntry): Flow<SharedAccountDirectory> =
        tunnel.liveDirectory.mapNotNull { held ->
            held?.takeIf { it.identity == entry.identity }?.directory
                ?.let { SharedAccountDirectory.Listed(entry, it.devices) }
        }

    private fun fromWatcher(entry: DeviceExchangeAccountEntry): Flow<SharedAccountDirectory> = watchDevices(entry)
        .map<List<SftpRendezvousDevice>, SharedAccountDirectory> { SharedAccountDirectory.Listed(entry, it) }
        .catch { error ->
            if (error !is IOException) throw error
            emit(SharedAccountDirectory.Unreachable(entry))
        }

    // What a stream depends on: a welcome that only refreshed a remembered field keeps the streams.
    private fun streamKey(entry: DeviceExchangeAccountEntry): List<String?> =
        listOf(entry.identity, entry.deviceId, entry.pinnedCertificate)
}
