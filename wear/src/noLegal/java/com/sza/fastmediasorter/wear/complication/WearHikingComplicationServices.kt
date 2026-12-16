package com.sza.fastmediasorter.wear.complication

import android.graphics.drawable.Icon
import androidx.annotation.StringRes
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.MonochromaticImage
import androidx.wear.watchface.complications.data.NoDataComplicationData
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService
import com.sza.fastmediasorter.wear.R
import com.sza.fastmediasorter.wear.domain.model.WearHikingReading
import dagger.Lazy
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * FMSAND-5669: one hiking reading as a stand-alone Wear OS complication source, for any face.
 *
 * Sideload only: the readings belong to Tourist, which the store edition withholds, so these services
 * live in the noLegal source set and its manifest rather than behind a capability check.
 */
@AndroidEntryPoint
abstract class BaseWearHikingComplicationService : SuspendingComplicationDataSourceService() {

    // Lazy and built on IO, as the face-slot services do (S4941).
    @Inject
    lateinit var hikingBuilder: Lazy<WearHikingComplicationDataBuilder>

    protected abstract val reading: WearHikingReading

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData {
        if (request.complicationType != ComplicationType.SHORT_TEXT) return NoDataComplicationData()
        val builder = withContext(Dispatchers.IO) { hikingBuilder.get() }
        return builder.build(reading, REQUEST_CODE_BASE + reading.ordinal)
    }

    override fun getPreviewData(type: ComplicationType): ComplicationData? {
        if (type != ComplicationType.SHORT_TEXT) return null
        val image = Icon.createWithResource(this, WearHikingReadingFormatter.iconOf(reading))
        return ShortTextComplicationData.Builder(
            text = PlainComplicationText.Builder(PREVIEW_TEXT).build(),
            contentDescription = PlainComplicationText.Builder(getString(labelOf(reading))).build(),
        )
            .setMonochromaticImage(MonochromaticImage.Builder(image).setAmbientImage(image).build())
            .build()
    }

    @StringRes
    private fun labelOf(reading: WearHikingReading): Int = when (reading) {
        WearHikingReading.SUN -> R.string.wear_hiking_label_sun
        WearHikingReading.PRESSURE -> R.string.wear_hiking_label_pressure
        WearHikingReading.ALTITUDE -> R.string.wear_hiking_label_altitude
        WearHikingReading.TRIP_DISTANCE -> R.string.wear_hiking_label_trip_distance
    }

    internal companion object {
        const val PREVIEW_TEXT = "--"

        // Clear of the 0..2 data providers, the 3558_00 + slot face slots and the screen-off code, so one
        // source's tap never takes over another's PendingIntent record.
        const val REQUEST_CODE_BASE = 5669_00
    }
}

@AndroidEntryPoint
class WearHikingSunComplicationService : BaseWearHikingComplicationService() {
    override val reading = WearHikingReading.SUN
}

@AndroidEntryPoint
class WearHikingPressureComplicationService : BaseWearHikingComplicationService() {
    override val reading = WearHikingReading.PRESSURE
}

@AndroidEntryPoint
class WearHikingAltitudeComplicationService : BaseWearHikingComplicationService() {
    override val reading = WearHikingReading.ALTITUDE
}

@AndroidEntryPoint
class WearHikingTripDistanceComplicationService : BaseWearHikingComplicationService() {
    override val reading = WearHikingReading.TRIP_DISTANCE
}
