package com.sza.fastmediasorter.domain.usecase.exchange

import com.sza.fastmediasorter.core.network.NetworkStateMonitor
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectoryWatcher
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeNotEnrolledException
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeRefusedException
import com.sza.fastmediasorter.data.remote.exchange.ExchangeLocalFailureClassifier
import com.sza.fastmediasorter.data.remote.exchange.ExchangeReceiverControlStreams
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeCertificateChangedException
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeCertificateUntrustedException
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager
import com.sza.fastmediasorter.data.remote.sftp.anywhere.TunnelDirectory
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeLocalFailure
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.model.ExchangeServerCall
import com.sza.fastmediasorter.domain.model.ExchangeStreamHealth
import com.sza.fastmediasorter.domain.model.MyDevicesDirectorySnapshot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import javax.inject.Inject

/**
 * Combines live control-stream health from the outgoing tunnel and receive-only streams with network state so
 * "My devices" follows connection drops and recoveries without displacing an active control stream.
 */
class ObserveExchangeServerStatusUseCase @Inject constructor(
    private val tunnel: SftpServerTunnelManager,
    private val receivers: ExchangeReceiverControlStreams,
    private val networkStateMonitor: NetworkStateMonitor,
    private val watcher: DeviceExchangeDirectoryWatcher,
) {

    /** Live snapshot of what background exchange streams and connectivity report for every tracked entry. */
    data class ExchangeLiveStatusSnapshot(
        val streamHealth: Map<String, ExchangeStreamHealth>,
        val tunnelDirectory: TunnelDirectory?,
        val internetAvailable: Boolean,
        val reconnectSignal: Long,
        val receiverDirectories: Map<String, DeviceExchangeDirectory> = emptyMap(),
    )

    fun observeLive(): Flow<ExchangeLiveStatusSnapshot> {
        val streamState = combine(
            tunnel.streamHealth,
            receivers.streamHealth,
            tunnel.liveDirectory,
            receivers.liveDirectories,
        ) { tunnelHealth, receiverHealth, directory, rxDirs ->
            val merged = if (tunnelHealth == null) {
                receiverHealth
            } else {
                receiverHealth + tunnelHealth
            }
            Triple(merged, directory, rxDirs)
        }
        return combine(
            streamState,
            networkStateMonitor.internetAvailable,
            networkStateMonitor.reconnectSignal,
        ) { (merged, directory, rxDirs), online, reconnect ->
            ExchangeLiveStatusSnapshot(
                streamHealth = merged,
                tunnelDirectory = directory,
                internetAvailable = online,
                reconnectSignal = reconnect,
                receiverDirectories = rxDirs,
            )
        }.onStart {
            networkStateMonitor.ensureMonitoring()
        }
    }

    /**
     * Streams live directory updates for [entry] while the Devices dialog stays open. Uses the outgoing tunnel's
     * held directory whenever it owns [entry]'s control stream so a second stream never displaces it on the server.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeDirectory(entry: DeviceExchangeAccountEntry): Flow<ExchangeServerCall<DeviceExchangeDirectory>> =
        combine(tunnel.ownedIdentity, tunnel.liveDirectory) { owned, dir ->
            owned == entry.identity || dir?.identity == entry.identity
        }
            .distinctUntilChanged()
            .flatMapLatest { heldByTunnel ->
                if (heldByTunnel) observeFromTunnel(entry) else observeFromWatcher(entry)
            }
            .onStart { networkStateMonitor.ensureMonitoring() }

    /** Latest live directory held by the outgoing tunnel or receiver stream for [identity], or null if none. */
    fun currentLiveDirectory(identity: String): DeviceExchangeDirectory? =
        tunnel.liveDirectory.value?.takeIf { it.identity == identity }?.directory
            ?: receivers.liveDirectories.value[identity]

    /** Current control-stream health for [identity], or null when no background stream tracks it. */
    fun currentStreamHealth(identity: String): ExchangeStreamHealth? =
        tunnel.streamHealth.value?.takeIf { it.first == identity }?.second
            ?: receivers.streamHealth.value[identity]

    /** Interrupts backoff on any sleeping exchange control streams so reconnect happens immediately. */
    fun wakeReconnect() {
        tunnel.wakeReconnect()
        receivers.wakeReconnect()
    }

    private fun observeFromTunnel(
        entry: DeviceExchangeAccountEntry,
    ): Flow<ExchangeServerCall<DeviceExchangeDirectory>> =
        combine(tunnel.liveDirectory, tunnel.streamHealth) { held, health ->
            val dir = held?.takeIf { it.identity == entry.identity }?.directory
            when {
                dir != null -> ExchangeServerCall.Done(dir)
                health?.first == entry.identity -> when (val state = health.second) {
                    is ExchangeStreamHealth.Refused -> ExchangeServerCall.Refused(state.reason)
                    ExchangeStreamHealth.CertificateChanged ->
                        ExchangeServerCall.Unreachable(ExchangeLocalFailure(ExchangeMessage.CERTIFICATE_CHANGED))
                    is ExchangeStreamHealth.Unreachable -> ExchangeServerCall.Unreachable(
                        state.failure ?: ExchangeLocalFailure(ExchangeMessage.UNREACHABLE_SERVER)
                    )
                    ExchangeStreamHealth.Connected, ExchangeStreamHealth.SessionReplaced -> null
                }
                else -> null
            }
        }
            .mapNotNull { it }
            .distinctUntilChanged()

    private fun observeFromWatcher(
        entry: DeviceExchangeAccountEntry,
    ): Flow<ExchangeServerCall<DeviceExchangeDirectory>> = flow {
        var deliveredOnce = false
        var backoffMs = INITIAL_WATCH_RETRY_MS
        while (currentCoroutineContext().isActive) {
            val reconnectBefore = networkStateMonitor.reconnectSignal.value
            val failure = collectWatcherOnce(entry) { directory ->
                deliveredOnce = true
                backoffMs = INITIAL_WATCH_RETRY_MS
                emit(ExchangeServerCall.Done(directory))
            }
            if (failure != null && (failure.terminal || !deliveredOnce)) {
                emit(failure.call)
                return@flow
            }
            if (failure == null && !deliveredOnce) {
                emit(ExchangeServerCall.Unreachable(ExchangeLocalFailure(ExchangeMessage.UNANSWERED)))
                return@flow
            }
            awaitWatchRetry(backoffMs, reconnectBefore)
            backoffMs = (backoffMs * WATCH_RETRY_MULTIPLIER).coerceAtMost(MAX_WATCH_RETRY_MS)
        }
    }

    private suspend fun collectWatcherOnce(
        entry: DeviceExchangeAccountEntry,
        onDirectory: suspend (DeviceExchangeDirectory) -> Unit,
    ): WatchFailure? = try {
        watcher.watch(entry).collect { onDirectory(it) }
        null
    } catch (e: DeviceExchangeRefusedException) {
        WatchFailure(ExchangeServerCall.Refused(e.reason), terminal = true)
    } catch (_: DeviceExchangeNotEnrolledException) {
        WatchFailure(
            ExchangeServerCall.Refused(ManageExchangeAccountsUseCase.REASON_NOT_ENROLLED),
            terminal = true,
        )
    } catch (e: ExchangeCertificateChangedException) {
        WatchFailure(ExchangeServerCall.Unreachable(ExchangeLocalFailureClassifier.of(e)), terminal = true)
    } catch (e: ExchangeCertificateUntrustedException) {
        WatchFailure(ExchangeServerCall.Unreachable(ExchangeLocalFailureClassifier.of(e)), terminal = true)
    } catch (e: IOException) {
        WatchFailure(ExchangeServerCall.Unreachable(ExchangeLocalFailureClassifier.of(e)), terminal = false)
    }

    private suspend fun awaitWatchRetry(backoffMs: Long, reconnectBefore: Long) {
        withTimeoutOrNull(backoffMs) {
            networkStateMonitor.reconnectSignal.first { it != reconnectBefore }
        }
    }

    private class WatchFailure(
        val call: ExchangeServerCall<DeviceExchangeDirectory>,
        val terminal: Boolean,
    )

    private companion object {
        const val INITIAL_WATCH_RETRY_MS = 3_000L
        const val MAX_WATCH_RETRY_MS = 30_000L
        const val WATCH_RETRY_MULTIPLIER = 2L
    }
}

fun DeviceExchangeDirectory.toMyDevicesSnapshot(): MyDevicesDirectorySnapshot =
    MyDevicesDirectorySnapshot(
        devices = devices,
        resourceDeviceIds = resources.mapTo(HashSet()) { it.deviceId },
        resourceCountsByDeviceId = resources.groupingBy { it.deviceId }.eachCount(),
        driveCountsByDeviceId = resources.filter { it.isDrive }.groupingBy { it.deviceId }.eachCount(),
        folderCountsByDeviceId = resources.filter { !it.isDrive }.groupingBy { it.deviceId }.eachCount(),
    )
