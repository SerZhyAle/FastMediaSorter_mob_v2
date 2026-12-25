package com.sza.fastmediasorter.ui.tourist.hikes.helpers

import android.content.Context
import android.text.format.DateFormat
import androidx.annotation.StringRes
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.tourist.TouristHike
import com.sza.fastmediasorter.ui.tourist.helpers.TouristTileValueFormatter
import java.util.Date

/**
 * FMSAND-5666: one hike as ordered `label: value` rows and as the plain text that sharing and the
 * saved file both carry.
 *
 * Units are read at render time from [valueFormatter], so a hike saved under metric reads in imperial
 * after a switch. A metric the hike does not have is left out rather than shown as zero (ADR-4).
 */
class TouristHikeTextRenderer(
    private val context: Context,
    private val valueFormatter: TouristTileValueFormatter,
) {

    data class Row(val label: String, val value: String)

    fun rows(hike: TouristHike): List<Row> = buildList {
        add(row(R.string.tourist_hike_label_distance, valueFormatter.tripDistance(hike.distanceMeters).joined()))
        add(row(R.string.tourist_hike_label_gain, valueFormatter.elevation(hike.gainMeters).joined()))
        add(row(R.string.tourist_hike_label_loss, valueFormatter.elevation(hike.lossMeters).joined()))
        add(row(R.string.tourist_hike_label_elapsed, valueFormatter.duration(hike.elapsedMillis)))
        if (hike.movingMillis > 0L) {
            add(row(R.string.tourist_hike_label_moving, valueFormatter.duration(hike.movingMillis)))
            val averageKmh = averageSpeedKmh(hike)
            add(row(R.string.tourist_hike_label_average_speed, valueFormatter.speed(averageKmh).joined()))
            add(row(R.string.tourist_hike_label_pace, valueFormatter.pace(averageKmh).joined()))
        }
        add(row(R.string.tourist_hike_label_max_speed, valueFormatter.speed(hike.maxSpeedKmh).joined()))
        hike.steps?.let { add(row(R.string.tourist_hike_label_steps, it.toString())) }
        add(row(R.string.tourist_hike_label_started, moment(hike.startedAtMillis)))
        add(row(R.string.tourist_hike_label_finished, moment(hike.endedAtMillis)))
    }

    /** Title, date and rows joined with LF - the export writer normalises nothing else. */
    fun toText(hike: TouristHike): String {
        val lines = listOf(hike.title, moment(hike.endedAtMillis), "") +
            rows(hike).map { "${it.label}: ${it.value}" }
        return lines.joinToString(LINE_BREAK)
    }

    // The device date and clock settings, not the unit system: a 12-hour phone reads 12-hour here too.
    fun moment(epochMillis: Long): String {
        val date = Date(epochMillis)
        return "${DateFormat.getDateFormat(context).format(date)} ${DateFormat.getTimeFormat(context).format(date)}"
    }

    private fun row(@StringRes label: Int, value: String) = Row(context.getString(label), value)

    private fun averageSpeedKmh(hike: TouristHike): Float =
        (hike.distanceMeters / hike.movingMillis * MILLIS_PER_HOUR / METRES_PER_KILOMETRE).toFloat()

    private companion object {
        const val LINE_BREAK = "\n"
        const val MILLIS_PER_HOUR = 3_600_000.0
        const val METRES_PER_KILOMETRE = 1_000.0
    }
}
