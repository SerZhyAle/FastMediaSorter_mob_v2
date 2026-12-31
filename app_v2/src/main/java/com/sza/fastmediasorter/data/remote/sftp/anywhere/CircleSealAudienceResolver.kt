package com.sza.fastmediasorter.data.remote.sftp.anywhere

import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.fastmediasorter.data.remote.exchange.ExchangeSealing
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.data.security.e2e.E2eRecipient
import com.sza.fastmediasorter.data.security.e2e.E2eRecipients
import com.sza.fastmediasorter.data.security.e2e.E2eSealedBox
import com.sza.fastmediasorter.data.security.e2e.E2eSelf
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice

/** Resolved E2E sealing audience for `sealedAccess` / `broadcast-update` in strict or personal mode. */
data class CircleSealAudience(
    val self: E2eSelf?,
    val recipients: List<E2eRecipient>,
    val recipientsKey: String,
    /** Non-null when retained-peer pruning changed the stored map and must be persisted. */
    val updatedRetainedPeers: Map<String, String>?,
)

/**
 * Resolves the E2E sealing audience per `DEVICE-EXCHANGE` 1.43-1.47 (items `DI`, `DK`, `IY`, `JG`, `JH`).
 *
 * - In [CircleMode.STRICT]: preserves item `DG` recipients from [ExchangeSealing] unchanged.
 * - In [CircleMode.PERSONAL]: seals strictly to verified current-epoch circle members (`circle.tag` valid
 *   under [scopeBytes], not in `removedDeviceIds`, not `key-changed`), plus pre-link retained peers
 *   (`JG`/`JH`) ONLY when [allowRetainedPeers] is true (strict-published folders or hand-started broadcasts,
 *   never personal-base-offering-only entries). Server-injected or post-link peers without `circle-v1`
 *   receive nothing.
 */
object CircleSealAudienceResolver {

    fun resolve(
        entry: DeviceExchangeAccountEntry,
        devices: List<SftpRendezvousDevice>,
        circleState: CircleMembershipState,
        retainedPeers: Map<String, String>,
        strictSealing: ExchangeSealing,
        allowRetainedPeers: Boolean,
        scopeBytes: ByteArray,
    ): CircleSealAudience {
        if (circleState.mode != CircleMode.PERSONAL) {
            return CircleSealAudience(
                self = strictSealing.self,
                recipients = strictSealing.recipients,
                recipientsKey = E2eRecipients.keyOf(strictSealing.self, strictSealing.recipients),
                updatedRetainedPeers = null,
            )
        }
        val self = strictSealing.self
        val identity = circleState.identity
        return if (self == null || identity == null) {
            val emptyKey = circleRecipientsKey(identity?.circleId, identity?.epoch, self, emptyList())
            CircleSealAudience(self, emptyList(), emptyKey, null)
        } else {
            resolvePersonal(
                PersonalAudienceSpec(
                    selfId = entry.deviceId,
                    self = self,
                    identity = identity,
                    devices = devices,
                    circleState = circleState,
                    retainedPeers = retainedPeers,
                    allowRetainedPeers = allowRetainedPeers,
                    scopeBytes = scopeBytes,
                ),
            )
        }
    }

    private data class PersonalAudienceSpec(
        val selfId: String,
        val self: com.sza.fastmediasorter.data.security.e2e.E2eSelf,
        val identity: com.sza.core.exchange.circle.CircleIdentity,
        val devices: List<SftpRendezvousDevice>,
        val circleState: CircleMembershipState,
        val retainedPeers: Map<String, String>,
        val allowRetainedPeers: Boolean,
        val scopeBytes: ByteArray,
    )

    private fun resolvePersonal(spec: PersonalAudienceSpec): CircleSealAudience {
        val candidates = mutableListOf<Pair<SftpRendezvousDevice, E2eRecipient>>()
        val seenIds = mutableSetOf<String>()
        collectVerifiedMembers(spec, candidates, seenIds)
        val nextRetained = collectRetainedPeers(spec, candidates, seenIds)
        val recipients = candidates
            .sortedByDescending { (device, _) -> device.updatedAtMs }
            .take(E2eSealedBox.MAX_RECIPIENTS)
            .map { (_, recipient) -> recipient }
        val key = circleRecipientsKey(spec.identity.circleId, spec.identity.epoch, spec.self, recipients)
        return CircleSealAudience(spec.self, recipients, key, nextRetained.takeIf { it != spec.retainedPeers })
    }

    private fun collectVerifiedMembers(
        spec: PersonalAudienceSpec,
        candidates: MutableList<Pair<SftpRendezvousDevice, E2eRecipient>>,
        seenIds: MutableSet<String>,
    ) {
        spec.devices
            .asSequence()
            .filter { it.deviceId != spec.selfId && it.deviceId !in spec.circleState.removedDeviceIds }
            .filter { device ->
                val pinned = spec.circleState.trusted[device.deviceId]
                pinned == null || pinned == device.e2eKem
            }
            .filter { device ->
                CircleCrypto.isMember(
                    identity = spec.identity,
                    scope = spec.scopeBytes,
                    deviceId = device.deviceId,
                    kem = device.e2eKem,
                    capabilities = device.capabilities,
                    record = device.circle,
                )
            }
            .forEach { device ->
                val decoded = device.e2eKem?.let(E2eDeviceKey::decodeKem)
                if (decoded != null && seenIds.add(device.deviceId)) {
                    candidates += device to E2eRecipient(device.deviceId, decoded)
                }
            }
    }

    private fun collectRetainedPeers(
        spec: PersonalAudienceSpec,
        candidates: MutableList<Pair<SftpRendezvousDevice, E2eRecipient>>,
        seenIds: MutableSet<String>,
    ): Map<String, String> {
        val byId = spec.devices.associateBy(SftpRendezvousDevice::deviceId)
        val nextRetained = spec.retainedPeers.toMutableMap()
        for ((peerId, storedKem) in spec.retainedPeers) {
            val device = byId[peerId]
            val stoppedCounting = peerId == spec.selfId ||
                peerId in spec.circleState.removedDeviceIds ||
                device == null ||
                SftpRendezvousDevice.CAPABILITY_CIRCLE_V1 in device.capabilities ||
                device.e2eKem != storedKem
            if (stoppedCounting) {
                nextRetained.remove(peerId)
            } else if (spec.allowRetainedPeers && SftpRendezvousDevice.CAPABILITY_E2E_V1 in device.capabilities) {
                val decoded = E2eDeviceKey.decodeKem(storedKem)
                if (decoded != null && seenIds.add(peerId)) {
                    candidates += device to E2eRecipient(peerId, decoded)
                }
            }
        }
        return nextRetained
    }

    /**
     * Captures the initial `JG`/`JH` retained-peer set at the moment a device switches to `personal` mode:
     * all currently pinned same-account devices that do NOT declare `circle-v1`.
     */
    fun captureRetainedPeers(
        selfDeviceId: String,
        devices: List<SftpRendezvousDevice>,
        trustedKeys: Map<String, String>,
    ): Map<String, String> = devices
        .filter { device ->
            device.deviceId != selfDeviceId &&
                SftpRendezvousDevice.CAPABILITY_CIRCLE_V1 !in device.capabilities &&
                SftpRendezvousDevice.CAPABILITY_E2E_V1 in device.capabilities &&
                device.e2eKem != null &&
                trustedKeys[device.deviceId] == device.e2eKem
        }
        .associate { device -> device.deviceId to requireNotNull(device.e2eKem) }

    private fun circleRecipientsKey(
        circleId: String?,
        epoch: Long?,
        self: E2eSelf?,
        recipients: List<E2eRecipient>,
    ): String {
        val base = E2eRecipients.keyOf(self, recipients)
        return "circle:${circleId.orEmpty()}:${epoch ?: 0L}|$base"
    }
}
