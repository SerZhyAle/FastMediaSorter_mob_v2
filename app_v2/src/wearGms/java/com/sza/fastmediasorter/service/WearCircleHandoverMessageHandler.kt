package com.sza.fastmediasorter.service

import com.sza.fastmediasorter.domain.model.WearCircleJoinCodec
import com.sza.fastmediasorter.domain.usecase.wear.SendWatchCircleJoinUseCase
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Collaborator in [PhoneWearListenerService]'s fall-through chain (which sits at detekt's 40-function ceiling)
 * handling watch circle-join answers and watch-initiated auto-join requests.
 */
@Singleton
class WearCircleHandoverMessageHandler @Inject constructor(
    private val sendWatchCircleJoin: SendWatchCircleJoinUseCase,
) {

    suspend fun handle(sourceNodeId: String, path: String, payload: ByteArray): Boolean = when (path) {
        WearDataLayerPaths.EXCHANGE_CIRCLE_JOIN_ACK -> {
            handleAck(payload)
            true
        }
        WearDataLayerPaths.EXCHANGE_CIRCLE_AUTO_JOIN_REQUEST -> {
            handleAutoJoin(sourceNodeId, payload)
            true
        }
        else -> false
    }

    private suspend fun handleAck(payload: ByteArray) {
        val ack = WearCircleJoinCodec.parseAck(payload)
        when {
            ack == null -> Timber.w("Watch circle-join: unreadable ack from watch")
            ack.joined -> {
                Timber.i("Watch circle-join: watch joined the circle")
                WearSyncEvents.emitExchangeCircleJoinAck(ack)
            }
            else -> {
                Timber.w("Watch circle-join: watch refused - %s", ack.reason)
                WearSyncEvents.emitExchangeCircleJoinAck(ack)
            }
        }
    }

    private suspend fun handleAutoJoin(sourceNodeId: String, payload: ByteArray) {
        val request = WearCircleJoinCodec.parseAutoJoinRequest(payload)
        if (request == null) {
            Timber.w("Watch circle-join: malformed auto-join request")
            return
        }
        sendWatchCircleJoin.handleAutoJoinRequest(sourceNodeId, request)
    }
}
