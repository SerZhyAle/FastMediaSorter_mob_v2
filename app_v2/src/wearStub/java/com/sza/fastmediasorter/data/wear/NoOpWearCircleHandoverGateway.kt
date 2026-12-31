package com.sza.fastmediasorter.data.wear

import com.sza.fastmediasorter.domain.model.WearCircleJoinPayload
import com.sza.fastmediasorter.domain.repository.WearCircleHandoverDelivery
import com.sza.fastmediasorter.domain.repository.WearCircleHandoverGateway
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Inert `wearStub` implementation of [WearCircleHandoverGateway] mounted in all flavors without
 * `SUPPORT_WEAR_COMPANION` (`lite`, `photos`, `legacy`, `vr`, `xr`, `foss`).
 */
@Singleton
class NoOpWearCircleHandoverGateway @Inject constructor() : WearCircleHandoverGateway {

    override suspend fun isSupported(): Boolean = false

    override suspend fun sendCircleJoin(
        nodeId: String,
        payload: WearCircleJoinPayload,
    ): WearCircleHandoverDelivery = WearCircleHandoverDelivery.NotSupported
}
