package com.sza.fastmediasorter.ui.launcher.picker

import android.content.Context
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.graphics.drawable.DrawableCompat

/**
 * S5046: one picker glyph made of a base glyph and a small badge, for gadgets that would otherwise share
 * a base drawable (the speed and altitude charts). Built from drawables that already carry a meaning, so
 * no new icon file - and no icon-contract entry - is needed to tell two entries apart.
 *
 * The badge sits in the top-start corner because the chart glyph's line rises from bottom-left to
 * top-right and leaves that corner empty; a badge over the line would hide the part that says "chart".
 */
internal object GadgetBadgedIcon {

    /** Badge side as a share of the base glyph; below this a speedometer needle stops reading. */
    private const val BADGE_FRACTION = 0.42f

    /** Index of the badge in the two-layer drawable; the base glyph is layer 0. */
    private const val BADGE_LAYER = 1

    /**
     * Both layers are tinted with [tint]: the picker's `IconDrawable` path applies no tint of its own, and
     * the white-filled glyphs are invisible on the light surface without one.
     *
     * @return null when either drawable cannot be resolved, so the caller falls back to the plain glyph.
     */
    fun compose(
        context: Context,
        @DrawableRes baseRes: Int,
        @DrawableRes badgeRes: Int,
        @ColorInt tint: Int,
    ): Drawable? {
        val base = tinted(context, baseRes, tint)
        val badge = tinted(context, badgeRes, tint)
        if (base == null || badge == null) return null
        val side = (base.intrinsicWidth * BADGE_FRACTION).toInt().coerceAtLeast(1)
        return LayerDrawable(arrayOf(base, badge)).apply {
            setLayerGravity(BADGE_LAYER, Gravity.TOP or Gravity.START)
            setLayerSize(BADGE_LAYER, side, side)
        }
    }

    private fun tinted(context: Context, @DrawableRes res: Int, @ColorInt tint: Int): Drawable? =
        AppCompatResources.getDrawable(context, res)?.let { source ->
            DrawableCompat.wrap(source.mutate()).also { DrawableCompat.setTint(it, tint) }
        }
}
