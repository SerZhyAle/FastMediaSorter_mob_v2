package com.sza.fastmediasorter.wear.data.exchange

import android.content.Context
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.wearable.Wearable
import com.google.gson.JsonNull
import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleIdentity
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.core.exchange.directory.DeviceExchangeCircleRecord
import com.sza.core.exchange.directory.DeviceExchangeDeviceRecord
import com.sza.core.exchange.directory.DeviceExchangeRecordCodec
import com.sza.fastmediasorter.wear.data.wear.WearCircleAutoJoinRequest
import com.sza.fastmediasorter.wear.data.wear.WearCircleJoinCodec
import com.sza.fastmediasorter.wear.data.wear.WearDataLayerPaths
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import timber.log.Timber
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** Sends one-shot auto-join requests to the connected phone over the Wear Data Layer (never a DataItem). */
interface WearCircleAutoJoinSender {
    suspend fun sendAutoJoinRequest(request: WearCircleAutoJoinRequest): Boolean
}

/** GMS Wear Data Layer implementation of [WearCircleAutoJoinSender]. */
@Singleton
class GmsWearCircleAutoJoinSender @Inject constructor(
    @ApplicationContext private val context: Context,
) : WearCircleAutoJoinSender {

    override suspend fun sendAutoJoinRequest(request: WearCircleAutoJoinRequest): Boolean {
        val nodes = try {
            Wearable.getNodeClient(context).connectedNodes.await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            Timber.i(e, "Wear circle auto-join: connected nodes unavailable")
            null
        }
        val node = nodes?.firstOrNull() ?: return false
        val bytes = WearCircleJoinCodec.serializeAutoJoinRequest(request)
        return try {
            Wearable.getMessageClient(context)
                .sendMessage(node.id, WearDataLayerPaths.EXCHANGE_CIRCLE_AUTO_JOIN_REQUEST, bytes)
                .await()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            Timber.i(e, "Wear circle auto-join: request send failed")
            false
        }
    }
}

/**
 * Coordinates two automatic watch-side `circle-v1` lifecycle behaviors with zero watch prompts or passwords:
 *
 * 1. **Auto-join on app open:** when the watch app becomes visible and holds an enrolled `STRICT` member
 *    entry, sends a one-shot [WearCircleAutoJoinRequest] to the paired phone so an already-linked phone
 *    replies with a `circle-join:<linkId>` box.
 * 2. **`circle-record-put` publishing:** whenever an entry is linked (`PERSONAL`) and its control stream is
 *    live against a server advertising `circle` + `sealed`, computes and sends its signed `circle` tag.
 */
@Singleton
class WearExchangeCircleCoordinator @Inject constructor(
    private val entryStore: WearExchangeEntryStore,
    private val e2eStore: WearExchangeE2eStore,
    private val circleStore: WearExchangeCircleStore,
    private val streams: WearExchangeControlStreams,
    private val visibility: WearAppVisibility,
    private val autoJoinSender: WearCircleAutoJoinSender,
) {

    private val publishedSignatures = ConcurrentHashMap<String, String>()
    private val latestDirectories = ConcurrentHashMap<String, WearExchangeDirectoryState>()

    suspend fun follow() = coroutineScope {
        launch { followAutoJoinOnOpen() }
        launch { followCircleRecordPublish() }
        launch { followDirectoryBehindSelfRepair() }
    }

    /** Directory devices last observed for [entry], used for item JY handover freshness verification. */
    fun directoryDevicesForHandover(entry: WearExchangeEntry): List<WearDirectoryDevice> =
        latestDirectories[entry.identity]?.devices?.values?.toList().orEmpty()

    internal fun recordDirectorySnapshot(identity: String, state: WearExchangeDirectoryState) {
        latestDirectories[identity] = state
    }

    private suspend fun followDirectoryBehindSelfRepair() {
        streams.events.collect { event ->
            when (event.envelope.type) {
                WearExchangeEnvelope.TYPE_DIRECTORY -> {
                    val state = WearExchangeDirectoryState.of(event.envelope)
                    latestDirectories[event.identity] = state
                    healDirectoryRemovedPeers(event.identity)
                    triggerAutoJoinIfBehind(event.identity)
                }
                WearExchangeEnvelope.TYPE_CHANGED -> {
                    val current = latestDirectories[event.identity] ?: return@collect
                    val outcome = current.apply(event.envelope)
                    if (outcome is WearExchangeDirectoryState.Outcome.Applied) {
                        latestDirectories[event.identity] = outcome.state
                        healDirectoryRemovedPeers(event.identity)
                        triggerAutoJoinIfBehind(event.identity)
                    }
                }
            }
        }
    }

    /**
     * Rule 2 safe strict-`localEpoch` tag-verified directory healing (`DEVICE-EXCHANGE` 1.63 item `KD`).
     * Never heals from `prevEpoch`, forged tags, `pendingEvictionDeviceIds`, or `key-changed` peers.
     */
    internal suspend fun healDirectoryRemovedPeers(identity: String): Boolean {
        val entry = entryStore.all().firstOrNull { it.identity == identity }
        val current = entry?.let { circleStore.existing(it.deviceId) }
        val circleIdentity = current?.identity?.takeIf { current.mode == CircleMode.PERSONAL }
        val devices = latestDirectories[identity]?.devices?.values
        val ready = entry != null &&
            current != null &&
            circleIdentity != null &&
            current.removedDeviceIds.isNotEmpty() &&
            devices != null
        return if (ready) {
            applyHealedPeers(
                entry = requireNotNull(entry),
                current = requireNotNull(current),
                circleIdentity = requireNotNull(circleIdentity),
                devices = requireNotNull(devices),
            )
        } else {
            false
        }
    }

    private suspend fun applyHealedPeers(
        entry: WearExchangeEntry,
        current: CircleMembershipState,
        circleIdentity: CircleIdentity,
        devices: Collection<WearDirectoryDevice>,
    ): Boolean {
        val endpoint = streams.live.value[entry.identity]?.publicEndpoint?.trim()?.takeIf(String::isNotEmpty)
            ?: formatEndpoint(entry.host, entry.port)
        val scope = CircleCrypto.serverScope(endpoint, entry.login)
        val pendingEvictions = circleStore.pendingEvictionDeviceIds(entry.deviceId)
        val pinnedTrust = e2eStore.trusted(entry.deviceId)
        val healed = LinkedHashMap<String, String>()
        for (peer in devices) {
            if (canHealPeer(peer, entry.deviceId, current, circleIdentity, scope, pendingEvictions, pinnedTrust)) {
                healed[peer.deviceId] = requireNotNull(peer.kem)
            }
        }
        return if (healed.isEmpty()) {
            false
        } else {
            val updated = CircleMembershipState.restore(
                mode = current.mode,
                identity = circleIdentity,
                trusted = current.trusted + healed,
                removedDeviceIds = current.removedDeviceIds - healed.keys,
                epochRemovals = current.epochRemovals - healed.keys,
                rejectedBoxIds = current.rejectedBoxIds,
                previousIdentity = current.previousIdentity,
            )
            e2eStore.saveTrusted(entry.deviceId, pinnedTrust + healed)
            circleStore.save(entry.deviceId, updated)
        }
    }

    @Suppress("LongParameterList")
    private fun canHealPeer(
        peer: WearDirectoryDevice,
        selfDeviceId: String,
        state: CircleMembershipState,
        identity: CircleIdentity,
        scope: ByteArray,
        pendingEvictions: Set<String>,
        pinnedTrust: Map<String, String>,
    ): Boolean {
        val kem = peer.kem
        val record = peer.circle
        val trustPin = pinnedTrust[peer.deviceId]
        val circlePin = state.trusted[peer.deviceId]
        val keyChanged = kem != null && (
            (trustPin != null && trustPin != kem) || (circlePin != null && circlePin != kem)
            )
        val qualified = peer.deviceId != selfDeviceId &&
            peer.deviceId in state.removedDeviceIds &&
            peer.deviceId !in pendingEvictions &&
            peer.sealsCapable &&
            peer.circleCapable &&
            kem != null &&
            CircleCrypto.decodeKem(kem) != null &&
            !keyChanged &&
            record != null &&
            record.version == DeviceExchangeCircleRecord.VERSION &&
            record.id == identity.circleId &&
            record.epoch == identity.epoch
        return qualified && CircleCrypto.isMember(
            identity = identity,
            scope = scope,
            deviceId = peer.deviceId,
            kem = kem,
            capabilities = listOf(
                DeviceExchangeDeviceRecord.CAPABILITY_E2E_V1,
                DeviceExchangeDeviceRecord.CAPABILITY_CIRCLE_V1,
            ),
            record = record,
        )
    }

    internal suspend fun triggerAutoJoinIfBehind(identity: String): Boolean {
        val entry = entryStore.all().firstOrNull { it.identity == identity } ?: return false
        val isGuest = entry.accountKind == WearExchangeEntry.ACCOUNT_KIND_GUEST
        val state = if (isGuest) null else circleStore.state(entry.deviceId)
        val behind = state != null && state.mode == CircleMode.PERSONAL && isBehindDirectory(entry, state)
        val key = if (behind) e2eStore.existing(entry.deviceId) else null
        return if (key != null) {
            autoJoinSender.sendAutoJoinRequest(
                WearCircleAutoJoinRequest(
                    requestId = UUID.randomUUID().toString(),
                    entryIdentity = entry.identity,
                    watchDeviceId = entry.deviceId,
                    watchE2eKem = key.kem,
                ),
            )
        } else {
            false
        }
    }

    private fun isBehindDirectory(entry: WearExchangeEntry, state: CircleMembershipState): Boolean {
        val devices = latestDirectories[entry.identity]?.devices?.values?.toList().orEmpty()
        return state.isBehind(devices.map(::toCoreDeviceRecord), entry.deviceId)
    }

    /** Immediately publishes `circle-record-put` if [entry]'s control stream is currently live and eligible. */
    suspend fun publishIfLive(entry: WearExchangeEntry): Boolean {
        val liveStream = streams.live.value[entry.identity] ?: return false
        return publishForStream(entry, liveStream, force = true)
    }

    /** Triggers one auto-join request pass for every enrolled `STRICT` member entry. */
    internal suspend fun requestAutoJoinForStrictEntries(): Int {
        var sentCount = 0
        for (entry in entryStore.all()) {
            val request = buildAutoJoinRequest(entry) ?: continue
            if (autoJoinSender.sendAutoJoinRequest(request)) {
                sentCount++
            }
        }
        return sentCount
    }

    private suspend fun buildAutoJoinRequest(entry: WearExchangeEntry): WearCircleAutoJoinRequest? {
        val isGuest = entry.accountKind == WearExchangeEntry.ACCOUNT_KIND_GUEST
        val state = if (isGuest) null else circleStore.state(entry.deviceId)
        val alreadyPersonal = state != null && state.mode == CircleMode.PERSONAL && state.identity != null
        val behind = state != null && alreadyPersonal && isBehindDirectory(entry, state)
        val key = if (!isGuest && (!alreadyPersonal || behind)) e2eStore.existing(entry.deviceId) else null
        return key?.let {
            WearCircleAutoJoinRequest(
                requestId = UUID.randomUUID().toString(),
                entryIdentity = entry.identity,
                watchDeviceId = entry.deviceId,
                watchE2eKem = it.kem,
            )
        }
    }

    private suspend fun followAutoJoinOnOpen() {
        combine(
            visibility.visible,
            entryStore.entries,
        ) { isVisible, entries ->
            isVisible to entries.map { it.identity }
        }.distinctUntilChanged().collect { (isVisible, identities) ->
            if (isVisible && identities.isNotEmpty()) {
                requestAutoJoinForStrictEntries()
            }
        }
    }

    private suspend fun followCircleRecordPublish() {
        combine(
            entryStore.entries,
            streams.live,
            circleStore.stateChanges.onStart { emit("") },
        ) { entries, live, _ ->
            entries to live
        }.collect { (entries, live) ->
            val liveIdentities = live.keys
            publishedSignatures.keys.retainAll(liveIdentities)
            for (entry in entries) {
                val stream = live[entry.identity] ?: continue
                publishForStream(entry, stream, force = false)
            }
        }
    }

    internal suspend fun publishForStream(
        entry: WearExchangeEntry,
        stream: WearExchangeLiveStream,
        force: Boolean,
    ): Boolean {
        val (identity, publicKey) = resolvePublishPair(entry, stream) ?: return false
        val endpoint = stream.publicEndpoint?.trim()?.takeIf(String::isNotEmpty)
            ?: formatEndpoint(entry.host, entry.port)
        val scope = CircleCrypto.serverScope(endpoint, entry.login)
        val record = CircleCrypto.record(identity, scope, entry.deviceId, publicKey)
        val signature = "${stream.generation}:${identity.circleId}:${identity.epoch}:$endpoint:${record.tag}"
        val sent = if (!force && publishedSignatures[entry.identity] == signature) {
            false
        } else {
            val envelope = WearExchangeEnvelope.of(WearExchangeEnvelope.TYPE_CIRCLE_RECORD_PUT) {
                add(WearExchangeEnvelope.KEY_CIRCLE, DeviceExchangeRecordCodec.circleBody(record))
            }
            streams.send(entry.identity, envelope).also { ok ->
                if (ok) {
                    publishedSignatures[entry.identity] = signature
                    Timber.i("Wear circle: published circle-record-put at epoch %d", identity.epoch)
                }
            }
        }
        return sent
    }

    private suspend fun resolvePublishPair(
        entry: WearExchangeEntry,
        stream: WearExchangeLiveStream,
    ): Pair<CircleIdentity, ByteArray>? {
        val welcome = stream.welcome
        val eligible = welcome != null &&
            welcome.accountKind != WearExchangeEntry.ACCOUNT_KIND_GUEST &&
            WearExchangeEntry.carriesCircle(welcome.features)
        val identity = if (eligible) {
            circleStore.existing(entry.deviceId)?.takeIf { it.mode == CircleMode.PERSONAL }?.identity
        } else {
            null
        }
        val key = if (identity != null) e2eStore.existing(entry.deviceId) else null
        return if (identity != null && key != null) identity to key.toCoreDeviceKey().publicKey else null
    }

    internal suspend fun clearRecordIfLive(entry: WearExchangeEntry): Boolean {
        val welcome = streams.live.value[entry.identity]?.welcome
        if (welcome == null || !WearExchangeEntry.carriesCircle(welcome.features)) return false
        val envelope = WearExchangeEnvelope.of(WearExchangeEnvelope.TYPE_CIRCLE_RECORD_PUT) {
            add(WearExchangeEnvelope.KEY_CIRCLE, JsonNull.INSTANCE)
        }
        publishedSignatures.remove(entry.identity)
        return streams.send(entry.identity, envelope)
    }

    companion object {
        fun toCoreDeviceRecord(device: WearDirectoryDevice): DeviceExchangeDeviceRecord {
            val capabilities = buildList {
                if (device.sealsCapable) add(DeviceExchangeDeviceRecord.CAPABILITY_E2E_V1)
                if (device.circleCapable) add(DeviceExchangeDeviceRecord.CAPABILITY_CIRCLE_V1)
            }
            return DeviceExchangeDeviceRecord(
                deviceId = device.deviceId,
                deviceName = device.name ?: device.deviceId,
                product = device.product.orEmpty(),
                productVersion = null,
                platform = null,
                roles = emptyList(),
                presence = if (device.isOnline) {
                    DeviceExchangeDeviceRecord.PRESENCE_ONLINE
                } else {
                    DeviceExchangeDeviceRecord.PRESENCE_OFFLINE
                },
                updatedAtMs = device.updatedAtMs,
                writtenAtMs = device.updatedAtMs,
                ttlSeconds = 0L,
                capabilities = capabilities,
                e2eKem = device.kem,
                circle = device.circle,
            )
        }

        private fun formatEndpoint(host: String, port: Int): String {
            val lower = host.trim().lowercase(Locale.ROOT)
            return if (':' in lower && !lower.startsWith("[")) "[$lower]:$port" else "$lower:$port"
        }
    }
}
