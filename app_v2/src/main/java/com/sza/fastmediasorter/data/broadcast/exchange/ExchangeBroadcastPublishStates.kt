package com.sza.fastmediasorter.data.broadcast.exchange

import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager.BroadcastWire
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeBroadcastPublishState
import com.sza.fastmediasorter.domain.model.ExchangeBroadcastPublishState.LocalOnly
import com.sza.fastmediasorter.domain.model.ExchangeMessage

/** Turns what the announcer follows into the one state every surface shows (contract DEVICE-EXCHANGE item DU). */
object ExchangeBroadcastPublishStates {

    /**
     * [producer] is the outgoing entry that may broadcast, null while none does; [relayed] is true when the server
     * accepted the relay upload of the announced broadcast.
     */
    fun of(
        live: Boolean,
        entries: List<DeviceExchangeAccountEntry>,
        producer: DeviceExchangeAccountEntry?,
        wire: BroadcastWire,
        relayed: Boolean,
    ): ExchangeBroadcastPublishState = when {
        !live -> ExchangeBroadcastPublishState.Idle
        producer == null && entries.isEmpty() -> LocalOnly(LocalOnly.Reason.NO_ENTRY)
        producer == null -> LocalOnly(LocalOnly.Reason.GUEST_ONLY)
        wire is BroadcastWire.Started -> ExchangeBroadcastPublishState.OnServer(serverLabel(producer, entries), relayed)
        wire is BroadcastWire.Failed -> ExchangeBroadcastPublishState.Failed(
            serverLabel(producer, entries),
            wire.message
        )
        wire is BroadcastWire.Collided ->
            ExchangeBroadcastPublishState.Failed(serverLabel(producer, entries), ExchangeMessage.ID_COLLISION)
        else -> ExchangeBroadcastPublishState.Announcing(serverLabel(producer, entries))
    }

    /**
     * The server's name on the broadcast status line (DEVICE-EXCHANGE items DU and KF): the account login when
     * there is one. An entry without a name reads as empty - the line then says just "exchange server" - only
     * while it is the one entry that may produce; otherwise `host:port` tells the servers apart.
     */
    fun serverLabel(entry: DeviceExchangeAccountEntry, entries: List<DeviceExchangeAccountEntry>): String {
        val name = entry.login.trim()
        val isAddress = name.equals(entry.host, ignoreCase = true) ||
            name.equals(entry.serverAddress(), ignoreCase = true) ||
            DeviceExchangeAccountEntry.isIpLiteral(name)
        return when {
            name.isNotEmpty() && !isAddress -> name
            entries.count { it.mayProduce } == 1 -> ""
            else -> entry.serverAddress()
        }
    }
}
