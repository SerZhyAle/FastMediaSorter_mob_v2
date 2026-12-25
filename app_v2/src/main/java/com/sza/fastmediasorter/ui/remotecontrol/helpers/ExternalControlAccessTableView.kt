package com.sza.fastmediasorter.ui.remotecontrol.helpers

import android.content.Context
import android.graphics.Rect
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.Spinner
import android.widget.TextView
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.doOnDetach
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.notification.externalControlLabel
import com.sza.fastmediasorter.domain.remotecontrol.RemoteAccessLevel
import com.sza.fastmediasorter.domain.remotecontrol.RemoteBulkAction
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandGrantTable
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandTableGroup
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandTableRow
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerGrant
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerKey
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerSummary
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerTargetRef
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlPickerTarget
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlUndoState
import com.sza.fastmediasorter.ui.settings.helpers.RemoteCommandLogText

internal data class AccessTableBindState(
    val visible: Boolean,
    val controllers: List<RemoteControlController>,
    val grants: List<RemoteControllerGrant>,
    val commands: List<RemoteVerbSpec>,
    val newDeviceTemplates: Map<RemoteTransport, Map<String, RemoteAccessLevel>>,
    val activeTransports: List<RemoteTransport>,
    val pickerTarget: ExternalControlPickerTarget,
    val undoState: ExternalControlUndoState?,
    val saveFailed: Boolean,
)

internal interface ExternalControlAccessTableListener {
    fun onSelectPickerTarget(target: ExternalControlPickerTarget)
    fun onSelectRow(row: RemoteCommandTableRow, level: RemoteAccessLevel)
    fun onSelectGroup(group: RemoteCommandTableGroup, level: RemoteAccessLevel)
    fun onBulkAction(action: RemoteBulkAction)
    fun onUndo()
}

/**
 * External control section T3 command access table (WINDOW.md 0.19 section 4 T3, cases W5, W11, W12):
 * device picker with "All devices" first, whole-table bulk actions, undo bar, sticky column headers,
 * class-grouped rows, responsive 360dp layout, 48dp touch targets, and one-tab-stop-per-row navigation.
 */
internal class ExternalControlAccessTableView(
    private val context: Context,
    private val listener: ExternalControlAccessTableListener,
) {
    val root = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        isVisible = false
    }

    private val touchMinPx = context.resources.getDimensionPixelSize(R.dimen.touch_target_min_height)
    private val marginSmallPx = context.resources.getDimensionPixelSize(R.dimen.margin_small)
    private val marginMediumPx = context.resources.getDimensionPixelSize(R.dimen.margin_medium)
    private val levelColWidthPx = resolveColumnWidthPx()
    private val stickyElevationPx = STICKY_ELEVATION_DP * context.resources.displayMetrics.density

    private val pickerSpinner = Spinner(context).apply {
        id = View.generateViewId()
        minimumHeight = touchMinPx
        isFocusable = true
    }
    private val bulkRow = WrappingButtonRow(context, marginSmallPx)
    private val bulkButtons = LinkedHashMap<RemoteBulkAction, MaterialButton>()
    private val undoBar = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isVisible = false
    }
    private val undoSummary = TextView(context).apply {
        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
        setContractElementId(ExternalControlElementIds.BULK_DONE)
    }
    private val undoButton = MaterialButton(
        context,
        null,
        com.google.android.material.R.attr.materialButtonOutlinedStyle,
    ).apply {
        id = View.generateViewId()
        isAllCaps = false
        minimumHeight = touchMinPx
        setText(R.string.external_control_undo)
        setContractElementId(ExternalControlElementIds.UNDO)
        setOnClickListener { listener.onUndo() }
    }
    private val saveErrorText = TextView(context).apply {
        setText(R.string.external_control_save_failed)
        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
        setTextColor(MaterialColors.getColor(this, androidx.appcompat.R.attr.colorError))
        setContractElementId(ExternalControlElementIds.SAVE_FAILED)
        isVisible = false
    }

    private val tableContainer = FrameLayout(context)
    private val rowsContainer = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }
    private val headerRow = buildHeaderRow()

    private var pickerTargets: List<ExternalControlPickerTarget> = emptyList()
    private var updatingPicker = false
    private var lastCommands: List<RemoteVerbSpec>? = null
    private var groups: List<RemoteCommandTableGroup> = emptyList()
    private val groupHolders = LinkedHashMap<RemoteCommandTableGroup, RowHolder>()
    private val rowHolders = LinkedHashMap<String, RowHolder>()

    init {
        buildPickerRow()
        buildBulkButtons()
        buildUndoBar()
        root.addView(
            saveErrorText,
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = marginSmallPx },
        )
        tableContainer.addView(rowsContainer, FrameLayout.LayoutParams(MATCH, WRAP))
        tableContainer.addView(headerRow, FrameLayout.LayoutParams(MATCH, WRAP))
        val headerLayoutListener = View.OnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            val height = (bottom - top).coerceAtLeast(0)
            if (rowsContainer.paddingTop != height) {
                rowsContainer.updatePadding(top = height)
            }
        }
        headerRow.addOnLayoutChangeListener(headerLayoutListener)
        headerRow.doOnDetach { it.removeOnLayoutChangeListener(headerLayoutListener) }
        root.addView(
            tableContainer,
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = marginSmallPx },
        )
    }

    private fun resolveColumnWidthPx(): Int {
        val widthDp = context.resources.configuration.screenWidthDp
        val colDp = if (widthDp >= WIDE_COLUMN_MIN_SCREEN_DP) WIDE_COL_DP else NARROW_COL_DP
        return (colDp * context.resources.displayMetrics.density).toInt().coerceAtLeast(touchMinPx)
    }

    private fun buildPickerRow() {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val label = TextView(context).apply {
            text = context.getString(R.string.external_control_t3_for)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleSmall)
            labelFor = pickerSpinner.id
            setContractElementId(ExternalControlElementIds.T3_FOR)
        }
        pickerSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (updatingPicker) return
                val picked = pickerTargets.getOrNull(position) ?: return
                listener.onSelectPickerTarget(picked)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        row.addView(
            label,
            LinearLayout.LayoutParams(WRAP, WRAP).apply { marginEnd = marginSmallPx * DOUBLE },
        )
        row.addView(pickerSpinner, LinearLayout.LayoutParams(0, WRAP, 1f))
        root.addView(row, LinearLayout.LayoutParams(MATCH, WRAP))
    }

    private fun buildBulkButtons() {
        val defs = listOf(
            RemoteBulkAction.NONE to R.string.external_control_bulk_none,
            RemoteBulkAction.SAFE to R.string.external_control_bulk_safe,
            RemoteBulkAction.ASK to R.string.external_control_bulk_ask,
            RemoteBulkAction.ALWAYS to R.string.external_control_bulk_always,
            RemoteBulkAction.COPY_TO_ALL to R.string.external_control_bulk_copy,
            RemoteBulkAction.ALL_TO_ALL to R.string.external_control_bulk_all_to_all,
        )
        defs.forEach { (action, labelRes) ->
            val button = MaterialButton(
                context,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle,
            ).apply {
                id = View.generateViewId()
                isAllCaps = false
                minimumHeight = touchMinPx
                setText(labelRes)
                setContractElementId(ExternalControlElementIds.bulk(action))
                setOnClickListener { listener.onBulkAction(action) }
            }
            bulkButtons[action] = button
            bulkRow.addView(button, ViewGroup.LayoutParams(WRAP, WRAP))
        }
        root.addView(
            bulkRow,
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = marginSmallPx },
        )
    }

    private fun buildUndoBar() {
        undoBar.addView(
            undoSummary,
            LinearLayout.LayoutParams(WRAP, WRAP).apply { marginEnd = marginMediumPx },
        )
        undoBar.addView(undoButton, LinearLayout.LayoutParams(WRAP, WRAP))
        root.addView(
            undoBar,
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = marginSmallPx },
        )
    }

    private fun buildHeaderRow(): LinearLayout {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(
                MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurface),
            )
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(marginSmallPx, marginSmallPx, 0, marginSmallPx)
        }
        row.addView(
            headerLabel(
                R.string.external_control_col_command,
                Gravity.START or Gravity.CENTER_VERTICAL,
                ExternalControlElementIds.COL_COMMAND,
            ),
            LinearLayout.LayoutParams(0, WRAP, 1f),
        )
        listOf(
            R.string.external_control_col_none to ExternalControlElementIds.COL_NONE,
            R.string.external_control_col_ask to ExternalControlElementIds.COL_ASK,
            R.string.external_control_col_always to ExternalControlElementIds.COL_ALWAYS,
        ).forEach { (titleRes, elementId) ->
            row.addView(
                headerLabel(titleRes, Gravity.CENTER, elementId),
                LinearLayout.LayoutParams(levelColWidthPx, WRAP),
            )
        }
        container.addView(row, LinearLayout.LayoutParams(MATCH, WRAP))
        container.addView(dividerView(), LinearLayout.LayoutParams(MATCH, DIVIDER_PX))
        return container
    }

    private fun headerLabel(titleRes: Int, gravityValue: Int, elementId: String) = TextView(context).apply {
        setText(titleRes)
        gravity = gravityValue
        setTypeface(typeface, Typeface.BOLD)
        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelMedium)
        setContractElementId(elementId)
    }

    fun bind(state: AccessTableBindState) {
        root.isVisible = state.visible && state.controllers.isNotEmpty() && state.commands.isNotEmpty()
        if (!root.isVisible) return

        if (state.commands != lastCommands) {
            lastCommands = state.commands
            groups = RemoteCommandGrantTable.buildGroups(state.commands)
            rebuildTableRows()
        }

        val grantsByKey = state.grants.associateBy(RemoteControllerGrant::key)
        bindPicker(
            state.controllers,
            grantsByKey,
            state.commands,
            state.newDeviceTemplates,
            state.activeTransports,
            state.pickerTarget,
        )
        bindBulkButtons(
            state.controllers,
            grantsByKey,
            state.commands,
            state.newDeviceTemplates,
            state.activeTransports,
            state.pickerTarget,
        )
        bindUndoBar(state.undoState)
        saveErrorText.isVisible = state.saveFailed
        bindTableRows(
            state.controllers,
            grantsByKey,
            state.commands,
            state.newDeviceTemplates,
            state.activeTransports,
            state.pickerTarget,
        )
    }

    fun updateStickyHeader(scrollView: ViewGroup) {
        if (!root.isVisible || tableContainer.height == 0 || headerRow.height == 0) return
        val content = scrollView.getChildAt(0) as? ViewGroup ?: return
        val bounds = Rect()
        tableContainer.getDrawingRect(bounds)
        content.offsetDescendantRectToMyCoords(tableContainer, bounds)
        val offset = (scrollView.scrollY - bounds.top).toFloat()
        val maxOffset = (tableContainer.height - headerRow.height).coerceAtLeast(0).toFloat()
        val pinned = offset.coerceIn(0f, maxOffset)
        headerRow.translationY = pinned
        headerRow.translationZ = if (pinned > 0f) stickyElevationPx else 0f
    }

    private fun bindPicker(
        controllers: List<RemoteControlController>,
        grantsByKey: Map<RemoteControllerKey, RemoteControllerGrant>,
        commands: List<RemoteVerbSpec>,
        newDeviceTemplates: Map<RemoteTransport, Map<String, RemoteAccessLevel>>,
        activeTransports: List<RemoteTransport>,
        pickerTarget: ExternalControlPickerTarget,
    ) {
        val templateSummary = summaryWord(
            RemoteCommandGrantTable.summarizeTemplates(activeTransports, newDeviceTemplates, groups, commands),
        )
        val targets = mutableListOf<ExternalControlPickerTarget>(
            ExternalControlPickerTarget.AllDevices,
            ExternalControlPickerTarget.NewDevices,
        )
        val labels = mutableListOf(
            context.getString(R.string.external_control_all_devices, controllers.size),
            "${context.getString(R.string.external_control_new_devices)} - $templateSummary",
        )
        controllers.forEach { controller ->
            val device = controller.device
            targets += ExternalControlPickerTarget.Device(controller.key)
            val summaryWord = summaryWord(
                RemoteCommandGrantTable.summarizeDevice(grantsByKey[controller.key], groups, commands),
            )
            val program = RemoteDeviceWords.program(context, device.product)
            val presence = RemoteDeviceWords.presence(context, device)
            val transportLabel = RemoteDeviceWords.transport(context, controller.transport)
            labels += context.getString(
                R.string.external_control_picker_device_item,
                device.deviceName,
                summaryWord,
                program,
                presence,
                transportLabel,
            )
        }
        pickerTargets = targets
        updatingPicker = true
        pickerSpinner.adapter = DevicePickerAdapter(context, labels)
        val selectedIndex = targets.indexOf(pickerTarget).takeIf { it >= 0 } ?: 0
        pickerSpinner.setSelection(selectedIndex, false)
        updatingPicker = false
    }

    private fun bindBulkButtons(
        controllers: List<RemoteControlController>,
        grantsByKey: Map<RemoteControllerKey, RemoteControllerGrant>,
        commands: List<RemoteVerbSpec>,
        newDeviceTemplates: Map<RemoteTransport, Map<String, RemoteAccessLevel>>,
        activeTransports: List<RemoteTransport>,
        pickerTarget: ExternalControlPickerTarget,
    ) {
        val refs = controllers.map { RemoteControllerTargetRef(it.key, it.device.deviceName) }
        val selectedKey = (pickerTarget as? ExternalControlPickerTarget.Device)?.key
        bulkButtons.forEach { (action, button) ->
            when (action) {
                RemoteBulkAction.COPY_TO_ALL ->
                    button.isVisible = pickerTarget is ExternalControlPickerTarget.Device && controllers.size > 1
                RemoteBulkAction.ALL_TO_ALL -> button.isVisible = true
                else -> button.isVisible = true
            }
            if (button.isVisible) {
                val plan = when {
                    action == RemoteBulkAction.ALL_TO_ALL -> RemoteCommandGrantTable.planAllToAll(
                        groups = groups,
                        allControllers = refs,
                        grantsByKey = grantsByKey,
                        activeTransports = activeTransports,
                        templatesByTransport = newDeviceTemplates,
                        allSpecs = commands,
                    )
                    pickerTarget is ExternalControlPickerTarget.NewDevices ->
                        RemoteCommandGrantTable.planTemplateBulkAction(
                            action = action,
                            groups = groups,
                            transports = activeTransports,
                            templatesByTransport = newDeviceTemplates,
                            allSpecs = commands,
                        )
                    else -> RemoteCommandGrantTable.planBulkAction(
                        action = action,
                        groups = groups,
                        selectedKey = selectedKey,
                        allControllers = refs,
                        grantsByKey = grantsByKey,
                        allSpecs = commands,
                    )
                }
                button.isEnabled = plan.changedCellCount > 0
            }
        }
    }

    private fun bindUndoBar(undoState: ExternalControlUndoState?) {
        undoBar.isVisible = undoState != null
        if (undoState != null) {
            undoSummary.text = context.getString(R.string.external_control_bulk_done, undoState.changedCount)
        }
    }

    private fun rebuildTableRows() {
        rowsContainer.removeAllViews()
        groupHolders.clear()
        rowHolders.clear()
        groups.forEach { group ->
            val groupHolder = createGroupRow(group)
            groupHolders[group] = groupHolder
            rowsContainer.addView(groupHolder.root, LinearLayout.LayoutParams(MATCH, WRAP))
            rowsContainer.addView(dividerView(), LinearLayout.LayoutParams(MATCH, DIVIDER_PX))
            group.rows.forEach { row ->
                val rowHolder = createCommandRow(row)
                rowHolders[row.id] = rowHolder
                rowsContainer.addView(rowHolder.root, LinearLayout.LayoutParams(MATCH, WRAP))
                rowsContainer.addView(dividerView(), LinearLayout.LayoutParams(MATCH, DIVIDER_PX))
            }
        }
    }

    private fun bindTableRows(
        controllers: List<RemoteControlController>,
        grantsByKey: Map<RemoteControllerKey, RemoteControllerGrant>,
        commands: List<RemoteVerbSpec>,
        newDeviceTemplates: Map<RemoteTransport, Map<String, RemoteAccessLevel>>,
        activeTransports: List<RemoteTransport>,
        pickerTarget: ExternalControlPickerTarget,
    ) {
        val isTemplate = pickerTarget is ExternalControlPickerTarget.NewDevices
        val targetKeys = when (pickerTarget) {
            ExternalControlPickerTarget.AllDevices -> controllers.map(RemoteControlController::key)
            ExternalControlPickerTarget.NewDevices -> emptyList()
            is ExternalControlPickerTarget.Device -> listOf(pickerTarget.key)
        }
        groups.forEach { group ->
            val groupHolder = groupHolders[group] ?: return@forEach
            val groupLevel = if (isTemplate) {
                RemoteCommandGrantTable.commonTemplateGroupLevel(group, activeTransports, newDeviceTemplates, commands)
            } else {
                RemoteCommandGrantTable.commonGroupLevel(group, targetKeys, grantsByKey, commands)
            }
            groupHolder.bindSelection(groupLevel, mixed = false)
            group.rows.forEach { row ->
                val rowHolder = rowHolders[row.id] ?: return@forEach
                val common = if (isTemplate) {
                    RemoteCommandGrantTable.commonTemplateRowLevel(row, activeTransports, newDeviceTemplates, commands)
                } else {
                    RemoteCommandGrantTable.commonRowLevel(row, targetKeys, grantsByKey, commands)
                }
                rowHolder.bindSelection(common, mixed = common == null)
            }
        }
    }

    private fun createGroupRow(group: RemoteCommandTableGroup): RowHolder {
        val caption = context.getString(group.riskClass.externalControlLabel())
        val rowView = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(
                MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurfaceVariant),
            )
            setPadding(marginSmallPx, marginSmallPx, 0, marginSmallPx)
        }
        val title = TextView(context).apply {
            text = caption
            setTypeface(typeface, Typeface.BOLD)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            setContractElementId(ExternalControlElementIds.classHeading(group.riskClass))
        }
        rowView.addView(title, LinearLayout.LayoutParams(0, WRAP, 1f))
        val cells = createLevelCells(
            caption = caption,
            includeAlways = true,
            elementId = { level -> ExternalControlElementIds.classCell(group.riskClass, level) },
            onPick = { level -> listener.onSelectGroup(group, level) },
        )
        cells.forEach { cell ->
            rowView.addView(cell.container, LinearLayout.LayoutParams(levelColWidthPx, WRAP))
        }
        return RowHolder(rowView, mixedBadge = null, cells = cells)
    }

    private fun createCommandRow(row: RemoteCommandTableRow): RowHolder {
        val caption = if (row.isBasics) {
            context.getString(R.string.external_control_row_basics)
        } else {
            RemoteCommandLogText.summary(context, row.primarySpec.name, row.primarySpec.summary)
        }
        val rowView = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(marginSmallPx * COMMAND_INDENT_MULTIPLIER, marginSmallPx, 0, marginSmallPx)
        }
        val textCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val title = TextView(context).apply {
            text = caption
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            setContractElementId(ExternalControlElementIds.row(row))
        }
        textCol.addView(title)
        val mixedBadge = TextView(context).apply {
            setText(R.string.external_control_mixed)
            setContractElementId(ExternalControlElementIds.MIXED)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelSmall)
            setTextColor(MaterialColors.getColor(this, androidx.appcompat.R.attr.colorError))
            isVisible = false
        }
        textCol.addView(mixedBadge)
        if (row.confirmDevice) {
            textCol.addView(
                TextView(context).apply {
                    setText(R.string.external_control_asks_here)
                    setContractElementId(ExternalControlElementIds.ASKS_HERE)
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
                    setTextColor(
                        MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant),
                    )
                },
            )
        }
        rowView.addView(textCol, LinearLayout.LayoutParams(0, WRAP, 1f))
        val cells = createLevelCells(
            caption = caption,
            includeAlways = !row.confirmDevice,
            elementId = { level -> ExternalControlElementIds.cell(row, level) },
            onPick = { level -> listener.onSelectRow(row, level) },
        )
        cells.forEach { cell ->
            rowView.addView(cell.container, LinearLayout.LayoutParams(levelColWidthPx, WRAP))
        }
        if (row.confirmDevice) {
            rowView.addView(View(context), LinearLayout.LayoutParams(levelColWidthPx, touchMinPx))
        }
        return RowHolder(rowView, mixedBadge, cells)
    }

    private fun createLevelCells(
        caption: String,
        includeAlways: Boolean,
        elementId: (RemoteAccessLevel) -> String,
        onPick: (RemoteAccessLevel) -> Unit,
    ): List<LevelCell> {
        val levels = if (includeAlways) {
            listOf(RemoteAccessLevel.NO_ACCESS, RemoteAccessLevel.ASK, RemoteAccessLevel.ALWAYS)
        } else {
            listOf(RemoteAccessLevel.NO_ACCESS, RemoteAccessLevel.ASK)
        }
        val cells = ArrayList<LevelCell>(levels.size)
        levels.forEachIndexed { index, level ->
            val levelWord = context.getString(levelWordRes(level))
            val radio = RadioButton(context).apply {
                isFocusable = false
                isClickable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                background = null
            }
            val container = FrameLayout(context).apply {
                id = View.generateViewId()
                minimumWidth = levelColWidthPx
                minimumHeight = touchMinPx
                isClickable = true
                isFocusable = index == 0
                contentDescription = "$caption: $levelWord"
                val selectableBg = TypedValue()
                if (context.theme.resolveAttribute(
                        android.R.attr.selectableItemBackgroundBorderless,
                        selectableBg,
                        true,
                    )
                ) {
                    setBackgroundResource(selectableBg.resourceId)
                }
                addView(radio, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER))
            }
            val cell = LevelCell(level, container, radio)
            ViewCompat.setAccessibilityDelegate(
                container,
                object : AccessibilityDelegateCompat() {
                    override fun onInitializeAccessibilityNodeInfo(
                        host: View,
                        info: AccessibilityNodeInfoCompat,
                    ) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.className = RadioButton::class.java.name
                        info.isCheckable = true
                        info.isChecked = radio.isChecked
                    }
                },
            )
            container.setContractElementId(elementId(level))
            container.setOnClickListener {
                updateRowFocusStop(cells, index)
                onPick(level)
            }
            container.setOnKeyListener { _, keyCode, event ->
                handleCellKey(cells, index, keyCode, event)
            }
            cells += cell
        }
        return cells
    }

    private fun handleCellKey(
        cells: List<LevelCell>,
        index: Int,
        keyCode: Int,
        event: KeyEvent,
    ): Boolean {
        val delta = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> -1
            KeyEvent.KEYCODE_DPAD_RIGHT -> 1
            else -> 0
        }
        val target = index + delta
        val handled = delta != 0 && target in cells.indices
        if (handled && event.action == KeyEvent.ACTION_DOWN) {
            updateRowFocusStop(cells, target)
            cells[target].container.requestFocus()
        }
        return handled
    }

    private fun updateRowFocusStop(cells: List<LevelCell>, focusIndex: Int) {
        cells.forEachIndexed { idx, cell ->
            cell.container.isFocusable = idx == focusIndex
        }
    }

    private fun levelWordRes(level: RemoteAccessLevel): Int = when (level) {
        RemoteAccessLevel.NO_ACCESS -> R.string.external_control_no_access
        RemoteAccessLevel.ASK -> R.string.external_control_ask
        RemoteAccessLevel.ALWAYS -> R.string.external_control_always
    }

    private fun summaryWord(summary: RemoteControllerSummary): String = when (summary) {
        RemoteControllerSummary.NONE -> context.getString(R.string.external_control_sum_none)
        RemoteControllerSummary.SAFE -> context.getString(R.string.external_control_sum_safe)
        RemoteControllerSummary.ALL -> context.getString(R.string.external_control_sum_all)
        RemoteControllerSummary.CUSTOM -> context.getString(R.string.external_control_sum_custom)
    }

    private fun dividerView() = View(context).apply {
        setBackgroundColor(
            MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant),
        )
    }

    /** The first item stands for every device, the rest for one listed device each. */
    private class DevicePickerAdapter(
        context: Context,
        labels: List<String>,
    ) : ArrayAdapter<String>(context, android.R.layout.simple_spinner_item, labels) {

        init {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
            super.getView(position, convertView, parent).apply { setContractElementId(elementId(position)) }

        override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View =
            super.getDropDownView(position, convertView, parent).apply { setContractElementId(elementId(position)) }

        private fun elementId(position: Int): String = when (position) {
            0 -> ExternalControlElementIds.ALL_DEVICES
            1 -> ExternalControlElementIds.NEW_DEVICES
            else -> ExternalControlElementIds.device(position - 2)
        }
    }

    private class LevelCell(
        val level: RemoteAccessLevel,
        val container: FrameLayout,
        val radio: RadioButton,
    )

    private inner class RowHolder(
        val root: LinearLayout,
        private val mixedBadge: TextView?,
        private val cells: List<LevelCell>,
    ) {
        fun bindSelection(selected: RemoteAccessLevel?, mixed: Boolean) {
            mixedBadge?.isVisible = mixed
            val hadFocus = cells.any { it.container.hasFocus() }
            cells.forEach { cell ->
                val checked = cell.level == selected
                cell.radio.isChecked = checked
                cell.container.isSelected = checked
            }
            if (!hadFocus) {
                val activeIndex = cells.indexOfFirst { it.level == selected }.takeIf { it >= 0 } ?: 0
                updateRowFocusStop(cells, activeIndex)
            }
        }
    }

    private companion object {
        const val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
        const val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT
        const val DOUBLE = 2
        const val COMMAND_INDENT_MULTIPLIER = 3
        const val DIVIDER_PX = 1
        const val NARROW_COL_DP = 52
        const val WIDE_COL_DP = 72
        const val WIDE_COLUMN_MIN_SCREEN_DP = 480
        const val STICKY_ELEVATION_DP = 2f
    }
}
