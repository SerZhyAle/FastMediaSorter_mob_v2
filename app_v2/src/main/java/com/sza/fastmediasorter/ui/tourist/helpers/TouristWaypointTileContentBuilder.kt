package com.sza.fastmediasorter.ui.tourist.helpers

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.tourist.BacktrackReading
import com.sza.fastmediasorter.domain.model.tourist.HeadingSource
import com.sza.fastmediasorter.domain.model.tourist.TouristDashboardState
import com.sza.fastmediasorter.ui.tourist.helpers.TouristTileValueFormatter.Companion.NO_VALUE
import com.sza.fastmediasorter.ui.tourist.helpers.TouristTileValueFormatter.TileValue
import kotlin.math.roundToInt

/**
 * FMSAND-5665: content of the Saved spot tile - distance and return arrow to the active spot.
 *
 * The detail line carries the spot's name, the bearing with its side of the world, the elevation
 * difference and where the arrow's heading comes from, so the spoken description says everything the
 * arrow shows.
 */
class TouristWaypointTileContentBuilder(
    private val context: Context,
    private val formatter: TouristTileValueFormatter,
) {

    fun waypoint(state: TouristDashboardState): TouristTileContent {
        val active = state.waypoint.active
        val reading = state.waypoint.reading
        return when {
            active == null -> tile(TileValue(NO_VALUE, ""), context.getString(R.string.tourist_waypoint_empty))
            reading == null -> {
                val waitingRes = if (!state.hasLocationPermission || !state.isLocationEnabled) {
                    locationStatusRes(state)
                } else {
                    R.string.tourist_waypoint_waiting_fix
                }
                tile(TileValue(NO_VALUE, ""), context.getString(waitingRes))
            }
            else -> tile(
                formatter.tripDistance(reading.distanceMeters),
                detail(active.label, reading),
                reading.arrowDegrees?.let { HeroVisual.Arrow(it) } ?: HeroVisual.None,
            )
        }
    }

    private fun detail(label: String, reading: BacktrackReading): String {
        val bearing = reading.bearingTrueDegrees
        val bearingText = context.getString(
            R.string.tourist_waypoint_bearing,
            bearing.roundToInt().toString(),
            formatter.cardinal(bearing),
        )
        val source = when {
            reading.calibrationAdvised -> R.string.tourist_waypoint_calibrate
            reading.headingSource == HeadingSource.COMPASS -> R.string.tourist_waypoint_source_compass
            reading.headingSource == HeadingSource.COURSE -> R.string.tourist_waypoint_source_course
            else -> R.string.tourist_waypoint_source_none
        }
        return listOfNotNull(
            label.takeIf { it.isNotBlank() },
            bearingText,
            formatter.elevationDelta(reading.elevationDeltaMeters),
            context.getString(source),
        ).joinToString(DETAIL_SEPARATOR)
    }

    private fun tile(reading: TileValue, detail: String, visual: HeroVisual = HeroVisual.None): TouristTileContent =
        tileContent(
            context,
            R.drawable.ic_location,
            R.string.tourist_tile_waypoints,
            reading,
            detail,
            R.color.tourist_tile_bg_group_navigation,
            visual,
        )

    private companion object {
        const val DETAIL_SEPARATOR = " · "
    }
}
