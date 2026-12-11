package com.sza.fastmediasorter.data.wear

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.core.content.ContextCompat
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.model.WearEventEnvelope
import com.sza.fastmediasorter.domain.repository.PhoneBatteryReportSender
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.repository.WearableDataLayerRepository
import com.sza.fastmediasorter.domain.usecase.devicestatus.ReadBatteryRuntimeSnapshotUseCase
import com.sza.fastmediasorter.service.WearDataLayerPaths
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

private const val PERCENT_SCALE = 100
private const val UNKNOWN_BATTERY_FIELD = -1

/**
 * Half of the watch's WearPhoneBatteryRepository.STALE_AFTER_MS (60 minutes): a phone resting at a
 * stable charge sends no change, so without this resend the watch face would empty the phone bar.
 */
private const val HEARTBEAT_INTERVAL_MS = 30L * 60L * 1000L

/**
 * The wire shape: required 3 keys (S3764) plus optional runtime estimate fields (S5265).
 */
private data class PhoneBatteryPayload(
    @SerializedName("percent") val percent: Int,
    @SerializedName("isCharging") val isCharging: Boolean,
    @SerializedName("timestampMs") val timestampMs: Long,
    @SerializedName("remainingMillis") val remainingMillis: Long? = null,
    @SerializedName("chargeTimeMillis") val chargeTimeMillis: Long? = null,
    @SerializedName("drainPercentPerHour") val drainPercentPerHour: Double? = null,
    @SerializedName("currentMicroamps") val currentMicroamps: Int? = null
)

/**
 * S3764 / S5265: publishes the paired phone's battery charge and runtime snapshot to the watch.
 */
@Singleton
class WearPhoneBatteryReportSender @Inject constructor(
    @ApplicationContext private val context: Context,
    private val wearableRepository: WearableDataLayerRepository,
    private val settingsRepository: SettingsRepository,
    private val readBatteryRuntimeSnapshot: ReadBatteryRuntimeSnapshotUseCase,
    private val gson: Gson
) : PhoneBatteryReportSender {

    /** Gated on enableWearCompanion; re-enabling it republishes the current charge at once. */
    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observeAndPush(scope: CoroutineScope): Job = scope.launch {
        settingsRepository.getSettings()
            .map { it.enableWearCompanion }
            .distinctUntilChanged()
            .flatMapLatest { enabled ->
                if (enabled) {
                    batteryReports()
                } else {
                    emptyFlow()
                }
            }
            .catch { Timber.w(it, "Wear phone battery: report stream failed") }
            .collectLatest { basePayload ->
                val enriched = enrichWithRuntime(basePayload)
                push(enriched).onFailure { Timber.w(it, "Wear phone battery not pushed") }
            }
    }

    override suspend fun pushNow() {
        val enabled = runCatching {
            settingsRepository.getSettings().first().enableWearCompanion
        }.onFailure { it.rethrowIfCancellation() }.getOrDefault(false)
        if (!enabled) return
        val snapshot = readBatteryRuntimeSnapshot()
        val percent = snapshot.percent ?: return
        val payload = PhoneBatteryPayload(
            percent = percent,
            isCharging = snapshot.isCharging,
            timestampMs = snapshot.timestampMs,
            remainingMillis = snapshot.remainingMillis,
            chargeTimeMillis = snapshot.chargeTimeMillis,
            drainPercentPerHour = snapshot.drainPercentPerHour,
            currentMicroamps = snapshot.currentMicroamps
        )
        push(payload).onFailure { Timber.w(it, "Wear phone battery immediate push failed") }
    }

    private suspend fun enrichWithRuntime(base: PhoneBatteryPayload): PhoneBatteryPayload {
        val snapshot = runCatching { readBatteryRuntimeSnapshot() }
            .onFailure { it.rethrowIfCancellation() }
            .getOrNull() ?: return base
        return base.copy(
            remainingMillis = snapshot.remainingMillis,
            chargeTimeMillis = snapshot.chargeTimeMillis,
            drainPercentPerHour = snapshot.drainPercentPerHour,
            currentMicroamps = snapshot.currentMicroamps
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun batteryReports(): Flow<PhoneBatteryPayload> = batteryBroadcasts()
        .distinctUntilChanged { old, new -> old.percent == new.percent && old.isCharging == new.isCharging }
        .transformLatest { payload ->
            emit(payload)
            while (true) {
                delay(HEARTBEAT_INTERVAL_MS)
                emit(payload.copy(timestampMs = System.currentTimeMillis()))
            }
        }

    private fun batteryBroadcasts(): Flow<PhoneBatteryPayload> = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context?, intent: Intent?) {
                val payload = intent?.let { readPayload(it) }
                if (payload != null) trySend(payload)
            }
        }
        val sticky = ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        sticky?.let { readPayload(it) }?.let { trySend(it) }
        awaitClose {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    private fun readPayload(intent: Intent): PhoneBatteryPayload? {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, UNKNOWN_BATTERY_FIELD)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, UNKNOWN_BATTERY_FIELD)
        if (level < 0 || scale <= 0) return null
        return PhoneBatteryPayload(
            percent = level * PERCENT_SCALE / scale,
            isCharging = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, UNKNOWN_BATTERY_FIELD) > 0,
            timestampMs = System.currentTimeMillis()
        )
    }

    private suspend fun push(payload: PhoneBatteryPayload): Result<Unit> = runCatching {
        val envelope = WearEventEnvelope(
            eventType = WearDataLayerPaths.EVENT_PHONE_BATTERY,
            sentAt = payload.timestampMs,
            data = gson.toJson(payload).toByteArray(Charsets.UTF_8)
        )
        wearableRepository.putEnvelopeDataItem(WearDataLayerPaths.PHONE_BATTERY, envelope)
    }.onFailure { it.rethrowIfCancellation() }
}
