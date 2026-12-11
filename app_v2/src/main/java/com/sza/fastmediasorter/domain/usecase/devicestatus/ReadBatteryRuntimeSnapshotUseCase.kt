package com.sza.fastmediasorter.domain.usecase.devicestatus

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.systeminfo.BatteryDetailsCollector
import com.sza.fastmediasorter.domain.model.devicestatus.BatteryRuntimeSnapshot
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * S5265: collects a complete battery runtime snapshot (level, current, power, capacity, charge
 * time, remaining discharge time, and hourly drain rate) off the main thread.
 */
class ReadBatteryRuntimeSnapshotUseCase @Inject constructor(
    @ApplicationContext private val context: Context,
    private val batteryDetailsCollector: BatteryDetailsCollector,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    suspend operator fun invoke(): BatteryRuntimeSnapshot = withContext(ioDispatcher) {
        val intent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val details = batteryDetailsCollector.read()
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, INVALID_EXTRA) ?: INVALID_EXTRA
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, INVALID_EXTRA) ?: INVALID_EXTRA
        val percent = if (level >= 0 && scale > 0 && level <= scale) level * FULL_PERCENT / scale else null
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        val remainingMillis = details.dischargeTimeMillis?.takeIf { it > 0L }
        val isDischarging = !isCharging && !details.isOnExternalPower
        val drainPercentPerHour = percent?.takeIf { isDischarging && it > 0 }?.let { pct ->
            remainingMillis?.let { rem ->
                (pct / (rem.toDouble() / MILLIS_PER_HOUR)).takeIf { it.isFinite() && it > 0.0 }
            }
        }
        val temp = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            ?.takeUnless { it == Int.MIN_VALUE }
        val voltage = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, INVALID_EXTRA)?.takeIf { it > 0 }
        BatteryRuntimeSnapshot(
            percent = percent,
            isCharging = isCharging,
            isOnExternalPower = details.isOnExternalPower,
            remainingMillis = remainingMillis,
            chargeTimeMillis = details.chargeTimeMillis,
            drainPercentPerHour = drainPercentPerHour,
            currentMicroamps = details.averageCurrentMicroamps ?: details.currentMicroamps,
            powerWatts = details.powerWatts,
            chargeCounterMah = details.chargeCounterMilliampHours,
            estimatedCapacityMah = details.estimatedCapacityMilliampHours,
            temperatureDeciC = temp,
            voltageMv = voltage,
            timestampMs = System.currentTimeMillis()
        )
    }

    private companion object {
        const val INVALID_EXTRA = -1
        const val FULL_PERCENT = 100
        const val MILLIS_PER_HOUR = 3_600_000.0
    }
}
