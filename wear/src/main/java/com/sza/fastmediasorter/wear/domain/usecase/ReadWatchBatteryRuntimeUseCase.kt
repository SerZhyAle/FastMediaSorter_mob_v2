package com.sza.fastmediasorter.wear.domain.usecase

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.SystemClock
import com.sza.fastmediasorter.wear.domain.power.WearBatteryRuntimeEstimator
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * S5265: point-in-time watch battery snapshot including remaining time and hourly drain rate.
 */
data class WatchBatteryRuntimeSnapshot(
    val percent: Int?,
    val isCharging: Boolean,
    val isOnExternalPower: Boolean,
    val remainingMillis: Long?,
    val chargeTimeMillis: Long?,
    val drainPercentPerHour: Double?,
    val currentMicroamps: Int?,
    val chargeCounterMah: Int?,
    val temperatureDeciC: Int?,
    val voltageMv: Int?,
    val timestampMs: Long
)

/**
 * S5265: reads watch battery hardware properties on demand and delegates runtime estimation to
 * [WearBatteryRuntimeEstimator], persisting the latest same-boot sample so level-drop fallback
 * survives process restarts without background polling.
 */
class ReadWatchBatteryRuntimeUseCase @Inject constructor(
    @ApplicationContext private val context: Context,
    private val estimator: WearBatteryRuntimeEstimator
) {

    suspend operator fun invoke(): WatchBatteryRuntimeSnapshot = withContext(Dispatchers.IO) {
        val intent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val manager = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val percent = readPercent(intent)
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        val onExternalPower = (intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) > 0
        val current = readProperty(manager, BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE)?.takeIf { it != 0 }
            ?: readProperty(manager, BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        val counter = readProperty(manager, BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)?.takeIf { it > 0 }
        val elapsedNow = SystemClock.elapsedRealtime()
        seedFromPrefsIfSameBoot(elapsedNow)
        val remaining = percent?.let { pct ->
            estimator.estimateRemainingMillis(
                percent = pct,
                isOnExternalPower = isCharging || onExternalPower,
                elapsedRealtimeMillis = elapsedNow,
                chargeCounterMicroampHours = counter,
                currentMicroamps = current
            )
        }
        persistAnchor(estimator.currentAnchor())
        val chargeTime = if (isCharging && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { manager?.computeChargeTimeRemaining() }.getOrNull()?.takeIf { it > 0L }
        } else {
            null
        }
        val drainRate = if (!isCharging && !onExternalPower && percent != null) {
            estimator.drainPercentPerHour(percent, remaining)
        } else {
            null
        }
        val temp = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            ?.takeUnless { it == Int.MIN_VALUE }
        val voltage = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, INVALID_EXTRA)?.takeIf { it > 0 }
        WatchBatteryRuntimeSnapshot(
            percent = percent,
            isCharging = isCharging,
            isOnExternalPower = onExternalPower,
            remainingMillis = remaining,
            chargeTimeMillis = chargeTime,
            drainPercentPerHour = drainRate,
            currentMicroamps = current,
            chargeCounterMah = counter?.let { it / MICROAMPS_PER_MILLIAMP },
            temperatureDeciC = temp,
            voltageMv = voltage,
            timestampMs = System.currentTimeMillis()
        )
    }

    private fun seedFromPrefsIfSameBoot(elapsedNow: Long) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedElapsed = prefs.getLong(KEY_ELAPSED_MS, INVALID_ELAPSED)
        val savedPercent = prefs.getInt(KEY_PERCENT, INVALID_EXTRA)
        if (savedElapsed !in 0L..elapsedNow || savedPercent !in 0..FULL_PERCENT) return
        val savedRate = prefs.getString(KEY_RATE, null)?.toDoubleOrNull() ?: 0.0
        estimator.seedObservation(savedPercent, savedElapsed, savedRate)
    }

    private fun persistAnchor(anchor: WearBatteryRuntimeEstimator.ObservationAnchor?) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (anchor == null) {
            prefs.edit().clear().apply()
        } else {
            prefs.edit()
                .putInt(KEY_PERCENT, anchor.percent)
                .putLong(KEY_ELAPSED_MS, anchor.elapsedRealtimeMillis)
                .putString(KEY_RATE, anchor.percentPerMillis.toString())
                .apply()
        }
    }

    private fun readPercent(intent: Intent?): Int? {
        if (intent == null) return null
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, INVALID_EXTRA)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, INVALID_EXTRA)
        return if (level < 0 || scale <= 0) null else level * FULL_PERCENT / scale
    }

    private fun readProperty(manager: BatteryManager?, property: Int): Int? =
        runCatching { manager?.getIntProperty(property) }.getOrNull()?.takeUnless { it == Int.MIN_VALUE }

    private companion object {
        const val INVALID_EXTRA = -1
        const val INVALID_ELAPSED = -1L
        const val FULL_PERCENT = 100
        const val MICROAMPS_PER_MILLIAMP = 1_000
        const val PREFS_NAME = "wear_battery_estimator_anchor"
        const val KEY_PERCENT = "percent"
        const val KEY_ELAPSED_MS = "elapsed_ms"
        const val KEY_RATE = "rate_per_ms"
    }
}
