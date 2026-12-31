package com.sza.fastmediasorter.data.wear

import com.sza.fastmediasorter.core.util.warnUnlessCancellation
import com.sza.fastmediasorter.domain.model.WearCircleJoinCodec
import com.sza.fastmediasorter.domain.model.WearCircleJoinPayload
import com.sza.fastmediasorter.domain.repository.WearCircleHandoverDelivery
import com.sza.fastmediasorter.domain.repository.WearCircleHandoverGateway
import com.sza.fastmediasorter.domain.repository.WearableDataLayerRepository
import com.sza.fastmediasorter.service.WearDataLayerPaths
import javax.inject.Inject
import javax.inject.Singleton

/**
 * GMS-backed `wearGms` implementation of [WearCircleHandoverGateway] (`standard` and `noLegal` flavors).
 *
 * Delivers `circle-join:<linkId>` strictly as a one-shot Data Layer message (`sendMessage`), never as a
 * persistent DataItem, and respects the owner's Wear Companion setting.
 */
@Singleton
class GmsWearCircleHandoverGateway @Inject constructor(
    private val dataLayer: WearableDataLayerRepository,
) : WearCircleHandoverGateway {

    override suspend fun isSupported(): Boolean = true

    override suspend fun sendCircleJoin(
        nodeId: String,
        payload: WearCircleJoinPayload,
    ): WearCircleHandoverDelivery {
        if (!dataLayer.isCompanionEnabled()) return WearCircleHandoverDelivery.CompanionOff
        val bytes = WearCircleJoinCodec.serialize(payload)
        return runCatching {
            dataLayer.sendMessage(nodeId, WearDataLayerPaths.EXCHANGE_CIRCLE_JOIN, bytes)
        }.onFailure {
            it.warnUnlessCancellation("Watch circle-join: one-shot send to $nodeId failed")
        }.fold(
            onSuccess = { WearCircleHandoverDelivery.Sent },
            onFailure = { WearCircleHandoverDelivery.Failed(it.javaClass.simpleName) },
        )
    }
}
