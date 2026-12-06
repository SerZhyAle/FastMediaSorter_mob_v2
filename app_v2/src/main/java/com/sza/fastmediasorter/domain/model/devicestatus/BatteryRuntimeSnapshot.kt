package com.sza.fastmediasorter.domain.model.devicestatus

/**
 * S5265: point-in-time phone battery runtime snapshot shared by the battery runtime dialog and
 * the Wear OS battery telemetry publisher.
 */
data class BatteryRuntimeSnapshot(
    val percent: Int?,
    val isCharging: Boolean,
    val isOnExternalPower: Boolean,
    val remainingMillis: Long?,
    val chargeTimeMillis: Long?,
    val drainPercentPerHour: Double?,
    val currentMicroamps: Int?,
    val powerWatts: Double?,
    val chargeCounterMah: Int?,
    val estimatedCapacityMah: Int?,
    val temperatureDeciC: Int?,
    val voltageMv: Int?,
    val timestampMs: Long
)
