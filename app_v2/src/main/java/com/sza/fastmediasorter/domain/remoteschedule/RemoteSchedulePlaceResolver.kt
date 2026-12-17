package com.sza.fastmediasorter.domain.remoteschedule

import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.data.remote.exchange.ExchangeResourcePinStore
import com.sza.fastmediasorter.data.repository.settings.SftpServerSettingsStore
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeBinding
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.SftpRendezvousResource
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import javax.inject.Inject
import javax.inject.Singleton

/** One resolved `places` entry together with its local [MediaResource] and PIN readiness. */
data class ResolvedSchedulePlace(
    val place: RemoteSchedulePlace,
    val resource: MediaResource,
    val pinRequired: Boolean,
)

/**
 * Resolves the `places` offered by this phone for an exchange account entry (`DEVICE-EXCHANGE` 1.15 item `FT`):
 * resources attached from that entry's directory plus local resources published through this device's own
 * SFTP share. Never attaches unlisted folders or exposes unpublished paths.
 */
@Singleton
class RemoteSchedulePlaceResolver @Inject constructor(
    private val resourceRepository: ResourceRepository,
    private val pinStore: ExchangeResourcePinStore,
    private val sftpServerSettings: SftpServerSettingsStore,
) {

    suspend fun resolve(
        entry: DeviceExchangeAccountEntry,
        directory: DeviceExchangeDirectory,
    ): List<ResolvedSchedulePlace> {
        val allResources = resourceRepository.getAllResourcesSync()
        val directoryById = directory.resources.associateBy(SftpRendezvousResource::resourceId)
        val result = ArrayList<ResolvedSchedulePlace>()
        val seen = HashSet<Pair<String, String>>()

        resolveAttachedPlaces(entry, allResources, directoryById, seen, result)
        resolvePublishedLocalPlaces(entry, allResources, directory.resources, seen, result)
        return result
    }

    fun toWireLocation(
        resourceId: Long?,
        resourcesById: Map<Long, MediaResource>,
        placesByLocalId: Map<Long, RemoteSchedulePlace>,
    ): RemoteScheduleLocation {
        val place = resourceId?.let(placesByLocalId::get)
        val local = resourceId?.let(resourcesById::get)
        return when {
            place != null -> RemoteScheduleLocation.Resource(
                deviceId = place.deviceId,
                resourceId = place.resourceId,
            )
            local != null -> RemoteScheduleLocation.LocalDisplay(local.name)
            else -> RemoteScheduleLocation.LocalDisplay(UNKNOWN_LOCATION_LABEL)
        }
    }

    private suspend fun resolveAttachedPlaces(
        entry: DeviceExchangeAccountEntry,
        allResources: List<MediaResource>,
        directoryById: Map<String, SftpRendezvousResource>,
        seen: MutableSet<Pair<String, String>>,
        out: MutableList<ResolvedSchedulePlace>,
    ) {
        allResources.forEach { res ->
            val remoteId = res.exchangeResourceId?.takeIf { it.isNotBlank() }
            val dirRes = remoteId?.takeIf { res.exchangeAccount == entry.identity }?.let(directoryById::get)
            val key = dirRes?.let { it.deviceId to it.resourceId }
            if (dirRes != null && key != null && seen.add(key)) {
                val pinProtected = dirRes.pinProtected || res.isPinProtected
                val pinMissing = pinProtected &&
                    (
                        res.isPinMissing ||
                            pinStore.pin(ExchangeBinding(entry.identity, dirRes.resourceId)).isNullOrBlank()
                        )
                out += ResolvedSchedulePlace(
                    place = RemoteSchedulePlace(
                        deviceId = dirRes.deviceId,
                        resourceId = dirRes.resourceId,
                        name = res.name,
                        readOnly = res.isReadOnly,
                    ),
                    resource = res,
                    pinRequired = pinMissing,
                )
            }
        }
    }

    private suspend fun resolvePublishedLocalPlaces(
        entry: DeviceExchangeAccountEntry,
        allResources: List<MediaResource>,
        directoryResources: List<SftpRendezvousResource>,
        seen: MutableSet<Pair<String, String>>,
        out: MutableList<ResolvedSchedulePlace>,
    ) {
        val ownShare = directoryResources.firstOrNull { it.deviceId == entry.deviceId }
        val rootUris = if (ownShare != null) sftpServerSettings.snapshot().rootUris.toSet() else emptySet()
        val localMatch = if (rootUris.isNotEmpty()) {
            allResources.firstOrNull { it.type == ResourceType.LOCAL && it.path in rootUris }
        } else {
            null
        }
        if (ownShare != null && localMatch != null && seen.add(ownShare.deviceId to ownShare.resourceId)) {
            out += ResolvedSchedulePlace(
                place = RemoteSchedulePlace(
                    deviceId = ownShare.deviceId,
                    resourceId = ownShare.resourceId,
                    name = ownShare.name.ifBlank { localMatch.name },
                    readOnly = localMatch.isReadOnly,
                ),
                resource = localMatch,
                pinRequired = false,
            )
        }
    }

    private companion object {
        const val UNKNOWN_LOCATION_LABEL = "?"
    }
}
