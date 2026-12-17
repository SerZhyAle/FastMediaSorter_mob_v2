package com.sza.fastmediasorter.data.remote.exchange

import com.sza.fastmediasorter.data.security.e2e.E2eBytes
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.data.security.e2e.E2eRecipient
import com.sza.fastmediasorter.data.security.e2e.E2eRecipients
import com.sza.fastmediasorter.data.security.e2e.E2eSelf
import com.sza.fastmediasorter.domain.model.ExchangeSealState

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
) {
    fun productOf(deviceId: String): String? = products[deviceId]

    /** The opening check of item DH: [fromKey] is the key this device trusts for [from]. */
    fun trusts(from: String, fromKey: ByteArray): Boolean = E2eRecipients.trusts(trusted, from, fromKey)

    /** A key is kept for [from] and it is not [fromKey]: the `key-changed` case, never a first sight (item DR). */
    fun knowsOtherKey(from: String, fromKey: ByteArray): Boolean =
        trusted[from]?.let(E2eDeviceKey::decodeKem)?.let { !E2eBytes.constantTimeEquals(it, fromKey) } == true
}
