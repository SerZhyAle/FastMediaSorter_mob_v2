package com.sza.fastmediasorter.domain.usecase.exchange

import com.sza.fastmediasorter.core.network.NetworkStateMonitor
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.data.remote.exchange.ExchangeReceiverControlStreams
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager
import com.sza.fastmediasorter.data.remote.sftp.anywhere.TunnelDirectory
import com.sza.fastmediasorter.domain.model.ExchangeStreamHealth
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onStart
import javax.inject.Inject

/**
 * Combines live control-stream health from the outgoing tunnel and receive-only streams with network state so
 * "My devices" follows connection drops and recoveries without displacing an active control stream.
 */
class ObserveExchangeServerStatusUseCase @Inject constructor(
    private val tunnel: SftpServerTunnelManager,
    private val receivers: ExchangeReceiverControlStreams,
    private val networkStateMonitor: NetworkStateMonitor,
) {

    /** Live snapshot of what background exchange streams and connectivity report for every tracked entry. */
    data class ExchangeLiveStatusSnapshot(
        val streamHealth: Map<String, ExchangeStreamHealth>,
        val tunnelDirectory: TunnelDirectory?,
        val internetAvailable: Boolean,
        val reconnectSignal: Long,
    )

    fun observeLive(): Flow<ExchangeLiveStatusSnapshot> = combine(
        tunnel.streamHealth,
        receivers.streamHealth,
        tunnel.liveDirectory,
        networkStateMonitor.internetAvailable,
        networkStateMonitor.reconnectSignal,
    ) { tunnelHealth, receiverHealth, directory, online, reconnect ->
        val merged = if (tunnelHealth == null) {
            receiverHealth
        } else {
            receiverHealth + tunnelHealth
        }
        ExchangeLiveStatusSnapshot(
            streamHealth = merged,
            tunnelDirectory = directory,
            internetAvailable = online,
            reconnectSignal = reconnect,
        )
    }.onStart {
        networkStateMonitor.ensureMonitoring()
    }

    /** Latest live directory held by the outgoing tunnel for [identity], or null if none is active. */
    fun currentLiveDirectory(identity: String): DeviceExchangeDirectory? =
        tunnel.liveDirectory.value?.takeIf { it.identity == identity }?.directory

    /** Current control-stream health for [identity], or null when no background stream tracks it. */
    fun currentStreamHealth(identity: String): ExchangeStreamHealth? =
        tunnel.streamHealth.value?.takeIf { it.first == identity }?.second
            ?: receivers.streamHealth.value[identity]

    /** Interrupts backoff on any sleeping exchange control streams so reconnect happens immediately. */
    fun wakeReconnect() {
        tunnel.wakeReconnect()
        receivers.wakeReconnect()
    }
}
