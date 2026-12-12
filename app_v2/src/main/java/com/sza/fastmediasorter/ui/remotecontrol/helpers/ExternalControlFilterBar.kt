package com.sza.fastmediasorter.ui.remotecontrol.helpers

import android.content.Context
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.sza.fastmediasorter.R

internal data class FilterOption(
    val id: String,
    val label: String,
    val selected: Boolean,
)

/**
 * Compact filter chip strip, optional search box, and optional quick action button shared by T3 and C1.
 */
internal class ExternalControlFilterBar(
    private val context: Context,
    private val onSelectOption: (String) -> Unit,
    private val onQueryChanged: (String) -> Unit,
) {
    val root = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        isVisible = false
    }

    private val chipGroup = ChipGroup(context).apply {
        isSingleSelection = true
        isSelectionRequired = true
        isSingleLine = false
    }

    private val actionButton = MaterialButton(
        context,
        null,
        com.google.android.material.R.attr.materialButtonOutlinedStyle,
    ).apply {
        isAllCaps = false
        isFocusable = true
        isClickable = true
        isVisible = false
    }

    private val searchRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isVisible = false
    }

    private val searchInput = EditText(context).apply {
        hint = context.getString(R.string.external_control_search_hint)
        inputType = InputType.TYPE_CLASS_TEXT
        imeOptions = EditorInfo.IME_ACTION_DONE
        maxLines = 1
        isSingleLine = true
    }

    private val clearButton = ImageButton(context).apply {
        setImageResource(R.drawable.ic_filter_clear)
        contentDescription = context.getString(R.string.external_control_search_clear)
        isFocusable = true
        isClickable = true
        isVisible = false
        val typedValue = android.util.TypedValue()
        if (context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, typedValue, true)) {
            setBackgroundResource(typedValue.resourceId)
        }
    }

    private val chips = LinkedHashMap<String, Chip>()
    private var renderedOptionIds: List<String> = emptyList()
    private var updatingSelection = false
    private var suppressQuery = false

    init {
        val marginSmall = context.resources.getDimensionPixelSize(R.dimen.margin_small)
        val touchMin = context.resources.getDimensionPixelSize(R.dimen.touch_target_min_height)

        root.addView(chipGroup, LinearLayout.LayoutParams(MATCH, WRAP))
        root.addView(
            actionButton,
            LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = marginSmall },
        )

        searchRow.addView(searchInput, LinearLayout.LayoutParams(0, WRAP, 1f))
        searchRow.addView(clearButton, LinearLayout.LayoutParams(touchMin, touchMin))
        root.addView(
            searchRow,
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = marginSmall },
        )

        searchInput.doAfterTextChanged { editable ->
            if (suppressQuery) return@doAfterTextChanged
            val text = editable?.toString().orEmpty()
            clearButton.isVisible = text.isNotEmpty()
            onQueryChanged(text)
        }
        clearButton.setOnClickListener {
            searchInput.setText("")
            searchInput.requestFocus()
        }
    }

    fun bind(
        showChips: Boolean,
        options: List<FilterOption>,
        showSearch: Boolean,
        actionLabel: String? = null,
        onAction: (() -> Unit)? = null,
    ) {
        val hasAction = !actionLabel.isNullOrBlank() && onAction != null
        val visible = showChips || showSearch || hasAction
        root.isVisible = visible
        if (!visible) return

        chipGroup.isVisible = showChips && options.isNotEmpty()
        if (chipGroup.isVisible) bindChips(options)

        actionButton.isVisible = hasAction
        if (hasAction) {
            actionButton.text = actionLabel
            actionButton.setOnClickListener { onAction.invoke() }
        }

        searchRow.isVisible = showSearch
        if (!showSearch && searchInput.text.isNotEmpty()) {
            suppressQuery = true
            searchInput.setText("")
            clearButton.isVisible = false
            suppressQuery = false
        }
    }

    private fun bindChips(options: List<FilterOption>) {
        val ids = options.map(FilterOption::id)
        if (ids != renderedOptionIds) {
            renderedOptionIds = ids
            chipGroup.removeAllViews()
            chips.clear()
            options.forEach { option ->
                val chip = Chip(context).apply {
                    id = View.generateViewId()
                    isCheckable = true
                    isFocusable = true
                    isClickable = true
                    text = option.label
                    setOnClickListener {
                        if (!updatingSelection) onSelectOption(option.id)
                    }
                }
                chips[option.id] = chip
                chipGroup.addView(chip)
            }
        }
        updatingSelection = true
        options.forEach { option ->
            val chip = chips[option.id] ?: return@forEach
            if (chip.text.toString() != option.label) chip.text = option.label
            if (chip.isChecked != option.selected) chip.isChecked = option.selected
        }
        updatingSelection = false
    }

    private companion object {
        const val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
        const val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT
    }
}
