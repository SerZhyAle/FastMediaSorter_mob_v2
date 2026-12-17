package com.sza.fastmediasorter.domain.launcher

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes

/**
 * Display metadata for a launcher desktop gadget needed by preview surfaces in `src/main`
 * without importing `LauncherGadgetRegistry` from `src/launcherEnabled`.
 */
data class LauncherGadgetVisual(
    @StringRes val labelRes: Int,
    @DrawableRes val iconRes: Int,
    val iconTintable: Boolean,
)

/**
 * Capability seam resolving [LauncherGadgetVisual] by gadget key across launcher-enabled and
 * launcher-disabled product flavors.
 */
fun interface LauncherGadgetVisualProvider {
    fun visualFor(gadgetKey: String): LauncherGadgetVisual?
}
