package com.sza.fastmediasorter.domain.model.launcher

import android.graphics.drawable.Drawable
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes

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
)

/** Miniature Screen-0 preview composed from the exact starter plan for a profile and grid. */
data class LauncherStarterPreview(
    val columns: Int,
    val visibleRows: Int,
    val tiles: List<LauncherStarterPreviewTile>,
)
