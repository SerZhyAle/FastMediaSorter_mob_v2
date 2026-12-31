package com.sza.fastmediasorter.data.remote.exchange

import com.sza.core.exchange.circle.CircleMode
import com.sza.fastmediasorter.data.security.e2e.E2eBytes
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.data.security.e2e.E2eRecipient
import com.sza.fastmediasorter.data.security.e2e.E2eRecipients
import com.sza.fastmediasorter.data.security.e2e.E2eSelf
import com.sza.fastmediasorter.domain.model.ExchangeSealState

/** Circle-v1 membership state carried alongside an [ExchangeSealing] instance. */
data class ExchangeCircleContext(
    /** Target access mode for `circle-v1` evaluation (REMOTE-CONTROL 0.29 rule 32). */
    val mode: CircleMode = CircleMode.STRICT,
    /** Device ids verified as current-epoch `circle-v1` members for this scope. */
    val verifiedMembers: Set<String> = emptySet(),
    /** Device ids explicitly rejected (revoked, key-changed, or invalid/wrong-epoch `circle-v1` record). */
    val rejectedMembers: Set<String> = emptySet(),
    /** Pre-link non-circle pinned peers retained for strict shares/broadcasts (DEVICE-EXCHANGE 1.46-1.47 JG/JH). */
    val retainedPeers: Set<String> = emptySet(),
)

/** Who a box of one entry goes to, and how each listed device stands (contract items DG and DR). */
class ExchangeSealing(
    /** This device as a sender and reader; null for an entry enrolled before 0.29, which seals nothing. */
    val self: E2eSelf?,
    val recipients: List<E2eRecipient>,
    val states: Map<String, ExchangeSealState>,
    private val trusted: Map<String, String>,
    /** This device's own record, as the server lists it, carries `e2eKem` (1.12 item FB). */
    val selfListed: Boolean = false,
    /** Program name (`product`) per device id, as the account's directory lists it. */
    private val products: Map<String, String> = emptyMap(),
    val circle: ExchangeCircleContext = ExchangeCircleContext(),
) {
    val circleMode: CircleMode get() = circle.mode
    val verifiedCircleMembers: Set<String> get() = circle.verifiedMembers
    val rejectedCircleMembers: Set<String> get() = circle.rejectedMembers
    val retainedPeers: Set<String> get() = circle.retainedPeers

    val isPersonalMode: Boolean get() = circle.mode == CircleMode.PERSONAL

    fun productOf(deviceId: String): String? = products[deviceId]

    /** True only in `personal` mode for a verified, non-rejected current-epoch circle member (P9). */
    fun isVerifiedCircleMember(deviceId: String): Boolean =
        circle.mode == CircleMode.PERSONAL &&
            deviceId in circle.verifiedMembers &&
            deviceId !in circle.rejectedMembers

    /** True in `personal` mode for an active pre-link retained peer without `circle-v1` (items JG/JH). */
    fun isRetainedPeer(deviceId: String): Boolean =
        circle.mode == CircleMode.PERSONAL &&
            deviceId in circle.retainedPeers &&
            deviceId !in circle.rejectedMembers

    /** True in `personal` mode when [deviceId] is either a verified circle member or an active retained peer. */
    fun isPersonalPeerAccepted(deviceId: String): Boolean =
        isVerifiedCircleMember(deviceId) || isRetainedPeer(deviceId)

    /** True in `personal` mode when [deviceId] is revoked, key-changed, or failed `circle-v1` verification. */
    fun isRejectedCircleMember(deviceId: String): Boolean =
        circle.mode == CircleMode.PERSONAL && deviceId in circle.rejectedMembers

    /** The opening check of item DH: [fromKey] is the key this device trusts for [from]. */
    fun trusts(from: String, fromKey: ByteArray): Boolean = E2eRecipients.trusts(trusted, from, fromKey)

    /** A key is kept for [from] and it is not [fromKey]: the `key-changed` case, never a first sight (item DR). */
    fun knowsOtherKey(from: String, fromKey: ByteArray): Boolean =
        trusted[from]?.let(E2eDeviceKey::decodeKem)?.let { !E2eBytes.constantTimeEquals(it, fromKey) } == true

    /** Returns a copy carrying `circle-v1` membership state while keeping the pinned [trusted] map intact. */
    fun copyWithCircle(
        products: Map<String, String> = this.products,
        circleMode: CircleMode = this.circleMode,
        verifiedCircleMembers: Set<String> = this.verifiedCircleMembers,
        rejectedCircleMembers: Set<String> = this.rejectedCircleMembers,
        retainedPeers: Set<String> = this.retainedPeers,
    ): ExchangeSealing = ExchangeSealing(
        self = self,
        recipients = recipients,
        states = states,
        trusted = trusted,
        selfListed = selfListed,
        products = products,
        circle = ExchangeCircleContext(
            mode = circleMode,
            verifiedMembers = verifiedCircleMembers,
            rejectedMembers = rejectedCircleMembers,
            retainedPeers = retainedPeers,
        ),
    )
}
