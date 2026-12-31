package com.sza.fastmediasorter.ui.streams.helpers

import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.ActionMenuView
import androidx.core.view.isVisible
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.textfield.TextInputLayout
import com.sza.fastmediasorter.R

/**
 * S0940/FMSAND-6038: relocates the streams search/filter/sort control group between two host slots.
 *
 * Portrait keeps the group under the toolbar as two rows - a full-width search field above the
 * buttons, because one row leaves the field no room for its placeholder. Landscape moves it as one row
 * into the in-header host when the toolbar fits the non-title chrome, menu, and unclipped control row;
 * when the toolbar is too narrow (for example 8-inch tablets and phones beside the labelled S1473
 * commands), it stays under the toolbar as a single horizontal row so no filter or sort button clips.
 * The streams window handles orientation config changes without recreating (S0692, so a live stream is
 * not torn down), therefore placement is done programmatically here rather than via a layout swap.
 *
 * This manager moves `streamControls` and nothing else. Curated collections are picked in the filter
 * dialog (S2669), not in a strip, so the header host keeps its one control row.
 *
 * In the header slot the group must not stretch: a full-width search field covers the toolbar
 * title, and its outlined box is unreadable on the primary-colored toolbar. In-toolbar mode therefore
 * pins the search field to a fixed width and fills its box with colorSurface; below-toolbar modes
 * restore the original surface look (weighted single row in landscape, full-width in portrait). The
 * filter/sort icons likewise swap to colorOnPrimary only when placed in the primary toolbar.
 */
class StreamsControlsPlacementManager(
    private val controls: View,
    private val headerHost: ViewGroup,
    private val searchField: TextInputLayout,
    private val buttons: View,
    // S1473/FMSAND-6038: the media-kind icons live in this row but their tint depends on which facet is
    // active, which this manager does not know - so it reports whether the row sits in the primary
    // toolbar (true) or below it on the surface (false) instead of painting them.
    private val onOrientationApplied: (Boolean) -> Unit = {},
) {
    // Captured before the first relocation, while the group still sits in its portrait slot.
    private val belowParent: ViewGroup? = controls.parent as? ViewGroup
    private val belowIndex: Int = belowParent?.indexOfChild(controls) ?: -1
    private val toolbar: ViewGroup? = headerHost.parent as? ViewGroup
    private val portraitSearchBoxColor: Int = searchField.boxBackgroundColor
    private val portraitBoxStrokeColor: Int = searchField.boxStrokeColor
    private val filterButton: MaterialButton? = controls.findViewById(R.id.btnFilter)
    private val sortButton: MaterialButton? = controls.findViewById(R.id.btnSort)
    private val portraitIconTint: ColorStateList? = filterButton?.iconTint

    private var isLandscape: Boolean = false
    private var appliedInToolbar: Boolean? = null
    private var appliedHorizontal: Boolean? = null
    private var pendingReevaluate: Boolean = false
    private var observedMenuView: View? = null

    var isInToolbar: Boolean = false
        private set

    private val layoutListener = View.OnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
        if (isLandscape && (left != oldLeft || right != oldRight)) {
            scheduleReevaluate()
        }
    }

    init {
        toolbar?.let(::attachLayoutListener)
        observeActionMenuView()
    }

    fun applyForOrientation(isLandscape: Boolean) {
        this.isLandscape = isLandscape
        observeActionMenuView()
        val inToolbar = isLandscape && canFitInToolbar()
        applyPlacement(inToolbar = inToolbar, isHorizontal = isLandscape, notifyAlways = true)
        val needsReevaluate = isLandscape && toolbar != null && (
            toolbar.width == 0 || toolbar.isLayoutRequested || observedMenuView?.isLayoutRequested == true
            )
        if (needsReevaluate) {
            scheduleReevaluate()
        }
    }

    fun detach() {
        toolbar?.let(::detachLayoutListener)
        observedMenuView?.let(::detachLayoutListener)
        observedMenuView = null
    }

    private fun attachLayoutListener(view: View) {
        view.addOnLayoutChangeListener(layoutListener)
    }

    private fun detachLayoutListener(view: View) {
        view.removeOnLayoutChangeListener(layoutListener)
    }

    private fun scheduleReevaluate() {
        val host = toolbar ?: return
        if (pendingReevaluate || !host.isAttachedToWindow) return
        pendingReevaluate = true
        host.post {
            pendingReevaluate = false
            if (!isLandscape || !host.isAttachedToWindow) return@post
            observeActionMenuView()
            applyPlacement(inToolbar = canFitInToolbar(), isHorizontal = true, notifyAlways = false)
        }
    }

    private fun observeActionMenuView() {
        val host = toolbar ?: return
        val menuView = (0 until host.childCount)
            .map(host::getChildAt)
            .firstOrNull { it is ActionMenuView }
        if (menuView != null && menuView !== observedMenuView) {
            observedMenuView?.let(::detachLayoutListener)
            observedMenuView = menuView
            attachLayoutListener(menuView)
        }
    }

    private fun canFitInToolbar(): Boolean {
        val host = toolbar ?: return false
        return if (host.width <= 0 || host.isLayoutRequested || observedMenuView?.isLayoutRequested == true) {
            isInToolbar && host.width > 0
        } else {
            val clearance = controls.resources.getDimensionPixelSize(R.dimen.margin_medium)
            val available = host.width - host.paddingLeft - host.paddingRight - nonHostToolbarWidth(host) - clearance
            desiredHorizontalControlsWidth() <= available
        }
    }

    private fun nonHostToolbarWidth(host: ViewGroup): Int {
        var total = 0
        for (i in 0 until host.childCount) {
            val child = host.getChildAt(i)
            // Skip TextView title/subtitle because they collapse when headerHost occupies the bar.
            if (child === headerHost || child.visibility == View.GONE || child is TextView) continue
            val margins = (child.layoutParams as? ViewGroup.MarginLayoutParams)
                ?.let { it.leftMargin + it.rightMargin } ?: 0
            total += child.measuredWidth + margins
        }
        return total
    }

    private fun desiredHorizontalControlsWidth(): Int {
        val searchWidth = searchField.resources.getDimensionPixelSize(R.dimen.streams_header_search_width)
        val searchMargins = (searchField.layoutParams as? ViewGroup.MarginLayoutParams)
            ?.let { it.leftMargin + it.rightMargin } ?: 0
        // Measure UNSPECIFIED so a previously clipped button row never feeds back a shrunk width.
        val unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        buttons.measure(unspecified, unspecified)
        val buttonsMargins = (buttons.layoutParams as? ViewGroup.MarginLayoutParams)
            ?.let { it.leftMargin + it.rightMargin } ?: 0
        val buttonsWidth = buttons.measuredWidth + buttonsMargins
        return controls.paddingLeft + controls.paddingRight + searchWidth + searchMargins + buttonsWidth
    }

    private fun applyPlacement(inToolbar: Boolean, isHorizontal: Boolean, notifyAlways: Boolean) {
        val targetParent: ViewGroup = if (inToolbar) headerHost else (belowParent ?: return)
        val placementChanged = appliedInToolbar != inToolbar || appliedHorizontal != isHorizontal
        if (controls.parent !== targetParent) {
            reparentControls(inToolbar = inToolbar)
        }
        if (placementChanged) {
            applySearchFieldStyle(inToolbar = inToolbar, isHorizontal = isHorizontal)
            applyIconTint(inToolbar = inToolbar)
            appliedInToolbar = inToolbar
            appliedHorizontal = isHorizontal
        }
        isInToolbar = inToolbar
        headerHost.isVisible = inToolbar
        if (notifyAlways || placementChanged) {
            onOrientationApplied(inToolbar)
        }
    }

    private fun reparentControls(inToolbar: Boolean) {
        // Detaching controls clears focus from whichever button held it; restore non-search focus
        // after reparenting so focus does not drop onto etSearch and pop open the soft keyboard.
        val focusedBefore = controls.findFocus()
        (controls.parent as? ViewGroup)?.removeView(controls)
        if (inToolbar) {
            // Wrap so the toolbar title stays visible left of the group when room remains.
            headerHost.addView(
                controls,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        } else {
            val index = belowIndex.coerceIn(0, belowParent?.childCount ?: 0)
            belowParent?.addView(
                controls,
                index,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        if (focusedBefore != null && focusedBefore !== searchField.editText) {
            focusedBefore.requestFocus()
        }
    }

    private fun applySearchFieldStyle(inToolbar: Boolean, isHorizontal: Boolean) {
        (controls as? LinearLayout)?.orientation =
            if (isHorizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        val lp = searchField.layoutParams as? LinearLayout.LayoutParams ?: return
        when {
            inToolbar -> {
                lp.width = searchField.resources.getDimensionPixelSize(R.dimen.streams_header_search_width)
                lp.weight = 0f
                searchField.boxBackgroundColor =
                    MaterialColors.getColor(searchField, com.google.android.material.R.attr.colorSurface)
                // Keep the focused outline high-contrast against the primary-colored toolbar.
                searchField.setBoxStrokeColorStateList(
                    ColorStateList.valueOf(
                        MaterialColors.getColor(searchField, com.google.android.material.R.attr.colorOnPrimary)
                    )
                )
            }
            isHorizontal -> {
                lp.width = 0
                lp.weight = 1f
                restorePortraitSearchStyle()
            }
            else -> {
                lp.width = ViewGroup.LayoutParams.MATCH_PARENT
                lp.weight = 0f
                restorePortraitSearchStyle()
            }
        }
        searchField.layoutParams = lp
        val buttonsLp = buttons.layoutParams as? LinearLayout.LayoutParams
        if (buttonsLp != null) {
            buttonsLp.gravity = if (isHorizontal) Gravity.CENTER_VERTICAL else Gravity.END
            buttons.layoutParams = buttonsLp
        }
    }

    private fun restorePortraitSearchStyle() {
        searchField.boxBackgroundColor = portraitSearchBoxColor
        searchField.boxStrokeColor = portraitBoxStrokeColor
    }

    private fun applyIconTint(inToolbar: Boolean) {
        val tint = if (inToolbar) {
            ColorStateList.valueOf(
                MaterialColors.getColor(controls, com.google.android.material.R.attr.colorOnPrimary)
            )
        } else {
            portraitIconTint
        }
        filterButton?.iconTint = tint
        sortButton?.iconTint = tint
    }
}
