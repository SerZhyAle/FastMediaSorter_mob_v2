package com.sza.fastmediasorter.data.remote.exchange

import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.core.exchange.directory.DeviceExchangeCircleRecord
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice

/** Verdict for one peer evaluated under `DEVICE-EXCHANGE` 1.63 section 82 item `KD`. */
enum class CircleHealVerdict {
    HEAL,
    REFUSE_PENDING_EVICTION,
    REFUSE_KEY_CHANGED,
    REFUSE_EPOCH_NOT_LOCAL,
    REFUSE_BAD_TAG,
    REFUSE_UNQUALIFIED,
}

/** Evaluation outcome carrying the wire/diagnostic reason token of section 82 item `KD`. */
data class CircleHealEvaluation(
    val verdict: CircleHealVerdict,
    val reason: String,
)

/** Result of evaluating all removed peers present in a directory snapshot. */
data class CircleHealResult(
    val state: CircleMembershipState,
    val healedPeers: Map<String, String>,
)

/**
 * Pure Rule 2 evaluator (`DEVICE-EXCHANGE` 1.63 section 82 item `KD`):
 * heals a peer currently listed in `removedDeviceIds` during directory refresh ONLY when ALL four hold:
 * 1. Not in local-only `pendingEvictionDeviceIds` (tie-breaker rotation still pending).
 * 2. Declares `e2e-v1` and `circle-v1`, carries a valid 65-byte P-256 `e2eKey`, and is not `key-changed`.
 * 3. Carries `circle.v == 1`, `circle.id == localCircleId`, and `circle.epoch == localEpoch` (STRICTLY `localEpoch`).
 * 4. Constant-time `HMAC-SHA256(localCircleSecret, M)` matches `circle.tag`.
 */
object CircleDirectoryHealing {

    const val REASON_HEALED = "tag-verified-local-epoch"
    const val REASON_NOT_REMOVED = "not-removed"
    const val REASON_PENDING_EVICTION = "pending-eviction"
    const val REASON_MISSING_CAPABILITIES_OR_KEY = "missing-capabilities-or-key"
    const val REASON_KEY_CHANGED = "key-changed"
    const val REASON_EPOCH_NOT_LOCAL = "epoch-not-local"
    const val REASON_BAD_TAG = "bad-tag"

    @Suppress("LongParameterList")
    fun evaluatePeer(
        state: CircleMembershipState,
        peer: SftpRendezvousDevice,
        scopeBytes: ByteArray,
        selfDeviceId: String,
        pendingEvictionDeviceIds: Set<String>,
        pinnedTrustKeys: Map<String, String>,
    ): CircleHealEvaluation {
        val identity = state.identity?.takeIf { state.mode == CircleMode.PERSONAL }
        val kem = peer.e2eKem
        val record = peer.circle
        return when {
            identity == null || peer.deviceId == selfDeviceId || peer.deviceId !in state.removedDeviceIds ->
                CircleHealEvaluation(CircleHealVerdict.REFUSE_UNQUALIFIED, REASON_NOT_REMOVED)
            peer.deviceId in pendingEvictionDeviceIds ->
                CircleHealEvaluation(CircleHealVerdict.REFUSE_PENDING_EVICTION, REASON_PENDING_EVICTION)
            !hasRequiredCapabilitiesAndKey(peer, kem) ->
                CircleHealEvaluation(CircleHealVerdict.REFUSE_UNQUALIFIED, REASON_MISSING_CAPABILITIES_OR_KEY)
            isKeyChanged(peer.deviceId, requireNotNull(kem), pinnedTrustKeys, state.trusted) ->
                CircleHealEvaluation(CircleHealVerdict.REFUSE_KEY_CHANGED, REASON_KEY_CHANGED)
            record == null ||
                record.version != DeviceExchangeCircleRecord.VERSION ||
                record.id != identity.circleId ||
                record.epoch != identity.epoch ->
                CircleHealEvaluation(CircleHealVerdict.REFUSE_EPOCH_NOT_LOCAL, REASON_EPOCH_NOT_LOCAL)
            !CircleCrypto.isMember(
                identity = identity,
                scope = scopeBytes,
                deviceId = peer.deviceId,
                kem = kem,
                capabilities = peer.capabilities,
                record = record,
            ) -> CircleHealEvaluation(CircleHealVerdict.REFUSE_BAD_TAG, REASON_BAD_TAG)
            else -> CircleHealEvaluation(CircleHealVerdict.HEAL, REASON_HEALED)
        }
    }

    @Suppress("LongParameterList")
    fun healRemovedPeers(
        state: CircleMembershipState,
        directory: List<SftpRendezvousDevice>,
        scopeBytes: ByteArray,
        selfDeviceId: String,
        pendingEvictionDeviceIds: Set<String>,
        pinnedTrustKeys: Map<String, String>,
    ): CircleHealResult {
        val eligible = state.mode == CircleMode.PERSONAL &&
            state.identity != null &&
            state.removedDeviceIds.isNotEmpty()
        val healed = if (eligible) {
            collectHealedPeers(state, directory, scopeBytes, selfDeviceId, pendingEvictionDeviceIds, pinnedTrustKeys)
        } else {
            emptyMap()
        }
        return if (healed.isEmpty()) {
            CircleHealResult(state, emptyMap())
        } else {
            CircleHealResult(
                state = CircleMembershipState.restore(
                    mode = state.mode,
                    identity = state.identity,
                    trusted = state.trusted + healed,
                    removedDeviceIds = state.removedDeviceIds - healed.keys,
                    epochRemovals = state.epochRemovals - healed.keys,
                    rejectedBoxIds = state.rejectedBoxIds,
                    previousIdentity = state.previousIdentity,
                ),
                healedPeers = healed,
            )
        }
    }

    @Suppress("LongParameterList")
    private fun collectHealedPeers(
        state: CircleMembershipState,
        directory: List<SftpRendezvousDevice>,
        scopeBytes: ByteArray,
        selfDeviceId: String,
        pendingEvictionDeviceIds: Set<String>,
        pinnedTrustKeys: Map<String, String>,
    ): Map<String, String> {
        val healed = LinkedHashMap<String, String>()
        for (peer in directory) {
            if (peer.deviceId !in state.removedDeviceIds) continue
            val evaluation = evaluatePeer(
                state = state,
                peer = peer,
                scopeBytes = scopeBytes,
                selfDeviceId = selfDeviceId,
                pendingEvictionDeviceIds = pendingEvictionDeviceIds,
                pinnedTrustKeys = pinnedTrustKeys,
            )
            if (evaluation.verdict == CircleHealVerdict.HEAL) {
                healed[peer.deviceId] = requireNotNull(peer.e2eKem)
            }
        }
        return healed
    }

    private fun hasRequiredCapabilitiesAndKey(peer: SftpRendezvousDevice, kem: String?): Boolean =
        SftpRendezvousDevice.CAPABILITY_E2E_V1 in peer.capabilities &&
            SftpRendezvousDevice.CAPABILITY_CIRCLE_V1 in peer.capabilities &&
            kem != null &&
            CircleCrypto.decodeKem(kem) != null

    private fun isKeyChanged(
        deviceId: String,
        kem: String,
        pinnedTrustKeys: Map<String, String>,
        circleTrustedKeys: Map<String, String>,
    ): Boolean {
        val trustPin = pinnedTrustKeys[deviceId]
        val circlePin = circleTrustedKeys[deviceId]
        return (trustPin != null && trustPin != kem) || (circlePin != null && circlePin != kem)
    }
}
