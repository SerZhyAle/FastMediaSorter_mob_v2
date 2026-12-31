package com.sza.fastmediasorter.domain.model

/**
 * The records one store holds right now (contract DEVICE-EXCHANGE section 4): an account entry's server, keyed by
 * the entry identity, or the Drive channel, keyed by [DRIVE_SOURCE]. [listed] is false when the store could not be
 * read this time, so nothing under its key may be judged absent.
 */
data class ExchangeDirectorySource(
    val key: String,
    val devices: List<SftpRendezvousDevice>,
    val resources: List<SftpRendezvousResource>,
    val broadcasts: List<SftpRendezvousBroadcast>,
    val listed: Boolean = true,
) {

    companion object {
        /** The binding key of a resource attached from the Drive channel, which belongs to no account entry. */
        const val DRIVE_SOURCE = "drive"

        fun unreachable(key: String) = ExchangeDirectorySource(key, emptyList(), emptyList(), emptyList(), false)
    }
}

/** Why a listed resource can or cannot be attached from its record alone (sections 6.2, 9.2 and 15 item X). */
enum class ExchangeResourceAccess {
    ATTACHABLE,

    /** The producer kept `access` off this store, so the record names the share but cannot reach it. */
    NO_ACCESS,

    /** Item AG: a `pin-v1` lock with its access described - attaches only through the PIN proof (item AJ). */
    PIN_REQUIRED,

    /** A `pin-v1` lock whose access did not arrive: the producer is offline, or this entry never declared `pin-v1`. */
    PIN_NO_ACCESS,

    /** A lock this build cannot prove - an unknown or malformed scheme, or no usable root - listed, never attached. */
    PIN_LOCKED,
}

/** One resource of another device, under the store [sourceKey] it was listed by. */
data class ExchangeListedResource(
    val sourceKey: String,
    val record: SftpRendezvousResource,
    val online: Boolean,
    /** Offline because Android paused its producer's sharing (DEVICE-EXCHANGE 26 item DC), not closed. */
    val paused: Boolean = false,
    /** Friendly peer device name captured from the listing so attached resources persist it (FMSAND-5755). */
    val deviceName: String? = null,
) {

    /** Why access that came through the server is not usable here (27 item DR); null when nothing is wrong. */
    val sealNotice: ExchangeMessage? get() = record.sealIssue?.message

    /** True while an online peer's sealed box does not address this device yet and may still be re-sealing. */
    val awaitingReseal: Boolean
        get() = online && record.sealIssue == ExchangeSealIssue.SEALED_FAILED && record.sealNotAddressed

    /** True iff opened in `personal` mode from a verified current-epoch `circle-v1` member. */
    val circleVerified: Boolean
        get() = record.circleVerified

    val access: ExchangeResourceAccess
        get() = when {
            record.proofRoot != null -> ExchangeResourceAccess.PIN_REQUIRED
            record.pinProtected && record.protectionScheme == SftpRendezvousResource.PROTECTION_PIN_V1 &&
                record.descriptor == null -> ExchangeResourceAccess.PIN_NO_ACCESS
            record.pinProtected -> ExchangeResourceAccess.PIN_LOCKED
            record.descriptor == null -> ExchangeResourceAccess.NO_ACCESS
            else -> ExchangeResourceAccess.ATTACHABLE
        }
}

/** One live broadcast of another device; [playable] is false for a mode this build cannot play (9.1). */
data class ExchangeListedBroadcast(
    val sourceKey: String,
    val record: SftpRendezvousBroadcast,
    val playable: Boolean,
)

/** Another device of the account with what it publishes; [device] is null when only its records were listed. */
data class ExchangeListedDevice(
    val sourceKey: String,
    val deviceId: String,
    val device: SftpRendezvousDevice?,
    val resources: List<ExchangeListedResource>,
    val broadcasts: List<ExchangeListedBroadcast>,
) {

    // Item BD: a guest lists no device of the owner, and a granted broadcast's record exists only while it is live.
    val online: Boolean
        get() = device?.isOnline
            ?: (resources.any(ExchangeListedResource::online) || broadcasts.any { it.record.grantId != null })

    val paused: Boolean get() = !online && device?.isSharePaused == true
}

/** The account directory as section 9.1 shows it: grouped by device, this device's own records left out. */
data class ExchangeDirectoryListing(
    val devices: List<ExchangeListedDevice>,
    val listedSources: Set<String>,
    val unreachableSources: Set<String>,
    /** At least one store has not answered yet; what is listed is only part of the directory. */
    val pending: Boolean = false,
) {

    fun resource(sourceKey: String, resourceId: String): ExchangeListedResource? = devices.asSequence()
        .filter { it.sourceKey == sourceKey }
        .flatMap { it.resources.asSequence() }
        .firstOrNull { it.record.resourceId == resourceId }

    companion object {
        val EMPTY = ExchangeDirectoryListing(emptyList(), emptySet(), emptySet())
    }
}

/** What an attached resource shows while its directory is open (section 9.3); none of them deletes it. */
enum class ExchangeAttachmentState {
    AVAILABLE,

    /** The producer is offline, or its store could not be read this time. */
    UNAVAILABLE,

    /** The record left a store that was read: unpublished, or its device revoked. */
    NO_LONGER_PUBLISHED,
}

/**
 * The pure rules of the directory surface: merging the stores of section 4 into the listing of section 9.1, and
 * judging an attached resource by section 9.3.
 */
object ExchangeDirectoryRules {

    /**
     * Merges [servers] and [drive] into one listing. A record both stores carry keeps the later `updatedAt` and
     * stays under the server entry, so its binding key does not depend on which store answered last; a record only
     * Drive carries is listed under [ExchangeDirectorySource.DRIVE_SOURCE]. Records of [ownDeviceIds] are hidden.
     */
    fun listing(
        servers: List<ExchangeDirectorySource>,
        drive: ExchangeDirectorySource?,
        ownDeviceIds: Set<String>,
        playableModes: Set<String>,
    ): ExchangeDirectoryListing {
        val driveResources = drive?.resources.orEmpty().associateBy(SftpRendezvousResource::resourceId)
        val driveDevices = drive?.devices.orEmpty().associateBy(SftpRendezvousDevice::deviceId)
        val serverResourceIds = servers.flatMapTo(HashSet()) { it.resources.map(SftpRendezvousResource::resourceId) }
        val serverResourceIdentities = servers.flatMapTo(HashSet()) { source ->
            source.resources.mapNotNull(::resourceIdentity)
        }
        val serverDeviceIds = servers.flatMapTo(HashSet()) { it.devices.map(SftpRendezvousDevice::deviceId) }
        val merged = servers.map { source ->
            source.copy(
                devices = source.devices.map {
                    later(it, driveDevices[it.deviceId], SftpRendezvousDevice::updatedAtMs)
                },
                resources = source.resources.map {
                    laterResource(it, driveResources[it.resourceId])
                },
            )
        }
        val driveOnly = drive?.let { source ->
            val absorbedDeviceIds = source.resources
                .filter { isCoveredByServer(it, serverResourceIds, serverResourceIdentities) }
                .mapTo(HashSet(), SftpRendezvousResource::deviceId)
            val keptResources = source.resources.filterNot {
                isCoveredByServer(it, serverResourceIds, serverResourceIdentities)
            }
            val remainingResourceDeviceIds = keptResources.mapTo(HashSet(), SftpRendezvousResource::deviceId)
            source.copy(
                devices = source.devices.filterNot {
                    it.deviceId in serverDeviceIds ||
                        (it.deviceId in absorbedDeviceIds && it.deviceId !in remainingResourceDeviceIds)
                },
                resources = keptResources,
            )
        }
        val all = merged + listOfNotNull(driveOnly)
        return ExchangeDirectoryListing(
            devices = all.filter(ExchangeDirectorySource::listed)
                .flatMap { grouped(it, ownDeviceIds, playableModes, driveDevices) },
            listedSources = all.filter(ExchangeDirectorySource::listed).mapTo(HashSet(), ExchangeDirectorySource::key),
            unreachableSources = all.filterNot(ExchangeDirectorySource::listed)
                .mapTo(HashSet(), ExchangeDirectorySource::key),
        )
    }

    /**
     * Section 9.3 for a resource bound to [sourceKey] and [resourceId]. Absence counts only from a store that was
     * read; a store not read leaves the resource unavailable rather than gone.
     */
    fun attachmentState(
        listing: ExchangeDirectoryListing,
        sourceKey: String,
        resourceId: String,
    ): ExchangeAttachmentState {
        val listed = listing.resource(sourceKey, resourceId)
        return when {
            sourceKey !in listing.listedSources -> ExchangeAttachmentState.UNAVAILABLE
            listed == null -> ExchangeAttachmentState.NO_LONGER_PUBLISHED
            listed.online -> ExchangeAttachmentState.AVAILABLE
            else -> ExchangeAttachmentState.UNAVAILABLE
        }
    }

    /**
     * True when [sourceKey] was read and lists nothing of the computer a row came from. A device record stays in the
     * account until it is deleted (item AV), so this is a removed computer and not an offline one. A row attached
     * before its [peerDeviceId] was recorded is matched by [peerName]; with neither, nothing is proven.
     */
    fun producerRemoved(
        listing: ExchangeDirectoryListing,
        sourceKey: String,
        peerDeviceId: String?,
        peerName: String?,
    ): Boolean {
        if (sourceKey !in listing.listedSources) return false
        val known = listing.devices.filter { it.sourceKey == sourceKey }
        return when {
            peerDeviceId != null -> known.none { it.deviceId == peerDeviceId }
            peerName != null -> known.none { it.device?.deviceName == peerName }
            else -> false
        }
    }

    private fun grouped(
        source: ExchangeDirectorySource,
        ownDeviceIds: Set<String>,
        playableModes: Set<String>,
        driveDevices: Map<String, SftpRendezvousDevice>,
    ): List<ExchangeListedDevice> {
        val devices = source.devices.associateBy(SftpRendezvousDevice::deviceId)
        val resources = source.resources.filterNot { it.deviceId in ownDeviceIds }.groupBy { it.deviceId }
        val broadcasts = source.broadcasts.filterNot { it.deviceId in ownDeviceIds }.groupBy { it.deviceId }
        val ids = (devices.keys + resources.keys + broadcasts.keys).filterNot { it in ownDeviceIds }
        return ids.map { deviceId ->
            val device = devices[deviceId] ?: driveDevices[deviceId]
            ExchangeListedDevice(
                sourceKey = source.key,
                deviceId = deviceId,
                device = device,
                resources = resources[deviceId].orEmpty().map { record ->
                    val online = isOnline(record, device)
                    ExchangeListedResource(
                        sourceKey = source.key,
                        record = record,
                        online = online,
                        paused = !online && device?.isSharePaused == true,
                        deviceName = device?.deviceName?.takeIf { it.isNotBlank() },
                    )
                },
                broadcasts = broadcasts[deviceId].orEmpty().map { record ->
                    ExchangeListedBroadcast(source.key, record, record.mode in playableModes)
                },
            )
        }.sortedWith(compareBy<ExchangeListedDevice> { !it.online }.thenBy { it.device?.deviceName ?: it.deviceId })
    }

    // The resource record carries its producer's presence (6.2); a record without one falls back to the device's.
    private fun isOnline(record: SftpRendezvousResource, device: SftpRendezvousDevice?): Boolean =
        record.presence?.let { it == SftpRendezvousDevice.PRESENCE_ONLINE } ?: (device?.isOnline == true)

    private fun <T> later(held: T, other: T?, updatedAt: (T) -> Long): T =
        if (other != null && updatedAt(other) > updatedAt(held)) other else held

    // Never replace a server record carrying usable access with a newer Drive record that withheld access (item X).
    private fun laterResource(
        held: SftpRendezvousResource,
        other: SftpRendezvousResource?,
    ): SftpRendezvousResource {
        if (other == null || other.updatedAtMs <= held.updatedAtMs) return held
        return if (held.descriptor != null && other.descriptor == null) held else other
    }

    private fun isCoveredByServer(
        resource: SftpRendezvousResource,
        serverResourceIds: Set<String>,
        serverResourceIdentities: Set<ResourceIdentity>,
    ): Boolean = resource.resourceId in serverResourceIds ||
        resourceIdentity(resource)?.let { it in serverResourceIdentities } == true

    private fun resourceIdentity(resource: SftpRendezvousResource): ResourceIdentity? =
        ResourceIdentity.of(resource.hostKeyFingerprint, resource.root ?: resource.identityRoot)
}
