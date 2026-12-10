package com.sza.fastmediasorter.ui.common.widget

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.InsetDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.annotation.DrawableRes
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.content.res.use
import androidx.core.view.children
import com.google.android.material.appbar.MaterialToolbar
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.utils.dimenIgnoringFontScale
import com.sza.fastmediasorter.utils.keepLongestWordOnOneLine

/**
 * S3248: the app's single toolbar entry point, styled by
 * `Widget.FastMediaSorter.Toolbar.Primary` or `.Flat`.
 *
 * Back navigation had three independent idioms - `setSupportActionBar` plus
 * `setDisplayHomeAsUpEnabled`, a hand-written `setNavigationOnClickListener`, and a bespoke back
 * button - so a predictive-back or dispatcher change had to be repeated in every host. [setUpNavigation]
 * routes them all through `onBackPressedDispatcher`, which is the only path that honours the
 * callbacks a host already registered.
 *
 * S4460: `app:stbTitleIcon` puts the feature glyph between the back arrow and the title, as the
 * toolbar logo. The tint is applied explicitly from `stbTitleIconTint` (set by the style) because the
 * glyph vectors carry a baked-in `colorControlNormal` tint, which reads dark on the coloured Primary bar.
 */
class StandardToolbar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.appcompat.R.attr.toolbarStyle,
) : MaterialToolbar(context, attrs, defStyleAttr) {

    /**
     * S5042: the colour this bar's style declares for its icons (`stbTitleIconTint`), null when the
     * style declares none. Menu glyphs carry the same baked-in `colorControlNormal` tint as the title
     * icon, so an action that must match the back arrow takes its tint from here, not from the theme.
     */
    var barIconTint: ColorStateList? = null
        private set

    /**
     * True when styled as `Widget.FastMediaSorter.Toolbar.Primary` (filled with `colorPrimary`).
     * `FocusDecorationController` checks this so controls inside a primary toolbar get a high-contrast
     * `colorOnPrimary` focus ring instead of an invisible `colorPrimary` one.
     */
    var usesPrimarySurface: Boolean = false
        private set

    init {
        context.obtainStyledAttributes(attrs, R.styleable.StandardToolbar, defStyleAttr, 0).use { typedArray ->
            barIconTint = typedArray.getColorStateList(R.styleable.StandardToolbar_stbTitleIconTint)
            usesPrimarySurface = typedArray.getBoolean(R.styleable.StandardToolbar_stbPrimarySurface, false)
            val iconRes = typedArray.getResourceId(R.styleable.StandardToolbar_stbTitleIcon, 0)
            if (iconRes != 0) {
                applyTitleIcon(iconRes, barIconTint)
            }
        }
    }

    /** Zero until this class's initializers run: `Toolbar` calls [setTitle] from its own constructor. */
    private var titleMaxLines = 1

    fun setUpNavigation(activity: ComponentActivity) {
        setNavigationOnClickListener { activity.onBackPressedDispatcher.onBackPressed() }
    }

    /**
     * S5045: lets the title wrap onto up to [maxLines] lines instead of being cut to "System infor.." at
     * a large system font scale. The platform `Toolbar` builds its title view single-line and ellipsised,
     * and builds it again after an empty title removed it, so the cap is re-applied from [setTitle].
     * A word wider than the room left is shrunk to fit, never below a floor that ignores the font scale,
     * rather than split in the middle. A toolbar that never calls this keeps the single-line title.
     */
    fun wrapTitle(maxLines: Int) {
        titleMaxLines = maxLines
        applyTitleWrap()
    }

    override fun setTitle(title: CharSequence?) {
        super.setTitle(title)
        applyTitleWrap()
    }

    private fun applyTitleWrap() {
        if (titleMaxLines <= 1) return
        val shown = title?.toString()
        val view = children.filterIsInstance<TextView>().firstOrNull { it.text.toString() == shown } ?: return
        view.setSingleLine(false)
        view.maxLines = titleMaxLines
        view.ellipsize = TextUtils.TruncateAt.END
        view.keepLongestWordOnOneLine(resources.dimenIgnoringFontScale(R.dimen.text_size_small))
    }

    private fun applyTitleIcon(@DrawableRes iconRes: Int, tint: ColorStateList?) {
        val icon = AppCompatResources.getDrawable(context, iconRes)?.mutate() ?: return
        tint?.let { icon.setTintList(it) }
        val gap = resources.getDimensionPixelSize(R.dimen.toolbar_title_icon_gap)
        logo = InsetDrawable(icon, 0, 0, gap, 0)
    }
}
