package com.sza.fastmediasorter.data.repository

import com.sza.fastmediasorter.data.local.db.ResourceDao
import com.sza.fastmediasorter.data.local.db.ResourceEntity
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.data.remote.exchange.ExchangeResourcePinStore
import com.sza.fastmediasorter.domain.model.ExchangeBinding
import com.sza.fastmediasorter.domain.model.ResourceIdentity
import com.sza.fastmediasorter.domain.model.SftpRendezvousResource
import com.sza.fastmediasorter.utils.SftpPathUtils

/**
 * Rebinds attached resources from a revoked exchange identity to a live replacement entry on the same server,
 * matching strictly by `resourceId` or canonical [ResourceIdentity] in the live account's directory.
 * Unmatched resources stay in Room and are marked unavailable so nothing is deleted silently.
 */
internal object ExchangeAccountRebindHelper {

    suspend fun rebindOrMarkUnavailable(
        oldIdentity: String,
        newIdentity: String,
        boundResources: List<ResourceEntity>,
        newDirectory: DeviceExchangeDirectory?,
        pins: ExchangeResourcePinStore,
        resourceDao: ResourceDao,
    ) {
        if (boundResources.isEmpty()) return
        if (newDirectory == null) {
            resourceDao.markExchangeAccountUnavailable(oldIdentity)
            return
        }
        val byResourceId = newDirectory.resources.associateBy(SftpRendezvousResource::resourceId)
        val byIdentity = newDirectory.resources.mapNotNull { record ->
            ResourceIdentity.of(record.hostKeyFingerprint, record.root ?: record.identityRoot)?.let { it to record }
        }.toMap()

        for (entity in boundResources) {
            val oldResId = entity.exchangeResourceId ?: continue
            val target = byResourceId[oldResId]
                ?: entityIdentity(entity)?.let(byIdentity::get)
            if (target != null) {
                resourceDao.rebindExchangeResource(entity.id, newIdentity, target.resourceId)
                movePin(pins, oldIdentity, oldResId, newIdentity, target.resourceId)
            }
        }
        // Any resource that remained bound to oldIdentity was not present in newDirectory.
        resourceDao.markExchangeAccountUnavailable(oldIdentity)
    }

    private fun entityIdentity(entity: ResourceEntity): ResourceIdentity? {
        val remotePath = SftpPathUtils.parseSftpPath(entity.path)?.remotePath ?: return null
        return ResourceIdentity.of(entity.hostKeyFingerprint, remotePath)
    }

    private suspend fun movePin(
        pins: ExchangeResourcePinStore,
        oldIdentity: String,
        oldResourceId: String,
        newIdentity: String,
        newResourceId: String,
    ) {
        if (oldResourceId == newResourceId) {
            pins.move(oldIdentity, newIdentity, listOf(oldResourceId))
            return
        }
        val oldBinding = ExchangeBinding(oldIdentity, oldResourceId)
        val savedPin = pins.pin(oldBinding) ?: return
        pins.save(ExchangeBinding(newIdentity, newResourceId), savedPin)
        pins.forget(oldBinding)
    }
}
