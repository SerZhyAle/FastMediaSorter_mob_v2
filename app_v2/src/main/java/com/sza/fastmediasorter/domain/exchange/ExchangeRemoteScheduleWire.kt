package com.sza.fastmediasorter.domain.exchange

import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.ExchangeReceiverControlStreams
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** Control streams as the remote-schedule requester sees them: outbound `schedule-request` and inbound answers. */
interface RemoteScheduleWire {
    val incoming: List<Flow<DeviceExchangeEnvelope>>
    val keepOpen: Flow<*>
    suspend fun send(identity: String, envelope: DeviceExchangeEnvelope): Boolean
}

@Singleton
class ExchangeRemoteScheduleWire @Inject constructor(
    private val tunnel: SftpServerTunnelManager,
    private val receivers: ExchangeReceiverControlStreams,
    shared: AccountDirectoryShareManager,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : RemoteScheduleWire {

    override val incoming: List<Flow<DeviceExchangeEnvelope>> =
        listOf(tunnel.controlEvents, receivers.events.map { it.envelope })

    override val keepOpen: Flow<*> = shared.directories

    override suspend fun send(identity: String, envelope: DeviceExchangeEnvelope): Boolean = withContext(ioDispatcher) {
        val sentOnReceiver = receivers.carriesSchedule(identity) && receivers.send(identity, envelope)
        sentOnReceiver || sendOnTunnel(identity, envelope)
    }

    private fun sendOnTunnel(identity: String, envelope: DeviceExchangeEnvelope): Boolean =
        tunnel.liveEntry?.identity == identity && tunnel.liveCarriesSchedule && tunnel.sendControl(envelope)
}
