package com.sza.fastmediasorter.wear.complication

import android.graphics.drawable.Icon
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.MonochromaticImage
import androidx.wear.watchface.complications.data.MonochromaticImageComplicationData
import androidx.wear.watchface.complications.data.NoDataComplicationData
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import com.sza.fastmediasorter.wear.R
import dagger.hilt.android.AndroidEntryPoint
import timber.log.Timber

/**
 * S4018 / S4944: the provider the product face bound to its top-right zone before that zone got
 * [WearFaceSlot6ComplicationService] as its default.
 *
 * The watch keeps a face instance's bindings and applies a slot's DefaultProviderPolicy only when the
 * face is chosen afresh, so every face already in use stays bound here. Serving the phone's top-right
 * (slot 6) choice from this component is the only way that choice reaches such a face; slot 6 defaults
 * to Screen off, so a face nobody reconfigured looks as before. Such a face asks for the icon-only type,
 * which gets the chosen option's glyph and tap.
 */
@AndroidEntryPoint
class WearScreenOffComplicationService : BaseWearFaceSlotComplicationService() {

    override val slot: Int = TOP_RIGHT_SLOT

    override val tapRequestCode: Int = REQUEST_CODE

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData {
        if (request.complicationType != ComplicationType.MONOCHROMATIC_IMAGE) {
            return super.onComplicationRequest(request)
        }
        Timber.d("S4944: screen-off provider serves slot 6 as icon only")
        return iconOnly(slotShortText())
    }

    override fun getPreviewData(type: ComplicationType): ComplicationData? {
        if (type == ComplicationType.MONOCHROMATIC_IMAGE) return screenOffPreview()
        return super.getPreviewData(type)
    }

    // The face keeps the type it bound with, so a value such as the battery level has no field here and
    // stays in the description only. A choice that draws nothing empties the zone as it does elsewhere.
    private fun iconOnly(data: ComplicationData): ComplicationData {
        val choice = data as? ShortTextComplicationData
        val image = choice?.monochromaticImage
        val description = choice?.contentDescription
        return if (choice == null || image == null || description == null) {
            NoDataComplicationData()
        } else {
            MonochromaticImageComplicationData.Builder(image, description)
                .setTapAction(choice.tapAction)
                .build()
        }
    }

    private fun screenOffPreview(): ComplicationData {
        val icon = Icon.createWithResource(this, R.drawable.ic_night_mode)
        val image = MonochromaticImage.Builder(icon).setAmbientImage(icon).build()
        val description = PlainComplicationText.Builder(getString(R.string.wear_screen_off)).build()
        return MonochromaticImageComplicationData.Builder(image, description).build()
    }

    companion object {
        // Clear of the stand-alone providers' 0..2 and the face slots' 355801..355806.
        const val REQUEST_CODE = 4018_00
        private const val TOP_RIGHT_SLOT = 6
    }
}
