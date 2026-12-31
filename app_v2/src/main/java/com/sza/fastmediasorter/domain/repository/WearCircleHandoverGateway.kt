package com.sza.fastmediasorter.domain.repository

import com.sza.fastmediasorter.domain.model.WearCircleJoinPayload

/** Outcome of sending one one-shot `circle-join:<linkId>` Wear Data Layer message. */
sealed interface WearCircleHandoverDelivery {
    data object Sent : WearCircleHandoverDelivery

    /** Bound in non-Wear flavors (`wearStub` source set). */
    data object NotSupported : WearCircleHandoverDelivery

    /** The owner switched off Wear Companion in settings. */
    data object CompanionOff : WearCircleHandoverDelivery

    data class Failed(val reason: String) : WearCircleHandoverDelivery
}

/**
 * Flavor-isolated phone gateway for sending one-shot `circle-join:<linkId>` (`method: "watch"`) messages
 * over the Wear Data Layer (CLAUDE.md Rule 14, DEVICE-EXCHANGE 1.43 section 8.2).
 *
 * Real GMS implementation lives in `src/wearGms/` (`standard`, `noLegal`); non-Wear flavors bind the
 * `src/wearStub/` no-op implementation. Implementations MUST use one-shot `sendMessage` and NEVER
 * persist `circleSecret` or boxes into Wear DataItems.
 */
interface WearCircleHandoverGateway {
    suspend fun isSupported(): Boolean

    suspend fun sendCircleJoin(nodeId: String, payload: WearCircleJoinPayload): WearCircleHandoverDelivery
}
