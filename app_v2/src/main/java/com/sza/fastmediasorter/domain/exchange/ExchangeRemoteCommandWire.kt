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

/** The control streams as the controller sees them: where a request goes out and where its answer comes in. */
interface RemoteCommandWire {
    /** Every envelope read on any control stream of this phone, one flow per owner of streams. */
    val incoming: List<Flow<DeviceExchangeEnvelope>>

    /** While collected, a control stream stays open for every command-carrying entry nobody else holds. */
    val keepOpen: Flow<*>

    /** Writes on the live stream of [identity] that carries commands; false when there is none or the write failed. */
    suspend fun send(identity: String, envelope: DeviceExchangeEnvelope): Boolean
}

@Singleton
class ExchangeRemoteCommandWire @Inject constructor(
    private val tunnel: SftpServerTunnelManager,
    private val receivers: ExchangeReceiverControlStreams,
    shared: AccountDirectoryShareManager,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : RemoteCommandWire {

    override val incoming: List<Flow<DeviceExchangeEnvelope>> =
        listOf(tunnel.controlEvents, receivers.events.map { it.envelope })

    override val keepOpen: Flow<*> = shared.directories

    override suspend fun send(identity: String, envelope: DeviceExchangeEnvelope): Boolean = withContext(ioDispatcher) {
        // A stream lent by a device surface, then an own receive-only one, then the producer's tunnel.
        val sentOnReceiver = receivers.carriesCommands(identity) && receivers.send(identity, envelope)
        sentOnReceiver || sendOnTunnel(identity, envelope)
    }

    private fun sendOnTunnel(identity: String, envelope: DeviceExchangeEnvelope): Boolean =
        tunnel.liveEntry?.identity == identity && tunnel.liveCarriesCommands && tunnel.sendControl(envelope)
}
