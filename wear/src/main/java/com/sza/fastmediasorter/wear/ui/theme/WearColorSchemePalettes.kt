package com.sza.fastmediasorter.wear.ui.theme

import androidx.wear.compose.material.Colors
import com.sza.fastmediasorter.wear.domain.model.WearColorScheme
import com.sza.ui.wear.WearColorScheme as KitWearColorScheme

/** Maps the host persisted [WearColorScheme] onto the shared kit enum. */
internal fun WearColorScheme.toKitColorScheme(): KitWearColorScheme = when (this) {
    WearColorScheme.DARK -> KitWearColorScheme.DARK
    WearColorScheme.LIGHT -> KitWearColorScheme.LIGHT
    WearColorScheme.DARK_GREEN -> KitWearColorScheme.DARK_GREEN
    WearColorScheme.DARK_BLUE -> KitWearColorScheme.DARK_BLUE
    WearColorScheme.DARK_RED -> KitWearColorScheme.DARK_RED
    WearColorScheme.LIGHT_GREEN -> KitWearColorScheme.LIGHT_GREEN
    WearColorScheme.LIGHT_BLUE -> KitWearColorScheme.LIGHT_BLUE
    WearColorScheme.LIGHT_RED -> KitWearColorScheme.LIGHT_RED
}

/** The palette [scheme] is drawn in, delegated to `com.sza.ui:wear-kit-core`. */
fun paletteFor(scheme: WearColorScheme): Colors = com.sza.ui.wear.paletteFor(scheme.toKitColorScheme())
