package com.sza.fastmediasorter.ui.launcher.menu

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListAdapter
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.LinearLayoutCompat
import androidx.core.content.ContextCompat
import androidx.core.view.updateLayoutParams
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.launcher.AppCategory
import com.sza.fastmediasorter.domain.model.launcher.AppCategoryCatalog
import com.sza.fastmediasorter.domain.model.launcher.AppCategoryColor
import com.sza.fastmediasorter.util.showBoundToHost

/**
 * S4530: "Set category.." - a multi-choice list of every category, empty ones included, plus
 * "New category..", which names a category and returns to the list with it ticked.
 *
 * Not injected: the host owns an instance and closes it on its view teardown, so no dialog outlives
 * the screen that opened it. Ticks made before "New category.." survive the round trip.
 */
class LauncherAppCategoryDialogManager(
    private val context: Context,
    private val labels: AppCategoryLabelResolver,
    private val onSave: (packageName: String, categoryIds: Set<String>) -> Unit,
    private val onCreate: (name: String, color: AppCategoryColor?, onCreated: (String) -> Unit) -> Unit,
    private val onRename: (categoryId: String, name: String) -> Unit,
) {

    private var dialog: AlertDialog? = null

    fun show(packageName: String, appLabel: String, catalog: AppCategoryCatalog) {
        showChooser(packageName, appLabel, catalog, catalog.categoryIdsOf(packageName))
    }

    /** S4563: a single name field, filled with the category's current label and selected for overtyping. */
    fun showRename(categoryId: String, currentLabel: String) {
        dismiss()
        val (container, input) = nameField(currentLabel)
        dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.launcher_app_category_rename_title)
            .setView(container)
            .setPositiveButton(R.string.ok) { _, _ -> onRename(categoryId, input.text?.toString().orEmpty()) }
            .setNegativeButton(R.string.cancel, null)
            .showBoundToHost(context)
        input.requestFocus()
    }

    fun showChangeColor(current: AppCategoryColor?, onSave: (AppCategoryColor) -> Unit) {
        dismiss()
        var chosen = current
        dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.launcher_app_category_change_color)
            .setView(colorRow(chosen, showLabel = false) { chosen = it })
            .setPositiveButton(R.string.ok) { _, _ -> chosen?.let(onSave) }
            .setNegativeButton(R.string.cancel, null)
            .showBoundToHost(context)
    }

    fun dismiss() {
        dialog?.dismiss()
        dialog = null
    }

    private fun showChooser(
        packageName: String,
        appLabel: String,
        catalog: AppCategoryCatalog,
        checkedIds: Set<String>,
    ) {
        dismiss()
        val categories = catalog.orderedCategories(labels::labelOf)
        val checked = categories.map { it.id in checkedIds }.toBooleanArray()
        fun ticked() = categories.filterIndexed { index, _ -> checked[index] }.mapTo(HashSet()) { it.id }
        val builder = MaterialAlertDialogBuilder(context)
        builder
            .setTitle(context.getString(R.string.launcher_app_category_dialog_title, appLabel))
            .setMultiChoiceItems(categories.map(labels::labelOf).toTypedArray(), checked) { _, index, isChecked ->
                checked[index] = isChecked
            }
            // S5153: a third button does not fit the bar and stacks the pair, so this action sits under the list.
            .setView(newCategoryControl(builder.context) { showNameInput(packageName, appLabel, catalog, ticked()) })
            .setPositiveButton(R.string.save) { _, _ -> onSave(packageName, ticked()) }
            .setNegativeButton(R.string.cancel, null)
        dialog = builder.showBoundToHost(context)
            ?.also { chooser ->
                val list = chooser.listView
                // With a list and a custom view both shown, AlertDialogLayout measures as a plain linear layout
                // and Material weights neither panel, so without this a long list pushes the buttons off.
                (list.parent as View).updateLayoutParams<LinearLayoutCompat.LayoutParams> { weight = 1f }
                val rows = list.adapter
                // Keep the dialog's native checked rows and decorate them as they are bound or recycled.
                list.adapter = object : ListAdapter by rows {
                    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                        rows.getView(position, convertView, parent).apply {
                            background = categories[position].color?.let { color ->
                                AppCategoryColorResources.groupBackground(this, color, isBody = false)
                            }
                        }
                }
                checked.forEachIndexed { index, isChecked -> list.setItemChecked(index, isChecked) }
            }
    }

    private fun newCategoryControl(dialogContext: Context, onClick: () -> Unit): View {
        val button = MaterialButton(dialogContext, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
            setText(R.string.launcher_app_category_new)
            foreground = ContextCompat.getDrawable(dialogContext, R.drawable.focus_button_background)
            setOnClickListener { onClick() }
        }
        val side = dialogContext.resources.getDimensionPixelSize(R.dimen.margin_normal)
        return FrameLayout(dialogContext).apply {
            setPadding(side, 0, side, 0)
            addView(
                button,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.START,
                ),
            )
        }
    }

    private fun showNameInput(
        packageName: String,
        appLabel: String,
        catalog: AppCategoryCatalog,
        checkedIds: Set<String>,
    ) {
        dismiss()
        val (container, input) = nameField(initial = null)
        // S4976: a new group is offered a colour nobody uses yet; the user may pick another before OK.
        var chosen = AppCategoryColor.pickRandom(catalog.usedColors())
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(container)
            addView(colorRow(chosen) { chosen = it })
        }
        dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.launcher_app_category_new)
            .setView(content)
            .setPositiveButton(R.string.ok) { _, _ ->
                val name = input.text?.toString().orEmpty()
                val color = chosen
                onCreate(name, color) { createdId ->
                    val updated = catalog.including(createdId, name, color)
                    showChooser(packageName, appLabel, updated, checkedIds + createdId)
                }
            }
            .setNegativeButton(R.string.cancel) { _, _ -> showChooser(packageName, appLabel, catalog, checkedIds) }
            .showBoundToHost(context)
        input.requestFocus()
    }

    private fun nameField(initial: String?): Pair<FrameLayout, TextInputEditText> {
        val input = TextInputEditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            isSingleLine = true
            if (initial != null) {
                setText(initial)
                selectAll()
            }
        }
        val field = TextInputLayout(context).apply {
            hint = context.getString(R.string.launcher_app_category_new_hint)
            addView(input)
        }
        val padding = context.resources.getDimensionPixelSize(R.dimen.margin_normal)
        val container = FrameLayout(context).apply {
            setPadding(padding, padding, padding, 0)
            val params = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addView(field, params)
        }
        return container to input
    }

    /**
     * The snapshot this dialog holds predates the new category, and the store's next emission may not
     * have reached the screen yet, so the created one is added here to be listed and ticked at once.
     */
    private fun AppCategoryCatalog.including(
        createdId: String,
        name: String,
        color: AppCategoryColor,
    ): AppCategoryCatalog = if (categories.any { it.id == createdId }) {
        this
    } else {
        val created = AppCategory(id = createdId, name = name.trim(), systemCategory = null, color = color)
        copy(categories = categories + created)
    }

    /** A caption over one scrollable row of round swatches, each a full 48dp target named for TalkBack. */
    private fun colorRow(
        initial: AppCategoryColor?,
        showLabel: Boolean = true,
        onPick: (AppCategoryColor) -> Unit,
    ): LinearLayout {
        val padding = context.resources.getDimensionPixelSize(R.dimen.margin_normal)
        val target = (SWATCH_TARGET_DP * context.resources.displayMetrics.density).toInt()
        val swatches = LinkedHashMap<AppCategoryColor, View>()
        AppCategoryColor.entries.forEach { color ->
            swatches[color] = View(context).apply {
                layoutParams = LinearLayout.LayoutParams(target, target)
                contentDescription = context.getString(AppCategoryColorResources.nameRes(color))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    swatches.forEach { (each, view) -> paintSwatch(view, each, selected = each == color) }
                    onPick(color)
                }
            }
        }
        swatches.forEach { (color, view) -> paintSwatch(view, color, selected = color == initial) }
        val row = LinearLayout(context).apply { swatches.values.forEach { addView(it) } }
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, 0)
            if (showLabel) addView(TextView(context).apply { setText(R.string.launcher_app_category_color_label) })
            addView(HorizontalScrollView(context).apply { addView(row) })
        }
    }

    private fun paintSwatch(view: View, color: AppCategoryColor, selected: Boolean) {
        val density = context.resources.displayMetrics.density
        val circle = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ContextCompat.getColor(context, AppCategoryColorResources.colorRes(color)))
            val ring = com.google.android.material.R.attr.colorOnSurface
            val ringWidth = if (selected) SELECTED_RING_DP else IDLE_RING_DP
            setStroke((ringWidth * density).toInt(), MaterialColors.getColor(view, ring))
        }
        view.background = InsetDrawable(circle, (SWATCH_INSET_DP * density).toInt())
        view.isSelected = selected
    }

    private companion object {
        const val SWATCH_TARGET_DP = 48
        const val SWATCH_INSET_DP = 6
        const val SELECTED_RING_DP = 3
        const val IDLE_RING_DP = 1
    }
}
