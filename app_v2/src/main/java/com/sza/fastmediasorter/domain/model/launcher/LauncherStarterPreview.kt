package com.sza.fastmediasorter.domain.model.launcher

import android.graphics.drawable.Drawable
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import com.sza.fastmediasorter.domain.model.AppSettings

/** One rendered tile on the miniature Screen-0 starter preview. */
data class LauncherStarterPreviewTile(
    val kind: LauncherCellKind,
    val renderRow: Int,
    val renderCol: Int,
    val spanW: Int,
    val spanH: Int,
    val isFoldedSection: Boolean,
    val label: String,
    @DrawableRes val iconRes: Int? = null,
    val iconDrawable: Drawable? = null,
    @ColorRes val accentRes: Int? = null,
    val iconTintable: Boolean = false,
    val packedSlotIndex: Int = 0,
    val packedSlotCount: Int = 0,
)

/** Miniature Screen-0 preview composed from the exact starter plan for a profile and grid. */
data class LauncherStarterPreview(
    val columns: Int,
    val visibleRows: Int,
    val tiles: List<LauncherStarterPreviewTile>,
    val taskbarRows: Int = DEFAULT_TASKBAR_ROWS,
    val taskbarPlacement: String = AppSettings.LAUNCHER_TASKBAR_PLACEMENT_BOTTOM,
) {
    companion object {
        const val DEFAULT_TASKBAR_ROWS = 1
    }
}
