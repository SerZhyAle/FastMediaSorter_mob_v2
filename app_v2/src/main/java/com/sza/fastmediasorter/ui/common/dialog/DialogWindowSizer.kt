package com.sza.fastmediasorter.ui.common.dialog

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.view.ViewGroup
import androidx.annotation.DimenRes
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.sza.fastmediasorter.R

/**
 * Single source of truth for a floating dialog's window width, clamped between
 * `@dimen/dialog_min_width` and `@dimen/dialog_max_width` (S3242).
 *
 * Replaces per-dialog `window?.setLayout(..)` calls that each computed a screen-width
 * fraction independently and never respected a shared minimum/maximum.
 */
object DialogWindowSizer {

    /**
     * Resolves the dialog window width in pixels for the current screen width, clamped to the
     * shared min/max bounds so a phone in landscape does not stretch a dialog edge to edge and a
     * narrow screen does not shrink it below a usable minimum.
     *
     * [wide] raises the ceiling to `@dimen/dialog_wide_max_width` for a dialog whose content is a
     * grid of chips that wraps badly inside the shared phone ceiling (S4846). It never lowers the
     * shared ceiling, so a tablet that already allows more keeps it.
     *
     * [maxWidthRes] names a dialog's own per-configuration ceiling token (the Browse filter's
     * `@dimen/dialog_filter_max_width`) and replaces both ceilings above; the minimum still applies.
     */
    fun resolveWidthPx(resources: Resources, wide: Boolean = false, @DimenRes maxWidthRes: Int? = null): Int {
        val minWidth = resources.getDimensionPixelSize(R.dimen.dialog_min_width)
        val sharedMaxWidth = resources.getDimensionPixelSize(R.dimen.dialog_max_width)
        val maxWidth = when {
            maxWidthRes != null -> resources.getDimensionPixelSize(maxWidthRes)
            wide -> maxOf(sharedMaxWidth, resources.getDimensionPixelSize(R.dimen.dialog_wide_max_width))
            else -> sharedMaxWidth
        }
        val screenWidth = resources.displayMetrics.widthPixels
        return screenWidth.coerceIn(minWidth, maxWidth)
    }

    /**
     * [fraction] of the screen height, never taller than what the host window leaves between its system
     * bars and cutout: on a sideways phone the fraction alone put a dialog's pinned buttons under the
     * navigation handle (S5341).
     */
    fun resolveBoundedHeightPx(context: Context, fraction: Double): Int {
        val screenHeight = context.resources.displayMetrics.heightPixels
        val bars = findActivity(context)?.window?.decorView
            ?.let(ViewCompat::getRootWindowInsets)
            ?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        val usableHeight = screenHeight - (bars?.top ?: 0) - (bars?.bottom ?: 0)
        return minOf((screenHeight * fraction).toInt(), usableHeight)
    }

    // A Dialog's context is a theme wrapper around the host, so the activity sits somewhere down the chain.
    private tailrec fun findActivity(context: Context): Activity? = when (context) {
        is Activity -> context
        is ContextWrapper -> findActivity(context.baseContext)
        else -> null
    }

    /** Applies the shared width; callers may supply a height already bounded by system insets. */
    fun applyTo(
        dialog: Dialog,
        height: Int = ViewGroup.LayoutParams.WRAP_CONTENT,
        wide: Boolean = false,
        @DimenRes maxWidthRes: Int? = null,
    ) {
        val window = dialog.window ?: return
        window.setLayout(resolveWidthPx(dialog.context.resources, wide, maxWidthRes), height)
    }
}
