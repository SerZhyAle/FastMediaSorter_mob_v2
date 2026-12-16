package com.sza.fastmediasorter.wear.domain.tourist

// FMSAND-5665: mirror of app_v2 domain/model/tourist/BacktrackReading.kt; change both together.

/** FMSAND-5665: what the return arrow is turned against; NONE means no arrow, only the bearing. */
enum class WearHeadingSource { COMPASS, COURSE, NONE }

/**
 * FMSAND-5665: the way back to a saved spot from the current position.
 *
 * [arrowDegrees] is the bearing relative to where the user faces, clockwise; null when no heading is
 * trustworthy. [elevationDeltaMeters] is target minus current and stays null unless both altitudes are
 * comparable - a wrong number on a mountain is worse than none.
 */
data class WearBacktrackReading(
    val distanceMeters: Double,
    val bearingTrueDegrees: Float,
    val arrowDegrees: Float?,
    val headingSource: WearHeadingSource,
    val elevationDeltaMeters: Double?,
    val calibrationAdvised: Boolean,
)
