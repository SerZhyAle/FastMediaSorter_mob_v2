package com.sza.fastmediasorter.wear.domain.model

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
