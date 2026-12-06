package com.sza.fastmediasorter.domain.model

/**
 * S5265: the paired watch's latest battery runtime snapshot received over Wear Data Layer.
 */
data class WatchBatteryReport(
    val percent: Int,
    val isCharging: Boolean,
    val timestampMs: Long,
    val remainingMillis: Long? = null,
    val chargeTimeMillis: Long? = null,
    val drainPercentPerHour: Double? = null,
    val currentMicroamps: Int? = null
)
