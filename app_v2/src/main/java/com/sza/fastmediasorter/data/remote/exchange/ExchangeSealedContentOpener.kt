package com.sza.fastmediasorter.data.remote.exchange

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sza.core.exchange.circle.CircleMode
import com.sza.fastmediasorter.data.repository.ExchangeE2eRepository
import com.sza.fastmediasorter.data.security.e2e.E2eBroadcastSeals
import com.sza.fastmediasorter.data.security.e2e.E2eBytes
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.data.security.e2e.E2eOpenFailure
import com.sza.fastmediasorter.data.security.e2e.E2eOpenResult
import com.sza.fastmediasorter.data.security.e2e.E2eSealedBox
import com.sza.fastmediasorter.data.security.e2e.E2eSelf
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeSealIssue
import com.sza.fastmediasorter.domain.model.SftpPairingPayload
import com.sza.fastmediasorter.domain.model.SftpRendezvousBroadcast
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.SftpRendezvousResource
import com.sza.fastmediasorter.utils.SshFingerprintNormalizer
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Opens what an entry's server delivered sealed (contract DEVICE-EXCHANGE section 27), so every later step - the
 * listing, the attach, the tunnel - works on the opened access exactly as it did on a clear one. Content the
 * server delivered in clear is dropped: a conforming client has no clear fallback through the server (item DP).
 * The Drive channel never passes here (item DO).
 *
 * In `personal` mode (`circle-v1`, DEVICE-EXCHANGE 1.43-1.47 items IS-IY, JG-JH), own-account records are
 * accepted only from verified current-epoch circle members (valid `circle.tag`, matching pinned key) or active
 * pre-link retained peers (`JG`/`JH`); unverified, revoked, key-changed, wrong-epoch, and server-injected peers
 * are ignored.
 */
@Singleton
class ExchangeSealedContentOpener {

    private val e2e: ExchangeE2eRepository
    private val circleStore: DeviceExchangeCircleStore?
    private val circleMembership: CircleMembershipManager?

    @Inject
    constructor(
        e2e: ExchangeE2eRepository,
        circleStore: DeviceExchangeCircleStore,
        circleMembership: CircleMembershipManager,
    ) {
        this.e2e = e2e
        this.circleStore = circleStore
        this.circleMembership = circleMembership
    }

    internal constructor(e2e: ExchangeE2eRepository) {
        this.e2e = e2e
        this.circleStore = null
        this.circleMembership = null
    }

    // The last outcome logged per entry and broadcast, so a re-opened directory does not repeat itself.
    private val reported = HashMap<String, String>()

    suspend fun open(entry: DeviceExchangeAccountEntry, directory: DeviceExchangeDirectory): DeviceExchangeDirectory {
        val baseSealing = e2e.sealing(entry, directory.devices)
        val sealing = enrichCircle(entry, directory.devices, baseSealing)
        val grants = GrantTrust(e2e.grantSenders(entry))
        // Item DJ: a granted record whose box is the registering one is not listed until its replacing box arrives;
        // a device with no key of its own still lists it, so it can show why nothing will open.
        val registering = { grantId: String?, box: String? ->
            sealing.self != null && grantId != null &&
                E2eSealedBox.addressesNobody(box?.let { runCatching { JsonParser.parseString(it) }.getOrNull() })
        }
        val acceptedOwnRecord = { grantId: String?, deviceId: String ->
            !sealing.isPersonalMode ||
                grantId != null ||
                deviceId == entry.deviceId ||
                sealing.isPersonalPeerAccepted(deviceId)
        }
        val visibleBroadcasts = directory.broadcasts.filter { acceptedOwnRecord(it.grantId, it.deviceId) }
        val (hidden, shown) = visibleBroadcasts.partition { registering(it.grantId, it.sealed) }
        val openings = shown.map { opening(sealing, it, grants) }
        val opened = directory.copy(
            resources = directory.resources
                .filter { acceptedOwnRecord(it.grantId, it.deviceId) }
                .filterNot { registering(it.grantId, it.sealedAccess) }
                .map { openAccess(sealing, it, grants) },
            broadcasts = openings.map { it.record },
        )
        val outcomes = hidden.map { it to OUTCOME_HIDDEN_REGISTERING } + openings.map { it.source to it.outcome }
        reportBroadcasts(entry, outcomes)
        e2e.learnGrantSenders(entry, grants.learned)
        return opened
    }

    private suspend fun enrichCircle(
        entry: DeviceExchangeAccountEntry,
        devices: List<SftpRendezvousDevice>,
        base: ExchangeSealing,
    ): ExchangeSealing {
        val store = circleStore
        val membership = circleMembership
        val state = if (store != null && membership != null) store.state(entry.deviceId) else null
        val personal = state != null && state.mode == CircleMode.PERSONAL
        return if (personal && store != null && membership != null) {
            classifyCircleDevices(entry, devices, base, store, membership, requireNotNull(state))
        } else {
            base
        }
    }

    private suspend fun classifyCircleDevices(
        entry: DeviceExchangeAccountEntry,
        devices: List<SftpRendezvousDevice>,
        base: ExchangeSealing,
        store: DeviceExchangeCircleStore,
        membership: CircleMembershipManager,
        state: com.sza.core.exchange.circle.CircleMembershipState,
    ): ExchangeSealing {
        val retainedMap = store.retainedPeers(entry.deviceId)
        val scope = membership.serverScope(entry)
        val verified = LinkedHashSet<String>()
        val retained = LinkedHashSet<String>()
        val rejected = LinkedHashSet<String>(state.removedDeviceIds)
        devices.filter { it.deviceId != entry.deviceId }.forEach { device ->
            val outcome = classifyPeer(device, base, membership, state, retainedMap, scope)
            when (outcome) {
                PeerClass.VERIFIED -> verified += device.deviceId
                PeerClass.RETAINED -> retained += device.deviceId
                PeerClass.REJECTED -> rejected += device.deviceId
            }
        }
        return base.copyWithCircle(
            circleMode = CircleMode.PERSONAL,
            verifiedCircleMembers = verified,
            rejectedCircleMembers = rejected,
            retainedPeers = retained,
        )
    }

    private enum class PeerClass { VERIFIED, RETAINED, REJECTED }

    private fun classifyPeer(
        device: SftpRendezvousDevice,
        base: ExchangeSealing,
        membership: CircleMembershipManager,
        state: com.sza.core.exchange.circle.CircleMembershipState,
        retainedMap: Map<String, String>,
        scope: ByteArray,
    ): PeerClass {
        val kemBytes = device.e2eKem?.let(E2eDeviceKey::decodeKem)
        val pinnedMismatch = state.trusted[device.deviceId]?.let { it != device.e2eKem } == true
        val keyChanged = pinnedMismatch || (kemBytes != null && base.knowsOtherKey(device.deviceId, kemBytes))
        val trusted = kemBytes != null && base.trusts(device.deviceId, kemBytes)
        val retainedActive = trusted &&
            device.e2eKem == retainedMap[device.deviceId] &&
            SftpRendezvousDevice.CAPABILITY_CIRCLE_V1 !in device.capabilities
        return when {
            device.deviceId in state.removedDeviceIds || keyChanged -> PeerClass.REJECTED
            trusted && membership.isVerifiedMember(state, device, scope) -> PeerClass.VERIFIED
            retainedActive -> PeerClass.RETAINED
            else -> PeerClass.REJECTED
        }
    }

    // Every pass re-opens the whole directory, so a record logs again only when its outcome changed or it left the
    // directory and came back; an unchanged directory stays silent. S4441: the joint run needs one reason per record.
    private fun reportBroadcasts(
        entry: DeviceExchangeAccountEntry,
        outcomes: List<Pair<SftpRendezvousBroadcast, String>>,
    ) {
        val scope = entry.identity + KEY_SEPARATOR
        val fresh = synchronized(reported) {
            val current = outcomes.mapTo(HashSet()) { scope + it.first.broadcastId }
            reported.keys.removeAll { it.startsWith(scope) && it !in current }
            outcomes.filter { (record, outcome) -> reported.put(scope + record.broadcastId, outcome) != outcome }
        }
        fresh.forEach { (record, outcome) ->
            ExchangeBroadcastDiagnostics.logOutcome(record, outcome, outcome !in QUIET_OUTCOMES)
        }
    }

    /** A broadcast offered by `cast` (7.8), opened with the keys this device already trusts. */
    suspend fun openCast(entry: DeviceExchangeAccountEntry, record: SftpRendezvousBroadcast): SftpRendezvousBroadcast =
        openBroadcast(e2e.trustedSealing(entry), record)

    /**
     * Item DK: the record's box is opened and its keys are written into the endpoints' `seal`, so the descriptor
     * from here on is the one a person would have handed over - every later step reads the keys from there. A box
     * that does not open leaves the sealed endpoints keyless, and a keyless sealed endpoint is never played.
     */
    internal fun openBroadcast(
        sealing: ExchangeSealing,
        record: SftpRendezvousBroadcast,
        grants: GrantTrust = GrantTrust(emptyMap()),
    ): SftpRendezvousBroadcast = opening(sealing, record, grants).record

    /** A broadcast as the server delivered it ([source]), as it stands once opened ([record]), and how it went. */
    internal class BroadcastOpening(
        val source: SftpRendezvousBroadcast,
        val record: SftpRendezvousBroadcast,
        val outcome: String,
    )

    internal fun opening(
        sealing: ExchangeSealing,
        record: SftpRendezvousBroadcast,
        grants: GrantTrust = GrantTrust(emptyMap()),
    ): BroadcastOpening {
        val box = record.sealed?.let { runCatching { JsonParser.parseString(it) }.getOrNull() }
        val self = sealing.self
        val grantId = record.grantId
        // Item DJ: a granted broadcast's box is the grant's, opened with the first sender key of that grant.
        val result = when {
            box == null || self == null -> null
            grantId != null -> E2eSealedBox.open(box, E2eSealedBox.grantContext(grantId), self) { _, fromKey ->
                grants.knows(grantId, fromKey) != false
            }
            else -> E2eSealedBox.open(box, E2eSealedBox.broadcastContext(record.broadcastId), self) { from, fromKey ->
                trustsPeerSender(sealing, record.deviceId, from, fromKey)
            }
        }
        val opened = result as? E2eOpenResult.Opened
        if (grantId != null) opened?.let { grants.learn(grantId, it.fromKey) }
        val issue = brokenBoxIssue(record, opened, result, keyless = self == null)
        val descriptor = runCatching { JsonParser.parseString(record.descriptorJson).asJsonObject }.getOrNull()
        val unsealed = if (descriptor == null) {
            record.copy(sealed = null, sealIssue = issue)
        } else {
            E2eBroadcastSeals.withKeys(descriptor, opened?.payload)
            // Item BF: the pair rides on the opened descriptor, in memory only, so the broadcast asks nothing - the
            // own pair for an own broadcast, the grant's pair for a guest (BD).
            opened?.payload?.get(E2eBroadcastSeals.KEY_CREDENTIALS)?.takeIf { it.isJsonObject }
                ?.let { descriptor.add(E2eBroadcastSeals.KEY_CREDENTIALS, withUser(it.asJsonObject)) }
            record.copy(descriptorJson = descriptor.toString(), sealed = null, sealIssue = issue)
        }
        return BroadcastOpening(record, unsealed, outcomeOf(record.sealed != null, self, result))
    }

    // 1.11 item EI: a writer spells the pair `user`, and `vectors/e2e-v1.json` carries `username`, so a reader takes
    // `username` only when `user` is absent.
    private fun withUser(pair: JsonObject): JsonObject {
        val legacy = pair.get(KEY_USERNAME)?.takeIf { it.isJsonPrimitive && !pair.has(KEY_USER) }
        return legacy?.let { pair.deepCopy().apply { add(KEY_USER, it) } } ?: pair
    }

    // A granted record always names its reason (item DJ). An own-account record names one only when it came sealed
    // and the box did not open (item CI), so a record delivered without a box stays as it was.
    private fun brokenBoxIssue(
        record: SftpRendezvousBroadcast,
        opened: E2eOpenResult.Opened?,
        result: E2eOpenResult?,
        keyless: Boolean,
    ): ExchangeSealIssue? = when {
        opened != null -> null
        record.grantId != null -> grantIssue(result)
        record.sealed == null -> null
        keyless -> ExchangeSealIssue.E2E_MISSING
        else -> ExchangeSealIssue.SEALED_FAILED
    }

    private fun outcomeOf(hasBox: Boolean, self: E2eSelf?, result: E2eOpenResult?): String = when {
        !hasBox -> OUTCOME_NO_BOX
        self == null -> OUTCOME_NO_KEY
        result is E2eOpenResult.Opened -> OUTCOME_OPENED
        result is E2eOpenResult.Failed -> failureOutcome(result.reason)
        else -> OUTCOME_FAILED_PREFIX + E2eOpenFailure.MALFORMED.name.lowercase()
    }

    private fun failureOutcome(reason: E2eOpenFailure): String = when (reason) {
        E2eOpenFailure.NO_ENTRY -> OUTCOME_NOT_ADDRESSED
        E2eOpenFailure.UNTRUSTED_SENDER -> OUTCOME_UNTRUSTED_SENDER
        else -> OUTCOME_FAILED_PREFIX + reason.name.lowercase()
    }

    private fun grantIssue(result: E2eOpenResult?): ExchangeSealIssue =
        if (result == E2eOpenResult.Failed(E2eOpenFailure.UNTRUSTED_SENDER)) {
            ExchangeSealIssue.KEY_CHANGED
        } else {
            ExchangeSealIssue.SEALED_FAILED
        }

    /**
     * The first sender key of each grant a guest has seen (27 item DJ). [learned] collects the keys of boxes that
     * opened for the first time, kept only after the whole directory was read.
     */
    internal class GrantTrust(private val held: Map<String, String>) {
        val learned = mutableMapOf<String, String>()

        fun knows(grantId: String, fromKey: ByteArray): Boolean? =
            (held[grantId] ?: learned[grantId])?.let { it == E2eBytes.b64url(fromKey) }

        fun learn(grantId: String, fromKey: ByteArray) {
            if (held[grantId] == null) learned.putIfAbsent(grantId, E2eBytes.b64url(fromKey))
        }
    }

    internal fun openAccess(
        sealing: ExchangeSealing,
        resource: SftpRendezvousResource,
        grants: GrantTrust = GrantTrust(emptyMap()),
    ): SftpRendezvousResource {
        val box = resource.sealedAccess
        val self = sealing.self
        val grantId = resource.grantId
        if (grantId == null && sealing.isPersonalMode && !sealing.isPersonalPeerAccepted(resource.deviceId)) {
            return resource.unusable(ExchangeSealIssue.SEALED_FAILED)
        }
        return when {
            box != null && self != null && grantId != null -> openedGrant(self, resource, box, grantId, grants)
            box != null && self != null -> opened(sealing, resource, box)
            box != null -> resource.unusable(ExchangeSealIssue.E2E_MISSING)
            // Item FB: a reader that holds a key and is listed with it knows the missing key is the producer's.
            resource.descriptor != null && self != null && sealing.selfListed ->
                resource.unusable(ExchangeSealIssue.E2E_MISSING_PEER)
            resource.descriptor != null -> resource.unusable(ExchangeSealIssue.E2E_MISSING)
            else -> resource.copy(circleVerified = false)
        }
    }

    // Item DJ: the guest trusts the first sender key of a grant; the payload is `{access}`.
    private fun openedGrant(
        self: E2eSelf,
        resource: SftpRendezvousResource,
        box: String,
        grantId: String,
        grants: GrantTrust,
    ): SftpRendezvousResource {
        val result = E2eSealedBox.open(
            runCatching { JsonParser.parseString(box) }.getOrNull(),
            E2eSealedBox.grantContext(grantId),
            self,
        ) { _, fromKey -> grants.knows(grantId, fromKey) != false }
        val opened = result as? E2eOpenResult.Opened
        opened?.let { grants.learn(grantId, it.fromKey) }
        val access = opened?.payload?.get(KEY_ACCESS)?.takeIf { it.isJsonObject }?.asJsonObject
        return when {
            access != null -> withAccess(resource, access)
            result == E2eOpenResult.Failed(E2eOpenFailure.UNTRUSTED_SENDER) ->
                resource.unusable(ExchangeSealIssue.KEY_CHANGED)
            else -> resource.unusable(
                ExchangeSealIssue.SEALED_FAILED,
                notAddressed = result == E2eOpenResult.Failed(E2eOpenFailure.NO_ENTRY),
            )
        }
    }

    private fun opened(
        sealing: ExchangeSealing,
        resource: SftpRendezvousResource,
        box: String,
    ): SftpRendezvousResource {
        val result = E2eSealedBox.open(
            runCatching { JsonParser.parseString(box) }.getOrNull(),
            E2eSealedBox.accessContext(resource.resourceId),
            requireNotNull(sealing.self),
        ) { from, fromKey -> trustsPeerSender(sealing, resource.deviceId, from, fromKey) }
        val payload = (result as? E2eOpenResult.Opened)?.payload
        return if (payload == null) {
            val failure = (result as? E2eOpenResult.Failed)?.reason
            Timber.w("Exchange sealed access did not open (%s)", failure)
            resource.unusable(ExchangeSealIssue.SEALED_FAILED, notAddressed = failure == E2eOpenFailure.NO_ENTRY)
        } else {
            withAccess(resource, payload, circleVerified = sealing.isVerifiedCircleMember(resource.deviceId))
        }
    }

    private fun trustsPeerSender(
        sealing: ExchangeSealing,
        recordDeviceId: String,
        from: String,
        fromKey: ByteArray,
    ): Boolean = sealing.trusts(from, fromKey) &&
        (!sealing.isPersonalMode || (from == recordDeviceId && sealing.isPersonalPeerAccepted(from)))

    private fun withAccess(
        resource: SftpRendezvousResource,
        access: JsonObject,
        circleVerified: Boolean = false,
    ): SftpRendezvousResource {
        val descriptor = access.get(KEY_DESCRIPTOR)?.takeIf { it.isJsonPrimitive }?.asString
        val root = access.get(KEY_ROOT)?.takeIf { it.isJsonPrimitive }?.asString
        return when {
            descriptor == null -> {
                Timber.w("Exchange sealed access opened without a descriptor; not used")
                resource.unusable(ExchangeSealIssue.SEALED_FAILED)
            }
            !sameHostKey(resource, descriptor) -> {
                Timber.w("Exchange sealed access names another host key than its record; not used")
                resource.unusable(ExchangeSealIssue.SEALED_FAILED)
            }
            else -> resource.copy(
                descriptor = descriptor,
                root = root,
                sealedAccess = null,
                sealNotAddressed = false,
                circleVerified = circleVerified,
            )
        }
    }

    // Item DI: the record's open fingerprint is the resource's identity for merging; a record whose opened
    // descriptor names another key is neither merged nor attached.
    private fun sameHostKey(resource: SftpRendezvousResource, descriptor: String): Boolean {
        val opened = SshFingerprintNormalizer.canonical(SftpPairingPayload.decode(descriptor)?.hostKeyFingerprint)
        val listed = resource.hostKeyFingerprint?.let(SshFingerprintNormalizer::canonical)
        return opened == null || listed == null || listed == opened
    }

    private fun SftpRendezvousResource.unusable(issue: ExchangeSealIssue, notAddressed: Boolean = false) = copy(
        descriptor = null,
        root = null,
        sealedAccess = null,
        sealIssue = issue,
        sealNotAddressed = notAddressed,
        circleVerified = false,
    )

    private companion object {
        const val KEY_USER = "user"
        const val KEY_USERNAME = "username"
        const val KEY_ACCESS = "access"
        const val KEY_DESCRIPTOR = "descriptor"
        const val KEY_ROOT = "root"
        const val KEY_SEPARATOR = '|'

        const val OUTCOME_OPENED = "opened"
        const val OUTCOME_NO_BOX = "no-box"
        const val OUTCOME_NO_KEY = "no-device-key"
        const val OUTCOME_NOT_ADDRESSED = "not-addressed"
        const val OUTCOME_UNTRUSTED_SENDER = "untrusted-sender"
        const val OUTCOME_FAILED_PREFIX = "failed-"
        const val OUTCOME_HIDDEN_REGISTERING = "hidden-registering-box"

        // Outcomes that need no attention: the box opened, there was none, or the hiding is item DJ working.
        val QUIET_OUTCOMES = setOf(OUTCOME_OPENED, OUTCOME_NO_BOX, OUTCOME_HIDDEN_REGISTERING)
    }
}
