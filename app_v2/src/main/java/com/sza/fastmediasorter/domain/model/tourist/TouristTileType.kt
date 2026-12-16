package com.sza.fastmediasorter.domain.model.tourist

import com.sza.fastmediasorter.domain.model.sensors.SensorCapability

/**
 * S2922: available telemetry and navigation tiles on the Tourist dashboard.
 *
 * S4145: declaration order is the grid order - the original ten, then the pressure, trip, navigation
 * and environment groups, the tools, the watch tiles, and last the forecast-only weather group, which
 * is empty without a fix and internet and must not push the tools out of reach. Names, never ordinals,
 * are persisted as the focused tile and kept by R8 (S3076), so a value may move but is never renamed.
 * [requiredCapability] names the hardware without which the tile is not offered.
 *
 * S4150: a [fromWatch] tile reads the paired watch rather than this phone; it is offered by the build's
 * watch-health capability, never by local hardware.
 *
 * S4560: the GYROSCOPE sensors are registered only while it is focused.
 */
enum class TouristTileType(
    val requiredCapability: SensorCapability? = null,
    val fromWatch: Boolean = false,
) {
    SPEED,
    ALTITUDE,
    COMPASS,
    COORDINATES,
    WAYPOINTS,
    SATELLITES,
    STEPS(SensorCapability.STEP_COUNTER),
    TRIP_DISTANCE,
    SUN_TIME,
    WEATHER,
    DEW_POINT,
    PRESSURE(SensorCapability.BAROMETER),
    BAROMETRIC_ALTITUDE(SensorCapability.BAROMETER),
    ELEVATION_GAIN_LOSS,
    SLOPE,
    ELAPSED_TIME,
    MOVING_TIME,
    AVERAGE_PACE,
    CADENCE(SensorCapability.STEP_COUNTER),
    GPS_ACCURACY,
    COURSE,
    LEVEL(SensorCapability.LEVEL),
    LIGHT(SensorCapability.LIGHT),
    MAGNETIC_FIELD(SensorCapability.MAGNETOMETER),
    GYROSCOPE(SensorCapability.ATTITUDE),
    STOPWATCH,
    COUNTER,
    WATCH_HEART_RATE(fromWatch = true),
    WATCH_BODY_TEMPERATURE(fromWatch = true),
    WIND,
    FEELS_LIKE,
    HUMIDITY,
    UV_INDEX,
    PRECIPITATION_PROBABILITY,
    CLOUD_COVER,
    VISIBILITY,
}

/**
 * S4145: whether the dashboard offers [this] tile at all. The step counter keeps reading `stepsAvailable`,
 * which also folds in the activity-recognition declaration of the flavor.
 */
fun TouristTileType.isOffered(state: TouristDashboardState): Boolean = when {
    fromWatch -> state.watch.offered
    requiredCapability == null -> true
    requiredCapability == SensorCapability.STEP_COUNTER -> state.stepsAvailable
    else -> requiredCapability in state.availableCapabilities
}
