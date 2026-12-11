package com.sza.fastmediasorter.ui.launcher.menu

import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.View
import androidx.annotation.ColorInt
import androidx.annotation.ColorRes
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.google.android.material.color.MaterialColors
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.launcher.AppCategoryColor

/**
 * S4976: the drawn side of [AppCategoryColor] - day and night tones from resources, the spoken name,
 * and the rounded fill a group tile or one of its expanded cells is painted with.
 *
 * The tile takes the full tone and the cells a lighter one, so a header stays distinct from its body
 * while both read as one group (COLLAPSIBLE-GROUP section 3 rule 1).
 */
object AppCategoryColorResources {

    private const val BODY_ALPHA = 0x8C

    @ColorRes
    fun colorRes(color: AppCategoryColor): Int = when (color) {
        AppCategoryColor.GREEN -> R.color.launcher_category_green
        AppCategoryColor.PURPLE -> R.color.launcher_category_purple
        AppCategoryColor.ORANGE -> R.color.launcher_category_orange
        AppCategoryColor.RED -> R.color.launcher_category_red
        AppCategoryColor.PINK -> R.color.launcher_category_pink
        AppCategoryColor.BLUE_GREY -> R.color.launcher_category_blue_grey
        AppCategoryColor.TEAL -> R.color.launcher_category_teal
        AppCategoryColor.BLUE -> R.color.launcher_category_blue
        AppCategoryColor.AMBER -> R.color.launcher_category_amber
        AppCategoryColor.LIGHT_BLUE -> R.color.launcher_category_light_blue
        AppCategoryColor.INDIGO -> R.color.launcher_category_indigo
        AppCategoryColor.LIME -> R.color.launcher_category_lime
        AppCategoryColor.BROWN -> R.color.launcher_category_brown
    }

    @StringRes
    fun nameRes(color: AppCategoryColor): Int = when (color) {
        AppCategoryColor.GREEN -> R.string.launcher_app_category_color_green
        AppCategoryColor.PURPLE -> R.string.launcher_app_category_color_purple
        AppCategoryColor.ORANGE -> R.string.launcher_app_category_color_orange
        AppCategoryColor.RED -> R.string.launcher_app_category_color_red
        AppCategoryColor.PINK -> R.string.launcher_app_category_color_pink
        AppCategoryColor.BLUE_GREY -> R.string.launcher_app_category_color_blue_grey
        AppCategoryColor.TEAL -> R.string.launcher_app_category_color_teal
        AppCategoryColor.BLUE -> R.string.launcher_app_category_color_blue
        AppCategoryColor.AMBER -> R.string.launcher_app_category_color_amber
        AppCategoryColor.LIGHT_BLUE -> R.string.launcher_app_category_color_light_blue
        AppCategoryColor.INDIGO -> R.string.launcher_app_category_color_indigo
        AppCategoryColor.LIME -> R.string.launcher_app_category_color_lime
        AppCategoryColor.BROWN -> R.string.launcher_app_category_color_brown
    }

    @ColorInt
    fun tileColor(view: View, color: AppCategoryColor): Int = ContextCompat.getColor(view.context, colorRes(color))

    /** A rounded fill with the pressed ripple kept on top, since the fill replaces the ripple background. */
    fun groupBackground(view: View, color: AppCategoryColor, isBody: Boolean): Drawable =
        tintedRipple(view, tileColor(view, color), isBody)

    /** S5320: neutral rounded card fill for uncategorized ("Other") groups so they match category tiles. */
    fun neutralGroupBackground(view: View, isBody: Boolean): Drawable =
        tintedRipple(
            view,
            MaterialColors.getColor(view, com.google.android.material.R.attr.colorSurfaceVariant),
            isBody,
        )

    private fun tintedRipple(view: View, @ColorInt tone: Int, isBody: Boolean): Drawable {
        val fill = GradientDrawable().apply {
            cornerRadius = view.resources.getDimension(R.dimen.margin_small)
            setColor(if (isBody) ColorUtils.setAlphaComponent(tone, BODY_ALPHA) else tone)
        }
        val ripple = MaterialColors.getColor(view, androidx.appcompat.R.attr.colorControlHighlight)
        return RippleDrawable(ColorStateList.valueOf(ripple), fill, null)
    }
}
