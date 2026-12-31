package com.sza.fastmediasorter.domain.usecase.exchange

import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.repository.DeviceExchangeAccountRepository
import com.sza.fastmediasorter.domain.model.ExchangeDirectoryView
import com.sza.fastmediasorter.domain.model.ExchangeResourceAccess
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/**
 * Resolves a linked peer's offered folders for `my-device.<n>.open-files` without adding a Room
 * schema column: maps `(sourceKey, deviceId)` through the live verified directory listing to bound
 * `(exchangeAccount, exchangeResourceId)` rows, falling back to cached `exchangeDeviceName` matches
 * only when the server is temporarily unreachable and the peer has not been removed.
 */
class OpenLinkedDeviceFilesUseCase internal constructor(
    private val mediaCapabilities: MediaCapabilities,
    private val accounts: DeviceExchangeAccountRepository,
    private val circleStore: DeviceExchangeCircleStore,
    private val attachResources: AttachExchangeResourcesUseCase,
    private val resources: ResourceRepository,
    private val resolveTimeoutMs: Long = DEFAULT_RESOLVE_TIMEOUT_MS,
) {

    /** Navigation verdict for `my-device.<n>.open-files` (REMOTE-CONTROL WINDOW.md 0.29 section 4a). */
    sealed interface Outcome {

        /** Linked peer exposes one accessible folder: open Browse directly. */
        data class OpenSingle(
            val resourceId: Long,
            val deviceName: String,
        ) : Outcome

        /** Linked peer exposes multiple accessible folders: open the device-filtered Resources list. */
        data class OpenMultiple(
            val resourceIds: List<Long>,
            val deviceName: String,
        ) : Outcome

        /** Peer is removed, unverified, offers no folders, or local-network sources are unavailable. */
        data class Unavailable(
            val deviceName: String?,
        ) : Outcome
    }

    @Inject
    constructor(
        mediaCapabilities: MediaCapabilities,
        accounts: DeviceExchangeAccountRepository,
        circleStore: DeviceExchangeCircleStore,
        attachResources: AttachExchangeResourcesUseCase,
        resources: ResourceRepository,
    ) : this(
        mediaCapabilities = mediaCapabilities,
        accounts = accounts,
        circleStore = circleStore,
        attachResources = attachResources,
        resources = resources,
        resolveTimeoutMs = DEFAULT_RESOLVE_TIMEOUT_MS,
    )

    suspend operator fun invoke(
        sourceKey: String,
        deviceId: String,
        deviceName: String? = null,
    ): Outcome {
        val entry = if (mediaCapabilities.supportsLocalNetworkSources) {
            accounts.entries.first().firstOrNull { it.identity == sourceKey }
        } else {
            null
        }
        val removed = entry != null && deviceId in circleStore.state(entry.deviceId).removedDeviceIds
        return if (!mediaCapabilities.supportsLocalNetworkSources || removed) {
            Outcome.Unavailable(deviceName)
        } else {
            resolveAvailable(sourceKey, deviceId, deviceName)
        }
    }

    private suspend fun resolveAvailable(
        sourceKey: String,
        deviceId: String,
        deviceName: String?,
    ): Outcome {
        val view = awaitDirectoryView(sourceKey)
        val matched = if (view != null && sourceKey in view.listing.listedSources) {
            resolveFromListedDirectory(view, sourceKey, deviceId)
        } else {
            resolveOfflineFallback(sourceKey, deviceName)
        }

        val resolvedName = view?.listing?.devices
            ?.firstOrNull { it.sourceKey == sourceKey && it.deviceId == deviceId }
            ?.device?.deviceName?.takeIf { it.isNotBlank() }
            ?: deviceName?.takeIf { it.isNotBlank() }
            ?: matched.firstNotNullOfOrNull { it.exchangeDeviceName?.takeIf(String::isNotBlank) }
            ?: deviceId

        return when (matched.size) {
            0 -> Outcome.Unavailable(resolvedName)
            1 -> Outcome.OpenSingle(matched.first().id, resolvedName)
            else -> Outcome.OpenMultiple(matched.map { it.id }, resolvedName)
        }
    }

    private suspend fun awaitDirectoryView(sourceKey: String): ExchangeDirectoryView? =
        withTimeoutOrNull(resolveTimeoutMs) {
            attachResources.observe().first { view ->
                !view.listing.pending || sourceKey in view.listing.listedSources
            }
        }

    private suspend fun resolveFromListedDirectory(
        view: ExchangeDirectoryView,
        sourceKey: String,
        deviceId: String,
    ): List<MediaResource> {
        val listedItems = view.listing.devices.firstOrNull {
            it.sourceKey == sourceKey && it.deviceId == deviceId
        }?.resources.orEmpty()
        return if (listedItems.isEmpty()) {
            emptyList()
        } else {
            val pendingAttach = listedItems.filter { item ->
                item.circleVerified &&
                    item.access == ExchangeResourceAccess.ATTACHABLE &&
                    !view.isAttached(item)
            }
            if (pendingAttach.isNotEmpty()) {
                attachResources.attach(pendingAttach)
            }
            val allowedIds = listedItems.mapTo(HashSet()) { it.record.resourceId }
            resources.getAllResourcesSync()
                .filter { it.exchangeAccount == sourceKey && it.exchangeResourceId in allowedIds }
                .sortedWith(compareBy<MediaResource> { it.displayOrder }.thenBy { it.name.lowercase() })
        }
    }

    private suspend fun resolveOfflineFallback(
        sourceKey: String,
        deviceName: String?,
    ): List<MediaResource> {
        val label = deviceName?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyList()
        return resources.getAllResourcesSync()
            .filter {
                it.exchangeAccount == sourceKey &&
                    it.exchangeDeviceName?.equals(label, ignoreCase = true) == true
            }
            .sortedWith(compareBy<MediaResource> { it.displayOrder }.thenBy { it.name.lowercase() })
    }

    private companion object {
        const val DEFAULT_RESOLVE_TIMEOUT_MS = 5_000L
    }
}
