package com.sza.fastmediasorter.domain.usecase.wear

import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleJoinBox
import com.sza.core.exchange.circle.CircleMode
import com.sza.core.exchange.e2e.E2eBytes
import com.sza.core.exchange.e2e.E2eRandom
import com.sza.core.exchange.e2e.E2eRecipient
import com.sza.core.exchange.e2e.E2eSelf
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.remote.exchange.CircleMembershipManager
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeE2eKeyStore
import com.sza.fastmediasorter.data.remote.exchange.toCoreDeviceKey
import com.sza.fastmediasorter.data.repository.DeviceExchangeAccountRepository
import com.sza.fastmediasorter.data.repository.ExchangeE2eRepository
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.WearCircleAutoJoinRequest
import com.sza.fastmediasorter.domain.model.WearCircleJoinCodec
import com.sza.fastmediasorter.domain.model.WearCircleJoinPayload
import com.sza.fastmediasorter.domain.model.WearCircleJoinReasons
import com.sza.fastmediasorter.domain.repository.WearCircleHandoverDelivery
import com.sza.fastmediasorter.domain.repository.WearCircleHandoverGateway
import com.sza.fastmediasorter.domain.usecase.exchange.ObserveExchangeServerStatusUseCase
import kotlinx.coroutines.flow.first
import timber.log.Timber
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.UUID
import javax.inject.Inject

/**
 * Seals and delivers one-shot `circle-join:<linkId>` (`method: "watch"`, `proof` omitted) HPKE Auth boxes
 * from this linked phone to a paired Wear OS watch over [WearCircleHandoverGateway]
 * (DEVICE-EXCHANGE 1.43 section 8.2, items CG and DG).
 *
 * Strictly pins `{watchDeviceId, watchE2eKem}` received over the Data Layer so it outranks the directory
 * (item DG), never widens a `STRICT` phone entry to `PERSONAL`, and never puts secrets in DataItems or logs.
 */
@Suppress("LongParameterList")
class SendWatchCircleJoinUseCase internal constructor(
    private val circleStore: DeviceExchangeCircleStore,
    private val e2eKeyStore: DeviceExchangeE2eKeyStore,
    private val e2eRepository: ExchangeE2eRepository,
    private val accounts: DeviceExchangeAccountRepository,
    private val gateway: WearCircleHandoverGateway,
    private val nowMs: () -> Long,
    private val random: E2eRandom,
    private val directoryProvider: suspend (DeviceExchangeAccountEntry) -> List<SftpRendezvousDevice> = { emptyList() },
) {

    @Inject
    constructor(
        circleStore: DeviceExchangeCircleStore,
        e2eKeyStore: DeviceExchangeE2eKeyStore,
        e2eRepository: ExchangeE2eRepository,
        accounts: DeviceExchangeAccountRepository,
        gateway: WearCircleHandoverGateway,
        observeServerStatus: dagger.Lazy<ObserveExchangeServerStatusUseCase>,
    ) : this(
        circleStore = circleStore,
        e2eKeyStore = e2eKeyStore,
        e2eRepository = e2eRepository,
        accounts = accounts,
        gateway = gateway,
        nowMs = System::currentTimeMillis,
        random = E2eRandom.secure,
        directoryProvider = { entry -> loadDirectoryForGuard(accounts, observeServerStatus, entry) },
    )

    /**
     * Pins `{watchDeviceId, watchE2eKem}` (item DG) and, if [entry] is linked in [CircleMode.PERSONAL],
     * seals a fresh `circle-join:<linkId>` box and pushes it to [nodeId] via a one-shot Data Layer message.
     */
    suspend fun deliverToWatch(
        entry: DeviceExchangeAccountEntry,
        nodeId: String,
        watchDeviceId: String,
        watchE2eKem: String,
        allowRemovedLift: Boolean = true,
    ): WearCircleHandoverDelivery {
        val watchKemRaw = if (gateway.isSupported()) CircleCrypto.decodeKem(watchE2eKem) else null
        return when {
            !gateway.isSupported() -> WearCircleHandoverDelivery.NotSupported
            watchKemRaw == null -> WearCircleHandoverDelivery.Failed(WearCircleJoinReasons.BAD_KEY)
            else -> deliverVerifiedKey(entry, nodeId, watchDeviceId, watchE2eKem, watchKemRaw, allowRemovedLift)
        }
    }

    @Suppress("LongParameterList")
    private suspend fun deliverVerifiedKey(
        entry: DeviceExchangeAccountEntry,
        nodeId: String,
        watchDeviceId: String,
        watchE2eKem: String,
        watchKemRaw: ByteArray,
        allowRemovedLift: Boolean,
    ): WearCircleHandoverDelivery {
        val currentState = circleStore.existing(entry.deviceId)
        if (!allowRemovedLift && currentState != null && watchDeviceId in currentState.removedDeviceIds) {
            return WearCircleHandoverDelivery.Failed(WearCircleJoinReasons.REMOVED)
        }
        // Item DG: the watch key returned over the Wear Data Layer outranks any directory value.
        e2eRepository.trustHandedOver(entry, watchDeviceId, watchE2eKem)
        val identity = currentState?.identity?.takeIf { currentState.mode == CircleMode.PERSONAL }
        val phoneKey = identity?.let { e2eKeyStore.existing(entry.deviceId) }
        val behind = currentState != null && identity != null &&
            !currentState.mayGiveSecret(
                directory = directoryProvider(entry).map(CircleMembershipManager::toCoreDeviceRecord),
                selfId = entry.deviceId,
                tokenRevoked = entry.revoked,
            )
        val admitted = currentState != null &&
            identity != null &&
            phoneKey != null &&
            !behind &&
            circleStore.save(entry.deviceId, currentState.admit(watchDeviceId, watchE2eKem))
        return when {
            currentState == null || identity == null ->
                WearCircleHandoverDelivery.Failed(WearCircleJoinReasons.NOT_LINKED)
            phoneKey == null -> WearCircleHandoverDelivery.Failed(WearCircleJoinReasons.VERIFICATION_FAILED)
            behind -> WearCircleHandoverDelivery.Failed(WearCircleJoinReasons.BEHIND)
            !admitted -> WearCircleHandoverDelivery.Failed(WearCircleJoinReasons.NOT_STORED)
            else -> {
                val pending = circleStore.pendingEvictionDeviceIds(entry.deviceId)
                if (watchDeviceId in pending) {
                    circleStore.savePendingEvictionDeviceIds(entry.deviceId, pending - watchDeviceId)
                }
                sendSealedJoinBox(entry, nodeId, watchDeviceId, watchKemRaw, identity, phoneKey)
            }
        }
    }

    private suspend fun sendSealedJoinBox(
        entry: DeviceExchangeAccountEntry,
        nodeId: String,
        watchDeviceId: String,
        watchKemRaw: ByteArray,
        identity: com.sza.core.exchange.circle.CircleIdentity,
        phoneKey: com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey,
    ): WearCircleHandoverDelivery {
        val phoneCoreKey = phoneKey.toCoreDeviceKey()
        val self = E2eSelf(entry.deviceId, phoneCoreKey)
        val linkId = E2eBytes.b64url(random.next(CircleCrypto.CIRCLE_ID_LENGTH))
        val box = CircleJoinBox.seal(
            identity = identity,
            contextRef = linkId,
            method = CircleJoinBox.METHOD_WATCH,
            proof = null,
            self = self,
            joiner = E2eRecipient(watchDeviceId, watchKemRaw),
            nowMs = nowMs(),
            random = random,
        )
        val payload = WearCircleJoinPayload(
            requestId = UUID.randomUUID().toString(),
            linkId = linkId,
            watchDeviceId = watchDeviceId,
            phoneDeviceId = entry.deviceId,
            phoneE2eKem = phoneCoreKey.kem,
            boxJson = box.toString(),
        )
        val delivery = gateway.sendCircleJoin(nodeId, payload)
        Timber.i(
            "Watch circle-join: delivery=%s (link=%s)",
            delivery.javaClass.simpleName,
            WearCircleJoinCodec.hashLogId(linkId),
        )
        return delivery
    }

    /** Answers a watch-initiated auto-join request when the watch app opens after the phone linked. */
    suspend fun handleAutoJoinRequest(
        nodeId: String,
        request: WearCircleAutoJoinRequest,
    ): WearCircleHandoverDelivery {
        val entry = if (gateway.isSupported()) {
            accounts.entries.first().firstOrNull { it.identity == request.entryIdentity }
        } else {
            null
        }
        return when {
            !gateway.isSupported() -> WearCircleHandoverDelivery.NotSupported
            entry == null -> WearCircleHandoverDelivery.Failed(WearCircleJoinReasons.ENTRY_NOT_FOUND)
            // Silent auto-join must not lift a removed watch (1.63 item KD / C23).
            else -> deliverToWatch(entry, nodeId, request.watchDeviceId, request.watchE2eKem, allowRemovedLift = false)
        }
    }
}

private suspend fun loadDirectoryForGuard(
    accounts: DeviceExchangeAccountRepository,
    observeServerStatus: dagger.Lazy<ObserveExchangeServerStatusUseCase>,
    entry: DeviceExchangeAccountEntry,
): List<SftpRendezvousDevice> {
    val live = observeServerStatus.get().currentLiveDirectory(entry.identity)?.devices
    return live ?: try {
        accounts.directory(entry).devices
    } catch (_: IOException) {
        emptyList()
    } catch (_: GeneralSecurityException) {
        emptyList()
    } catch (error: IllegalStateException) {
        error.rethrowIfCancellation()
        emptyList()
    }
}
