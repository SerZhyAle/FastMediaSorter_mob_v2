package com.sza.fastmediasorter.wear.data.wear

import android.content.Context
import android.os.SystemClock
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import com.google.gson.JsonObject
import com.sza.fastmediasorter.wear.domain.model.WearEventEnvelope
import com.sza.fastmediasorter.wear.domain.model.WearEventEnvelopeCodec
import com.sza.fastmediasorter.wear.domain.usecase.ReadWatchBatteryRuntimeUseCase
import com.sza.fastmediasorter.wear.domain.usecase.WatchBatteryRuntimeSnapshot
import com.sza.fastmediasorter.wear.util.rethrowIfCancellation
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.tasks.await
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * S5265: publishes the watch's own battery runtime snapshot to the paired phone and asks the phone
 * for a fresh battery report when the user opens or refreshes the battery screen.
 */
@Singleton
class WatchBatteryReportSender @Inject constructor(
    @ApplicationContext private val context: Context,
    private val readWatchBatteryRuntime: ReadWatchBatteryRuntimeUseCase
) {
    private val envelopeCodec = WearEventEnvelopeCodec()

    @Volatile
    private var lastPushedElapsedMs: Long = NOT_PUSHED

    @Volatile
    private var lastPushedPercent: Int? = null

    /** Reads the current watch battery snapshot and publishes it immediately to the Data Layer. */
    suspend fun pushNow(): WatchBatteryRuntimeSnapshot {
        val snapshot = readWatchBatteryRuntime()
        val percent = snapshot.percent ?: return snapshot
        publishSnapshot(snapshot, percent)
        return snapshot
    }

    /**
     * Publishes from background complication refreshes only when at least [THROTTLE_MS] has elapsed
     * since the previous send and the percentage actually changed, keeping Bluetooth traffic minimal.
     */
    suspend fun pushIfDue(currentPercent: Int) {
        val nowElapsed = SystemClock.elapsedRealtime()
        val due = lastPushedElapsedMs == NOT_PUSHED ||
            (nowElapsed - lastPushedElapsedMs >= THROTTLE_MS && lastPushedPercent != currentPercent)
        if (!due) return
        val snapshot = readWatchBatteryRuntime()
        val percent = snapshot.percent ?: return
        publishSnapshot(snapshot, percent)
    }

    /** Best-effort message asking all connected phone nodes to push a fresh battery report. */
    suspend fun requestPhoneBatteryRefresh() {
        runCatching {
            val nodes = Wearable.getNodeClient(context).connectedNodes.await()
            val messageClient = Wearable.getMessageClient(context)
            for (node in nodes) {
                messageClient.sendMessage(
                    node.id,
                    WearDataLayerPaths.PHONE_BATTERY_REQUEST,
                    ByteArray(0)
                ).await()
            }
        }.onFailure { error ->
            error.rethrowIfCancellation()
            Timber.i(error, "Watch battery: phone refresh request not delivered")
        }
    }

    private suspend fun publishSnapshot(snapshot: WatchBatteryRuntimeSnapshot, percent: Int) {
        runCatching {
            val json = JsonObject().apply {
                addProperty("percent", percent)
                addProperty("isCharging", snapshot.isCharging)
                addProperty("timestampMs", snapshot.timestampMs)
                snapshot.remainingMillis?.let { addProperty("remainingMillis", it) }
                snapshot.chargeTimeMillis?.let { addProperty("chargeTimeMillis", it) }
                snapshot.drainPercentPerHour?.let { addProperty("drainPercentPerHour", it) }
                snapshot.currentMicroamps?.let { addProperty("currentMicroamps", it) }
            }.toString()
            val envelope = WearEventEnvelope(
                eventType = WearDataLayerPaths.EVENT_WATCH_BATTERY,
                sentAt = snapshot.timestampMs,
                data = json.toByteArray(Charsets.UTF_8)
            )
            val request = PutDataMapRequest.create(WearDataLayerPaths.WATCH_BATTERY).apply {
                dataMap.putByteArray("payload", envelopeCodec.encode(envelope))
                setUrgent()
            }.asPutDataRequest()
            Wearable.getDataClient(context).putDataItem(request).await()
            lastPushedElapsedMs = SystemClock.elapsedRealtime()
            lastPushedPercent = percent
        }.onFailure { error ->
            error.rethrowIfCancellation()
            Timber.i(error, "Watch battery report not pushed to phone")
        }
    }

    private companion object {
        const val NOT_PUSHED = -1L
        const val THROTTLE_MS = 15L * 60L * 1000L
    }
}
