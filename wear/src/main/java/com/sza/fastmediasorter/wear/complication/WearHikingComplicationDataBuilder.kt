package com.sza.fastmediasorter.wear.complication

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.MonochromaticImage
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import com.sza.fastmediasorter.wear.MainActivity
import com.sza.fastmediasorter.wear.domain.model.WearHikingReading
import com.sza.fastmediasorter.wear.domain.model.WearLaunchTarget
import com.sza.fastmediasorter.wear.domain.model.writeTo
import com.sza.fastmediasorter.wear.domain.repository.WearPreferencesRepository
import com.sza.fastmediasorter.wear.domain.usecase.LoadWearHikingReadingUseCase
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/**
 * FMSAND-5669: one hiking reading as complication data. A face slot holding a `hike:` choice and the
 * stand-alone hiking source draw the same reading the same way because both come here.
 *
 * Always a short text, never null or the EMPTY type, for the reason the KDoc of
 * [BaseWearFaceSlotComplicationService] records: every reading has a drawable empty state of its own.
 */
class WearHikingComplicationDataBuilder @Inject constructor(
    @ApplicationContext private val context: Context,
    private val loadReading: LoadWearHikingReadingUseCase,
    private val preferences: WearPreferencesRepository,
) {

    suspend fun build(reading: WearHikingReading, tapRequestCode: Int): ComplicationData {
        Timber.d("FMSAND-5669: hiking complication requested for $reading")
        // The barometer wait and the store reads stay off the main thread the service answers on.
        val (unitSystem, value) = withContext(Dispatchers.IO) {
            preferences.unitSystem.first() to loadReading(reading)
        }
        val text = WearHikingReadingFormatter(context.resources, unitSystem).format(reading, value)
        val intent = Intent(context, MainActivity::class.java).apply {
            WearLaunchTarget.TouristFocus(text.focus).writeTo(this)
        }
        // Extras do not count toward PendingIntent identity, so each caller passes its own request code.
        val tap = PendingIntent.getActivity(
            context,
            tapRequestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val image = Icon.createWithResource(context, text.icon)
        return ShortTextComplicationData.Builder(
            text = PlainComplicationText.Builder(text.shortText).build(),
            contentDescription = PlainComplicationText.Builder(text.contentDescription).build(),
        )
            .setMonochromaticImage(MonochromaticImage.Builder(image).setAmbientImage(image).build())
            .setTapAction(tap)
            .build()
    }
}
