package com.sza.fastmediasorter.wear.data.wear

import android.content.Context
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.wearable.Wearable
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sza.core.exchange.android.WearExchangeHandoverAck
import com.sza.core.exchange.android.WearExchangeHandoverCodec
import com.sza.core.exchange.android.WearExchangeHandoverParseResult
import com.sza.core.exchange.android.WearExchangeHandoverPayload
import com.sza.core.exchange.android.WearExchangeHandoverReasons
import com.sza.core.exchange.circle.CircleHandover
import com.sza.core.exchange.circle.CircleJoinBox
import com.sza.core.exchange.circle.CircleJoined
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.core.exchange.e2e.E2eBytes
import com.sza.core.exchange.e2e.E2eSelf
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeAccountRepository
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeCircleCoordinator
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeCircleStore
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeE2eStore
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeEnrollResult
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeEntry
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeEntryStore
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeFailureClassifier
import com.sza.fastmediasorter.wear.data.exchange.WearExchangeJoin
import com.sza.fastmediasorter.wear.data.exchange.toCoreDeviceKey
import com.sza.fastmediasorter.wear.domain.model.WearExchangeMessage
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.tasks.await
import timber.log.Timber
import java.time.Instant
import java.time.format.DateTimeParseException
import javax.inject.Inject

/**
 * S4158 + FMSAND-6069: receives one-shot exchange entry handovers (via `com.sza.core.exchange.android`
 * [WearExchangeHandoverCodec]) and one-shot `circle-join:<linkId>` (`method: "watch"`) HPKE Auth boxes
 * from the paired phone over the Wear Data Layer.
 *
 * Nothing logged here names pairing codes, tokens, logins, addresses, or `circleSecret`
 * (DEVICE-EXCHANGE sections 7.9 and 67.3).
 */
class WearExchangeHandoverReceiver internal constructor(
    private val accounts: WearExchangeAccountRepository,
    private val entryStore: WearExchangeEntryStore,
    private val e2eStore: WearExchangeE2eStore,
    private val circleStore: WearExchangeCircleStore,
    private val circleCoordinator: WearExchangeCircleCoordinator,
    private val sendReply: suspend (nodeId: String, path: String, bytes: ByteArray) -> Unit,
) {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        accounts: WearExchangeAccountRepository,
        entryStore: WearExchangeEntryStore,
        e2eStore: WearExchangeE2eStore,
        circleStore: WearExchangeCircleStore,
        circleCoordinator: WearExchangeCircleCoordinator,
    ) : this(
        accounts = accounts,
        entryStore = entryStore,
        e2eStore = e2eStore,
        circleStore = circleStore,
        circleCoordinator = circleCoordinator,
        sendReply = { nodeId, path, bytes -> sendDataLayerReply(context, nodeId, path, bytes) },
    )

    suspend fun handleMessage(nodeId: String, path: String, data: ByteArray) {
        when (path) {
            WearDataLayerPaths.EXCHANGE_HANDOVER -> handle(nodeId, data)
            WearDataLayerPaths.EXCHANGE_CIRCLE_JOIN -> handleCircleJoin(nodeId, data)
        }
    }

    suspend fun handle(nodeId: String, data: ByteArray) {
        val ack = when (val parsed = WearExchangeHandoverCodec.parse(data)) {
            WearExchangeHandoverParseResult.Malformed -> refusal(requestId = "", WearExchangeHandoverReasons.MALFORMED)
            is WearExchangeHandoverParseResult.UnsupportedVersion -> unsupportedVersionRefusal(parsed)
            is WearExchangeHandoverParseResult.Parsed -> take(parsed.payload)
        }
        sendReply(nodeId, WearDataLayerPaths.EXCHANGE_HANDOVER_ACK, WearExchangeHandoverCodec.serializeAck(ack))
    }

    suspend fun handleCircleJoin(nodeId: String, data: ByteArray) {
        val ack = when (val parsed = WearCircleJoinCodec.parse(data)) {
            WearCircleJoinParseResult.Malformed ->
                circleRefusal(requestId = "", WearCircleJoinReasons.MALFORMED)
            is WearCircleJoinParseResult.UnsupportedVersion ->
                unsupportedCircleVersionRefusal(parsed)
            is WearCircleJoinParseResult.Parsed -> acceptCircleJoin(parsed.payload)
        }
        sendReply(nodeId, WearDataLayerPaths.EXCHANGE_CIRCLE_JOIN_ACK, WearCircleJoinCodec.serializeAck(ack))
    }

    /**
     * Verifies one incoming `circle-join:<linkId>` (`method: "watch"`) HPKE Auth box, persists
     * `(circleId, circleSecret, epoch)` in watch Keystore storage, sets mode to `PERSONAL`, and publishes
     * `circle-record-put` if the control stream is live.
     */
    internal suspend fun acceptCircleJoin(payload: WearCircleJoinPayload): WearCircleJoinAck {
        val entry = entryStore.all().firstOrNull { it.deviceId == payload.watchDeviceId }
        val watchKey = entry?.let { e2eStore.existing(it.deviceId) }
        val box = runCatching { JsonParser.parseString(payload.boxJson) }
            .getOrNull()?.takeIf(JsonElement::isJsonObject)?.asJsonObject
        return when {
            entry == null -> circleRefusal(payload.requestId, WearCircleJoinReasons.ENTRY_NOT_FOUND)
            watchKey == null -> circleRefusal(payload.requestId, WearCircleJoinReasons.VERIFICATION_FAILED)
            box == null -> circleRefusal(payload.requestId, WearCircleJoinReasons.MALFORMED)
            else -> applyVerifiedCircleJoin(
                payload = payload,
                entry = entry,
                self = E2eSelf(entry.deviceId, watchKey.toCoreDeviceKey()),
                box = box,
            )
        }
    }

    private suspend fun applyVerifiedCircleJoin(
        payload: WearCircleJoinPayload,
        entry: WearExchangeEntry,
        self: E2eSelf,
        box: JsonObject,
    ): WearCircleJoinAck {
        val currentTrusted = e2eStore.trusted(entry.deviceId)
        val currentState = circleStore.state(entry.deviceId)
        val pinnedPhoneKey = currentTrusted[payload.phoneDeviceId] ?: currentState.trusted[payload.phoneDeviceId]
        val keyChanged = pinnedPhoneKey != null && pinnedPhoneKey != payload.phoneE2eKem
        val joined = if (keyChanged) {
            Timber.w("Wear circle-join: phone key mismatch against pinned key")
            null
        } else {
            val expectedPhoneKey = pinnedPhoneKey ?: payload.phoneE2eKem
            CircleJoinBox.open(
                box = box,
                contextRef = payload.linkId,
                method = CircleJoinBox.METHOD_WATCH,
                self = self,
                trustsSender = { deviceId, publicKey ->
                    deviceId == payload.phoneDeviceId && E2eBytes.b64url(publicKey) == expectedPhoneKey
                },
                verifyProof = { _, proof -> proof == null },
            )
        }
        return when {
            keyChanged -> circleRefusal(payload.requestId, WearCircleJoinReasons.KEY_CHANGED)
            joined == null -> circleRefusal(payload.requestId, WearCircleJoinReasons.VERIFICATION_FAILED)
            else -> persistVerifiedCircleJoin(payload, entry, currentTrusted, currentState, joined)
        }
    }

    private suspend fun persistVerifiedCircleJoin(
        payload: WearCircleJoinPayload,
        entry: WearExchangeEntry,
        currentTrusted: Map<String, String>,
        currentState: CircleMembershipState,
        joined: CircleJoined,
    ): WearCircleJoinAck {
        val coreDirectory = circleCoordinator.directoryDevicesForHandover(entry)
            .map(WearExchangeCircleCoordinator::toCoreDeviceRecord)
        val selected = CircleHandover.selectBest(
            candidates = listOf(joined),
            selfId = entry.deviceId,
            directory = coreDirectory,
            currentIdentity = currentState.identity?.takeIf { currentState.mode == CircleMode.PERSONAL },
            removedDeviceIds = currentState.removedDeviceIds,
        )
        if (selected == null) {
            Timber.i(
                "Wear circle-join: rejected behind join box (link=%s)",
                WearCircleJoinCodec.hashLogId(payload.linkId),
            )
            return circleRefusal(payload.requestId, WearCircleJoinReasons.BEHIND)
        }
        val updatedTrusted = currentTrusted + (selected.senderDeviceId to selected.senderKem)
        e2eStore.saveTrusted(entry.deviceId, updatedTrusted)
        val linkedState = currentState.link(
            identity = selected.identity,
            members = mapOf(selected.senderDeviceId to selected.senderKem),
        )
        val saved = circleStore.save(entry.deviceId, linkedState)
        if (saved) {
            Timber.i(
                "Wear circle-join: linked at epoch %d (link=%s)",
                selected.identity.epoch,
                WearCircleJoinCodec.hashLogId(payload.linkId),
            )
            circleCoordinator.publishIfLive(entry)
        }
        return if (saved) {
            WearCircleJoinAck(requestId = payload.requestId, joined = true)
        } else {
            circleRefusal(payload.requestId, WearCircleJoinReasons.NOT_STORED)
        }
    }

    private suspend fun take(payload: WearExchangeHandoverPayload): WearExchangeHandoverAck =
        if (isExpired(payload.expiresAt, Instant.now())) {
            refusal(payload.requestId, WearExchangeHandoverReasons.CODE_EXPIRED)
        } else {
            val join = WearExchangeJoin(
                host = payload.host,
                port = payload.port,
                login = payload.login,
                pinnedCertificate = payload.pinnedCertificate,
                pairingCode = payload.pairingCode,
                pinnedKey = payload.pinnedKey?.takeIf { payload.pinnedCertificate != null },
            )
            acknowledge(payload.requestId, accounts.enroll(join))
        }

    private fun acknowledge(requestId: String, result: WearExchangeEnrollResult): WearExchangeHandoverAck =
        when (result) {
            is WearExchangeEnrollResult.Enrolled -> {
                Timber.i("Exchange hand-over: this watch enrolled")
                WearExchangeHandoverAck(requestId, enrolled = true, deviceId = result.deviceId, e2eKem = result.kem)
            }
            is WearExchangeEnrollResult.Refused -> refusal(requestId, result.reason)
            WearExchangeEnrollResult.CertificateUntrusted ->
                refusal(requestId, WearExchangeHandoverReasons.CERTIFICATE_UNTRUSTED)
            WearExchangeEnrollResult.CertificateChanged ->
                refusal(requestId, WearExchangeHandoverReasons.CERTIFICATE_CHANGED)
            is WearExchangeEnrollResult.Unreachable -> {
                val failure = WearExchangeFailureClassifier.of(result.cause)
                // The class only: a connect failure's message names the host.
                Timber.i(
                    "Exchange hand-over: server not reached, code=%s (%s)",
                    failure.code,
                    result.cause.javaClass.simpleName,
                )
                WearExchangeHandoverAck(requestId, enrolled = false, reason = unreachableReason(failure))
            }
        }

    // The answer lets the phone name the right step: a silent server and a failed handshake are not a dead host.
    private fun unreachableReason(failure: WearExchangeMessage): String = when (failure) {
        WearExchangeMessage.UNANSWERED -> WearExchangeHandoverReasons.UNANSWERED
        WearExchangeMessage.TLS_FAILED -> WearExchangeHandoverReasons.TLS_FAILED
        else -> WearExchangeHandoverReasons.UNREACHABLE
    }

    companion object {

        private suspend fun sendDataLayerReply(
            context: Context,
            nodeId: String,
            path: String,
            bytes: ByteArray,
        ) {
            if (nodeId.isBlank()) return
            try {
                Wearable.getMessageClient(context)
                    .sendMessage(nodeId, path, bytes)
                    .await()
            } catch (e: ApiException) {
                Timber.e(e, "Exchange hand-over: the answer could not be sent (%s)", path)
            }
        }

        /**
         * Echoes the sender's request id: the phone matches answers by it, so an empty one would be dropped and the
         * person would wait out the whole timeout instead of being told to update the watch app.
         */
        fun unsupportedVersionRefusal(
            parsed: WearExchangeHandoverParseResult.UnsupportedVersion,
        ): WearExchangeHandoverAck {
            Timber.w("Exchange hand-over: unknown format version %d", parsed.version)
            return refusal(parsed.requestId, WearExchangeHandoverReasons.UNSUPPORTED_VERSION)
        }

        fun unsupportedCircleVersionRefusal(
            parsed: WearCircleJoinParseResult.UnsupportedVersion,
        ): WearCircleJoinAck {
            Timber.w("Wear circle-join: unknown format version %d", parsed.version)
            return circleRefusal(parsed.requestId, WearCircleJoinReasons.UNSUPPORTED_VERSION)
        }

        private fun refusal(requestId: String, reason: String): WearExchangeHandoverAck {
            Timber.w("Exchange hand-over: refused - %s", reason)
            return WearExchangeHandoverAck(requestId, enrolled = false, reason = reason)
        }

        private fun circleRefusal(requestId: String, reason: String): WearCircleJoinAck {
            Timber.w("Wear circle-join: refused - %s", reason)
            return WearCircleJoinAck(requestId, joined = false, reason = reason)
        }

        /**
         * True only for a server time already past. A text this build cannot read is left to the server, which
         * refuses a stale code with its own reason - refusing it here would turn a format change into an outage.
         */
        fun isExpired(expiresAt: String?, now: Instant): Boolean = try {
            expiresAt != null && Instant.parse(expiresAt).isBefore(now)
        } catch (e: DateTimeParseException) {
            Timber.w("Exchange hand-over: unreadable expiry (%s)", e.javaClass.simpleName)
            false
        }
    }
}
