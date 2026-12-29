package com.sza.fastmediasorter.wear.ui.common

import android.content.Context
import androidx.annotation.StringRes
import com.sza.fastmediasorter.wear.R

/**
 * Maps DEVICE-EXCHANGE wire `product` values to item CX display names on the watch, falling back to
 * the raw `product` token when unknown (section 6.1 and 1.44 section 68 item JA DN-3).
 */
internal object WearDeviceProductWords {

    fun program(context: Context, product: String?): String? {
        val raw = product?.trim()?.takeIf(String::isNotEmpty) ?: return null
        return knownProgramNameRes(raw)?.let(context::getString) ?: raw
    }

    @StringRes
    internal fun knownProgramNameRes(product: String): Int? = when (product) {
        "fms-android" -> R.string.wear_exchange_program_fms_android
        "fms-wear" -> R.string.wear_exchange_program_fms_wear
        "fms-windows" -> R.string.wear_exchange_program_fms_windows
        "fms-web" -> R.string.wear_exchange_program_fms_web
        "streamsplayer-android" -> R.string.wear_exchange_program_streamsplayer_android
        "streamsplayer-wear" -> R.string.wear_exchange_program_streamsplayer_wear
        "streamsplayer-windows" -> R.string.wear_exchange_program_streamsplayer_windows
        "cyrflip-windows" -> R.string.wear_exchange_program_cyrflip_windows
        "filedo-windows" -> R.string.wear_exchange_program_filedo_windows
        else -> null
    }
}
