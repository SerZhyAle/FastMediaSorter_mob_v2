package com.sza.fastmediasorter.ui.main.helpers

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.MenuItemCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.sza.fastmediasorter.R

/**
 * Manages the main window dropdown menu display using a multi-column bounded popup.
 *
 * When the dropdown menu contains many items (> 8), renders them in a 2-column grid and caps the
 * height to the screen's safe bounds, ensuring all items fit without being cut off.
 *
 * FMSAND-5774: separates overflowed top-bar actions (order == 0) from subprograms (order > 0)
 * with a full-span divider and "Programs" caption when both groups are present, and highlights
 * the "More programs.." entry so hidden subprograms remain easy to discover.
 */
class MainDropdownMenuPopupManager {

    private val gridPopup = BoundedGridPopupManager()

    fun show(
        activity: AppCompatActivity,
        anchor: View,
        items: List<MenuItem>,
        onItemClicked: (Int) -> Unit
    ) {
        dismiss()
        if (items.isEmpty()) return

        val inflater = LayoutInflater.from(activity)
        val columnCount = if (items.size > MAX_ITEMS_SINGLE_COLUMN) 2 else 1
        val barActions = items.filter { it.order == BAR_ACTION_ORDER }
        val programItems = items.filter { it.order != BAR_ACTION_ORDER }
        val splitSections = barActions.isNotEmpty() && programItems.isNotEmpty()

        gridPopup.show(
            anchor = anchor,
            columnCount = columnCount,
            equalColumns = false,
        ) { grid, dismissPopup ->
            buildList {
                if (splitSections) {
                    barActions.forEach {
                        add(buildItemButton(activity, inflater, grid, it, dismissPopup, onItemClicked))
                    }
                    if (columnCount > 1 && barActions.size % columnCount != 0) {
                        add(Space(activity))
                    }
                    add(buildProgramsSectionHeader(activity))
                    programItems.forEach {
                        add(buildItemButton(activity, inflater, grid, it, dismissPopup, onItemClicked))
                    }
                } else {
                    items.forEach {
                        add(buildItemButton(activity, inflater, grid, it, dismissPopup, onItemClicked))
                    }
                }
            }
        }
    }

    @Suppress("LongParameterList")
    private fun buildItemButton(
        activity: AppCompatActivity,
        inflater: LayoutInflater,
        grid: GridLayout,
        menuItem: MenuItem,
        dismissPopup: () -> Unit,
        onItemClicked: (Int) -> Unit,
    ): MaterialButton {
        val button = inflater.inflate(
            R.layout.item_main_dropdown_grid_entry,
            grid,
            false
        ) as MaterialButton

        button.id = View.generateViewId()
        button.text = menuItem.title
        button.contentDescription = menuItem.title
        button.icon = menuItem.icon
        MenuItemCompat.getIconTintList(menuItem)?.let { button.iconTint = it }

        if (menuItem.itemId == MainProgramsMenuCoordinator.MENU_ITEM_MORE_PROGRAMS) {
            highlightMoreProgramsButton(activity, button)
        }

        button.setOnClickListener {
            dismissPopup()
            onItemClicked(menuItem.itemId)
        }
        return button
    }

    private fun highlightMoreProgramsButton(activity: AppCompatActivity, button: MaterialButton) {
        val primaryColor = MaterialColors.getColor(
            activity,
            androidx.appcompat.R.attr.colorPrimary,
            button.currentTextColor,
        )
        val containerColor = MaterialColors.getColor(
            activity,
            com.google.android.material.R.attr.colorSecondaryContainer,
            0,
        )
        button.setTextColor(primaryColor)
        button.iconTint = ColorStateList.valueOf(primaryColor)
        if (containerColor != 0) {
            button.backgroundTintList = ColorStateList.valueOf(containerColor)
        }
    }

    private fun buildProgramsSectionHeader(activity: AppCompatActivity): View {
        val res = activity.resources
        val spacingSmall = res.getDimensionPixelSize(R.dimen.padding_small)
        val dividerHeight = (res.displayMetrics.density).toInt().coerceAtLeast(1)
        val dividerColor = MaterialColors.getColor(
            activity,
            com.google.android.material.R.attr.colorOutlineVariant,
            0,
        )
        val labelColor = MaterialColors.getColor(
            activity,
            com.google.android.material.R.attr.colorOnSurfaceVariant,
            0,
        )
        return LinearLayout(activity).apply {
            tag = BoundedGridPopupManager.FULL_SPAN_TAG
            orientation = LinearLayout.VERTICAL
            setPadding(spacingSmall, spacingSmall, spacingSmall, spacingSmall / 2)
            addView(
                View(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dividerHeight,
                    ).apply {
                        bottomMargin = spacingSmall
                    }
                    setBackgroundColor(dividerColor)
                },
            )
            addView(
                TextView(activity).apply {
                    text = activity.getString(R.string.programs)
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelMedium)
                    if (labelColor != 0) setTextColor(labelColor)
                },
            )
        }
    }

    fun dismiss() {
        gridPopup.dismiss()
    }

    companion object {
        private const val MAX_ITEMS_SINGLE_COLUMN = 8
        private const val BAR_ACTION_ORDER = 0
    }
}
