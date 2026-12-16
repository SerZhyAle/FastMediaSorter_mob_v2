package com.sza.fastmediasorter.wear.domain.model

/**
 * FMSAND-5669: the passive hiking readings a watch-face slot can show.
 *
 * The constant names are the `hike:<NAME>` wire ids shared with the phone picker and, through the port
 * ledger, with Tourist for Android, so a name never changes once shipped and a new reading is appended.
 */
enum class WearHikingReading {
    SUN,
    PRESSURE,
    ALTITUDE,
    TRIP_DISTANCE,
}
