package com.sza.fastmediasorter.wear.domain.tourist

/**
 * FMSAND-5669: what one hiking reading says, before it is put into words. Each reading has an honest
 * empty state instead of a zero: [NoFix] before the first position or sample, [Unavailable] on a watch
 * without the sensor.
 */
sealed interface WearHikingReadingValue {

    /** The next sunrise or sunset after now. */
    data class SunEvent(val atMillis: Long, val isSunset: Boolean) : WearHikingReadingValue

    /** The sun neither rises nor sets today at the stored position. */
    data class SunPolar(val isPolarDay: Boolean) : WearHikingReadingValue

    /** [trend] is null until an hour of samples exists. */
    data class Pressure(val hectopascals: Float, val trend: WearPressureTrend?) : WearHikingReadingValue

    data class Altitude(val metres: Double, val approximate: Boolean) : WearHikingReadingValue

    data class TripDistance(val metres: Double) : WearHikingReadingValue

    data object NoFix : WearHikingReadingValue

    data object Unavailable : WearHikingReadingValue
}
