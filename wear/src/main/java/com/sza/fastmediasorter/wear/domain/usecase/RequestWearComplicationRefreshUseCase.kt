package com.sza.fastmediasorter.wear.domain.usecase

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester
import com.sza.fastmediasorter.wear.MainActivity
import com.sza.fastmediasorter.wear.complication.BaseWearFaceSlotComplicationService
import com.sza.fastmediasorter.wear.complication.WearClockStyleComplicationService
import com.sza.fastmediasorter.wear.complication.WearFacePhotoComplicationService
import com.sza.fastmediasorter.wear.complication.WearFaceSlot1ComplicationService
import com.sza.fastmediasorter.wear.complication.WearFaceSlot2ComplicationService
import com.sza.fastmediasorter.wear.complication.WearFaceSlot3ComplicationService
import com.sza.fastmediasorter.wear.complication.WearFaceSlot4ComplicationService
import com.sza.fastmediasorter.wear.complication.WearFaceSlot5ComplicationService
import com.sza.fastmediasorter.wear.complication.WearFaceSlot6ComplicationService
import com.sza.fastmediasorter.wear.complication.WearFavouritesComplicationService
import com.sza.fastmediasorter.wear.complication.WearLastResourceComplicationService
import com.sza.fastmediasorter.wear.complication.WearScreenOffComplicationService
import com.sza.fastmediasorter.wear.domain.model.WearComplicationKind
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/**
 * S2047: requests the Wear OS system to update a complication when its underlying data changes.
 *
 * NOW_PLAYING is intentionally rejected because it uses platform polling (300s update period)
 * to avoid exceeding the documented complication update budget during frequent track changes.
 */
class RequestWearComplicationRefreshUseCase @Inject constructor(
    @ApplicationContext private val context: Context
) {

    operator fun invoke(kind: WearComplicationKind) {
        if (kind == WearComplicationKind.NOW_PLAYING) {
            // Strategic §4.4: NOW_PLAYING uses platform polling; manual update pushes are refused.
            return
        }

        val serviceClass = when (kind) {
            WearComplicationKind.LAST_RESOURCE -> WearLastResourceComplicationService::class.java
            WearComplicationKind.FAVOURITES_COUNT -> WearFavouritesComplicationService::class.java
            WearComplicationKind.NOW_PLAYING -> return
        }

        ComplicationDataSourceUpdateRequester
            .create(context, ComponentName(context, serviceClass))
            .requestUpdate()

        // S4944: any of the six watch-face button slots may also be showing this app-data item.
        for (slotProvider in FACE_SLOT_BOUND_PROVIDERS) {
            ComplicationDataSourceUpdateRequester
                .create(context, ComponentName(context, slotProvider))
                .requestUpdateAll()
        }
    }

    /**
     * S3707: the watch face's hidden style slot carries the app backdrop, and its provider declares no
     * polling, so a backdrop change on the watch has to ask for the update itself. S3708: the photo slot
     * shows or clears with the same change, and a frame delivery re-stores the IMAGE mode, so it passes
     * through here too.
     */
    fun refreshWatchFaceStyle() {
        for (service in WATCH_FACE_PROVIDERS) {
            ComplicationDataSourceUpdateRequester
                .create(context, ComponentName(context, service))
                .requestUpdateAll()
        }
    }

    /** S4940: the phone band rides the style slot alone, so a battery report leaves the photo slot untouched. */
    fun refreshPhoneBatteryBand() {
        ComplicationDataSourceUpdateRequester
            .create(context, ComponentName(context, WearClockStyleComplicationService::class.java))
            .requestUpdateAll()
    }

    /** S5265: updates only the watch-face slots currently showing the dual battery option. */
    fun refreshFaceSlots(slots: Collection<Int>) {
        for (slot in slots) {
            val provider = FACE_SLOT_PROVIDERS.getOrNull(slot - 1) ?: continue
            ComplicationDataSourceUpdateRequester
                .create(context, ComponentName(context, provider))
                .requestUpdateAll()
        }
    }

    /**
     * S4939: a tap action is a PendingIntent record the system can drop (a force-stop is the documented
     * case) while the face keeps the data it was handed. A provider with no update period is never asked
     * again, so its button stays dead unless the app asks. A live record is left alone.
     */
    fun restoreDroppedTapActions() {
        for ((provider, requestCode) in STATIC_TAP_PROVIDERS) {
            val alive = hasTapRecord(requestCode)
            if (!alive) {
                ComplicationDataSourceUpdateRequester
                    .create(context, ComponentName(context, provider))
                    .requestUpdateAll()
            }
        }
    }

    // Extras are not part of a PendingIntent's identity, so the bare activity intent matches the provider's.
    private fun hasTapRecord(requestCode: Int): Boolean = PendingIntent.getActivity(
        context,
        requestCode,
        Intent(context, MainActivity::class.java),
        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
    ) != null

    companion object {
        /** The six watch-face button slot providers, in 1-based slot order. */
        val FACE_SLOT_PROVIDERS: List<Class<*>> = listOf(
            WearFaceSlot1ComplicationService::class.java,
            WearFaceSlot2ComplicationService::class.java,
            WearFaceSlot3ComplicationService::class.java,
            WearFaceSlot4ComplicationService::class.java,
            WearFaceSlot5ComplicationService::class.java,
            WearFaceSlot6ComplicationService::class.java
        )

        /**
         * Every component a face button can be bound to: a face chosen before the top-right zone got its
         * slot-6 default stays bound to the Screen off provider, which serves the same choice.
         */
        val FACE_SLOT_BOUND_PROVIDERS: List<Class<*>> =
            FACE_SLOT_PROVIDERS + WearScreenOffComplicationService::class.java

        /** Providers with a tap action and no update period (plus the six face slots), each with its request code. */
        private val STATIC_TAP_PROVIDERS: List<Pair<Class<*>, Int>> = listOf(
            WearScreenOffComplicationService::class.java to WearScreenOffComplicationService.REQUEST_CODE,
            WearLastResourceComplicationService::class.java to WearComplicationKind.LAST_RESOURCE.ordinal,
            WearFavouritesComplicationService::class.java to WearComplicationKind.FAVOURITES_COUNT.ordinal
        ) + FACE_SLOT_PROVIDERS.mapIndexed { index, provider ->
            provider to (BaseWearFaceSlotComplicationService.REQUEST_CODE_BASE + index + 1)
        }

        /** The providers bound to the watch face's hidden slots, which follow the backdrop together. */
        val WATCH_FACE_PROVIDERS: List<Class<*>> = listOf(
            WearClockStyleComplicationService::class.java,
            WearFacePhotoComplicationService::class.java
        )
    }
}
