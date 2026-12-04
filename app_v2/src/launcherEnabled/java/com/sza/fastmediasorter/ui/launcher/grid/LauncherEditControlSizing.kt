package com.sza.fastmediasorter.ui.launcher.grid

import android.view.View
import android.view.ViewGroup
import androidx.core.view.updateLayoutParams
import com.sza.fastmediasorter.R

/**
 * S5193: hit bounds of a desktop cell's remove badge and resize handle. The box grows around a glyph that
 * keeps its size - real bounds rather than a touch delegate, so focus and hit area agree - and the dense
 * grid takes the compact floor of docs/ui/PHONE_SIZE_PROFILE.md.
 */
internal object LauncherEditControlSizing {

    /** The badge's glyph stays in the cell corner, so its box grows inward: start and bottom. */
    fun applyBadge(badge: View, compact: Boolean) {
        val growth = resize(badge, compact)
        badge.setPaddingRelative(growth, 0, 0, growth)
    }

    /** The handle's arrow stays centred in its box. */
    fun applyResizeHandle(handle: View, compact: Boolean) {
        val inset = resize(handle, compact) / 2
        handle.setPadding(inset, inset, inset, inset)
    }

    /** Sizes [control] to the target edge and returns how far that edge exceeds the glyph's. */
    private fun resize(control: View, compact: Boolean): Int {
        val resources = control.resources
        val target = resources.getDimensionPixelSize(
            if (compact) R.dimen.launcher_edit_target_size_compact else R.dimen.launcher_edit_target_size,
        )
        control.updateLayoutParams<ViewGroup.LayoutParams> {
            width = target
            height = target
        }
        return target - resources.getDimensionPixelSize(R.dimen.launcher_edit_badge_size)
    }
}
