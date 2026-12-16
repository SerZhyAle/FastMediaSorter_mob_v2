package com.sza.fastmediasorter.wear.complication

import android.content.ComponentName
import android.content.Context
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester
import com.sza.fastmediasorter.wear.domain.tourist.WearHikingReadingsRefresher
import com.sza.fastmediasorter.wear.domain.usecase.RequestWearComplicationRefreshUseCase
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/**
 * FMSAND-5669: redraws the four stand-alone hiking sources and every face slot, since any slot may hold a
 * hiking choice. A slot holding something else redraws the same value, which costs one request and no read
 * of a sensor.
 */
class NoLegalHikingReadingsRefresher @Inject constructor(
    @ApplicationContext private val context: Context,
) : WearHikingReadingsRefresher {

    override fun requestRefresh() {
        for (provider in HIKING_PROVIDERS + RequestWearComplicationRefreshUseCase.FACE_SLOT_BOUND_PROVIDERS) {
            ComplicationDataSourceUpdateRequester
                .create(context, ComponentName(context, provider))
                .requestUpdateAll()
        }
    }

    private companion object {
        val HIKING_PROVIDERS: List<Class<*>> = listOf(
            WearHikingSunComplicationService::class.java,
            WearHikingPressureComplicationService::class.java,
            WearHikingAltitudeComplicationService::class.java,
            WearHikingTripDistanceComplicationService::class.java,
        )
    }
}
