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
        wire is BroadcastWire.Started -> ExchangeBroadcastPublishState.OnServer(serverLabel(producer), relayed)
        wire is BroadcastWire.Failed -> ExchangeBroadcastPublishState.Failed(serverLabel(producer), wire.message)
        wire is BroadcastWire.Collided ->
            ExchangeBroadcastPublishState.Failed(serverLabel(producer), ExchangeMessage.ID_COLLISION)
        else -> ExchangeBroadcastPublishState.Announcing(serverLabel(producer))
    }

    /**
     * Human-readable account or server name for the broadcast status line (DEVICE-EXCHANGE item DU):
     * prefers the account login, falls back to a non-IP hostname, and returns an empty string when
     * neither is a friendly name so novice-facing screens never show a raw IP address.
     */
    fun serverLabel(entry: DeviceExchangeAccountEntry): String =
        entry.friendlyDisplayName().orEmpty()
}
