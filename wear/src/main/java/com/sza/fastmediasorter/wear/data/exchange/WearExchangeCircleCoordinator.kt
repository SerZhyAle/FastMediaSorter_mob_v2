package com.sza.fastmediasorter.wear.data.exchange

import android.content.Context
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.wearable.Wearable
import com.google.gson.JsonNull
import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleIdentity
import com.sza.core.exchange.circle.CircleMode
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

    suspend fun follow() = coroutineScope {
        launch { followAutoJoinOnOpen() }
        launch { followCircleRecordPublish() }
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
        val key = if (!isGuest && !alreadyPersonal) e2eStore.existing(entry.deviceId) else null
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

    private companion object {
        fun formatEndpoint(host: String, port: Int): String {
            val lower = host.trim().lowercase(Locale.ROOT)
            return if (':' in lower && !lower.startsWith("[")) "[$lower]:$port" else "$lower:$port"
        }
    }
}
