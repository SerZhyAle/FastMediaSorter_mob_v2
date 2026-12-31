package com.sza.fastmediasorter.wear.ui.common

import androidx.compose.runtime.compositionLocalOf
import com.sza.fastmediasorter.wear.domain.model.WearGeometryMode
import com.sza.ui.wear.WearGeometryMode as KitWearGeometryMode

/**
 * S2773: the screen geometry in force, published to the whole screen tree.
 *
 * Defaults to [WearGeometryMode.STORE] so previews and test hosts always get Play-reviewed bounds.
 * `MainActivity` provides both this local and `com.sza.ui.wear.LocalWearGeometryMode` via [toKitGeometryMode].
 */
val LocalWearGeometryMode = compositionLocalOf { WearGeometryMode.STORE }

/** Maps the host persisted [WearGeometryMode] onto the shared kit enum. */
internal fun WearGeometryMode.toKitGeometryMode(): KitWearGeometryMode = when (this) {
    WearGeometryMode.STORE -> KitWearGeometryMode.STORE
    WearGeometryMode.ORIGINAL -> KitWearGeometryMode.ORIGINAL
}
