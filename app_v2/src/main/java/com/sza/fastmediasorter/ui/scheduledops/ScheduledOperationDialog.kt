package com.sza.fastmediasorter.ui.scheduledops

import android.app.Dialog
import android.app.TimePickerDialog
import android.content.Context
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.NumberPicker
import android.widget.TextView
import android.widget.Toast
import androidx.core.widget.doAfterTextChanged
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.core.di.UnitSystemEntryPoint
import com.sza.fastmediasorter.core.orientation.isWideLayout
import com.sza.fastmediasorter.databinding.DialogScheduledOperationBinding
import com.sza.fastmediasorter.domain.model.FileTypeFlags
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.Quantity
import com.sza.fastmediasorter.domain.model.ScheduledOpType
import com.sza.fastmediasorter.domain.model.ScheduledOperation
import com.sza.fastmediasorter.domain.model.ScheduledOperationDraft
import com.sza.fastmediasorter.domain.model.TimeFilter
import com.sza.fastmediasorter.domain.model.computeNextRunAt
import com.sza.fastmediasorter.ui.common.dialog.DialogWindowSizer
import com.sza.fastmediasorter.ui.common.help.DialogHelpEntryManager
import com.sza.fastmediasorter.ui.common.widget.CollapsibleSectionsManager
import com.sza.fastmediasorter.ui.scheduledops.helpers.AutoSortScheduleInput
import com.sza.fastmediasorter.ui.scheduledops.helpers.ScheduledOpAutoSortSaveHelper
import com.sza.fastmediasorter.ui.scheduledops.helpers.ScheduledOpConditionsFormManager
import com.sza.fastmediasorter.ui.scheduledops.helpers.ScheduledOpWatchMessageFormManager
import com.sza.fastmediasorter.util.showBoundToHost
import dagger.hilt.android.EntryPointAccessors
import java.util.Calendar

/** S1009: which scheduled-op field an ad-hoc local-folder pick targets. */
enum class SchedOpPickSide { SOURCE, TARGET }

@Suppress("LargeClass")
class ScheduledOperationDialog(
    context: Context,
    private val resources: List<MediaResource>,
    private val destinations: List<MediaResource>,
    private val existing: ScheduledOperation? = null,
    private val prefilledSourceId: Long? = null,
    private val mediaCapabilities: MediaCapabilities,
    private val onPickLocalFolder: (SchedOpPickSide) -> Unit,
    private val onPickWatchImage: () -> Unit = {},
    // S4522: a FILL_FREE_SPACE draft is checked and confirmed by the host, which closes this dialog itself.
    private val onSave: (ScheduledOperationDraft) -> Unit,
) : Dialog(context) {
    internal var preselectAutoSort: Boolean = false

    private lateinit var b: DialogScheduledOperationBinding

    // S1009: a staged ad-hoc local folder pick per side; resolved to a resource id on Save (never at
    // pick time, to avoid orphaning a hidden resource when the dialog is cancelled).
    private var stagedSourceFolderPath: String? = null
    private var stagedSourceFolderName: String? = null
    private var stagedSourceReadOnly: Boolean = false
    private var stagedTargetFolderPath: String? = null
    private var stagedTargetFolderName: String? = null

    // Resource names are not unique, so Save resolves the picked row by id; the field text alone
    // could map a duplicate name onto a different server or folder than the one chosen.
    private var selectedSourceId: Long? = null
    private var selectedTargetId: Long? = null

    // A required-field error appears only for a field the user has left or edited, never on open.
    private var sourceTouched = false
    private var targetTouched = false

    // S0535: Conditions section uses the unified orchestrator + consolidated store, default collapsed.
    private val sectionsManager by lazy { CollapsibleSectionsManager(context) }

    private val conditionsForm by lazy { ScheduledOpConditionsFormManager(b.fileConditions) }

    private val watchForm by lazy { ScheduledOpWatchMessageFormManager(b, onPickWatchImage) }

    // S4248: "Show on watch" is offered only where the watch bridge exists; an existing watch row keeps
    // its own label in a build without it, so editing never silently turns it into a file operation.
    private val offeredOperations: List<ScheduledOpType> by lazy {
        val offersWatch = mediaCapabilities.supportsWearCompanion ||
            existing?.operationType == ScheduledOpType.WATCH_MESSAGE
        val fileOperations = OPERATION_ORDER + ScheduledOpType.FILL_FREE_SPACE + ScheduledOpType.AUTO_SORT_RULES
        if (offersWatch) fileOperations + ScheduledOpType.WATCH_MESSAGE else fileOperations
    }

    // S2795: a Dialog is built by hand, not by Hilt, so it reaches the format seam the way the
    // project's other out-of-graph surfaces do. The system itself is read per call, so a switched
    // setting shows the next time the preview is recomputed.
    private val unitSeam: UnitSystemEntryPoint by lazy {
        EntryPointAccessors.fromApplication(context.applicationContext, UnitSystemEntryPoint::class.java)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = DialogScheduledOperationBinding.inflate(layoutInflater)
        setContentView(b.root)
        // A wide window caps the height so the long form scrolls inside the dialog instead of past the screen.
        val wideLayout = context.isWideLayout()
        val height = if (wideLayout) {
            DialogWindowSizer.resolveBoundedHeightPx(context, WIDE_HEIGHT_FRACTION)
        } else {
            ViewGroup.LayoutParams.WRAP_CONTENT
        }
        DialogWindowSizer.applyTo(this, height, wide = wideLayout)
        window?.setBackgroundDrawableResource(R.drawable.bg_rename_dialog)
        setupDropdowns()
        watchForm.bind(::updateSaveButtonState)
        setupNextRunPreview()
        setupConditionsCollapse()
        // Default file type mask for new operations: ALL_FILES
        if (existing == null) applyFileTypeMask(FileTypeFlags.DEFAULT)
        populateExisting()
        applyPrefilledSource()
        setupTimePicker()
        setupIntervalPicker()
        setupSaveButtonState()
        b.btnCancel.setOnClickListener { dismiss() }
        b.btnSave.setOnClickListener {
            when (resolveOperationType(b.actvOperation.text.toString())) {
                ScheduledOpType.WATCH_MESSAGE -> trySaveWatchMessage()
                ScheduledOpType.FILL_FREE_SPACE -> trySaveFill()
                ScheduledOpType.AUTO_SORT_RULES -> trySaveAutoSort()
                else -> trySave()
            }
        }
    }

    private fun setupDropdowns() {
        // Source - "Local folder" first (index 0), then registered resources; detect read-only on selection.
        val localFolderLabel = context.getString(R.string.local_folder)
        val sourceNames = listOf(localFolderLabel) + resources.map { it.name }
        b.actvSource.setAdapter(ArrayAdapter(context, android.R.layout.simple_dropdown_item_1line, sourceNames))
        b.actvSource.setOnItemClickListener { _, _, pos, _ ->
            if (pos == 0) {
                onPickLocalFolder(SchedOpPickSide.SOURCE)
            } else {
                clearStagedSource()
                val picked = resources.getOrNull(pos - 1)
                selectedSourceId = picked?.id
                applyReadOnlySourceConstraint(picked)
            }
        }

        // Operations
        val opLabels = offeredOperations.map(::operationLabel)
        b.actvOperation.setAdapter(ArrayAdapter(context, android.R.layout.simple_dropdown_item_1line, opLabels))
        b.actvOperation.setOnItemClickListener { _, _, pos, _ -> applyOperationVisibility(offeredOperations[pos]) }
        b.actvOperation.setText(opLabels[0], false)

        // Target - "Local folder" first (index 0), then destinations; auto-fill if exactly one dest.
        val destNames = listOf(localFolderLabel) + destinations.map { it.name }
        b.actvTarget.setAdapter(ArrayAdapter(context, android.R.layout.simple_dropdown_item_1line, destNames))
        b.actvTarget.setOnItemClickListener { _, _, pos, _ ->
            if (pos == 0) {
                onPickLocalFolder(SchedOpPickSide.TARGET)
            } else {
                clearStagedTarget()
                selectedTargetId = destinations.getOrNull(pos - 1)?.id
            }
        }
        if (destinations.size == 1 && existing == null) {
            selectedTargetId = destinations[0].id
            b.actvTarget.setText(destinations[0].name, false)
        }

        // File type filters - checkboxes with ALL_FILES interlock
        updateFileTypeCheckboxVisibility()
        setupFileTypeInterlock()

        // Time filters
        val timeLabels = listOf(
            context.getString(R.string.scheduled_ops_time_all),
            context.getString(R.string.scheduled_ops_time_since_last),
            context.getString(R.string.scheduled_ops_time_last_hour),
            context.getString(R.string.scheduled_ops_time_last_day)
        )
        b.actvTimeFilter.setAdapter(ArrayAdapter(context, android.R.layout.simple_dropdown_item_1line, timeLabels))
        b.actvTimeFilter.setText(timeLabels[0], false)
    }

    // ARCHIVE keeps the target but hides overwrite: every run writes a fresh, auto-deduplicated ZIP name,
    // so the switch would have nothing to act on.
    // S4248: a watch message reads no resource, so source, target and the file conditions all step aside.
    // S4522: a fill keeps only the source - the storage it fills - and lists no files.
    private fun applyOperationVisibility(type: ScheduledOpType) {
        val isWatch = type == ScheduledOpType.WATCH_MESSAGE
        val sourceVisibility = if (isWatch) View.GONE else View.VISIBLE
        b.tvSourceLabel.visibility = sourceVisibility
        b.tilSource.visibility = sourceVisibility
        b.cardConditions.visibility = if (type.usesFileFilters) View.VISIBLE else View.GONE
        if (isWatch) b.tvReadOnlySourceHint.visibility = View.GONE
        watchForm.setVisible(isWatch)
        val targetVisibility = if (type.usesTarget) View.VISIBLE else View.GONE
        b.tvTargetLabel.visibility = targetVisibility
        b.tilTarget.visibility = targetVisibility
        b.containerOverwrite.visibility =
            if (type == ScheduledOpType.COPY || type == ScheduledOpType.MOVE) View.VISIBLE else View.GONE
    }

    private fun isWatchMessageSelected(): Boolean =
        resolveOperationType(b.actvOperation.text.toString()) == ScheduledOpType.WATCH_MESSAGE

    private fun operationLabel(type: ScheduledOpType): String = context.getString(
        when (type) {
            ScheduledOpType.COPY -> R.string.scheduled_ops_op_copy
            ScheduledOpType.MOVE -> R.string.scheduled_ops_op_move
            ScheduledOpType.DELETE -> R.string.scheduled_ops_op_delete
            ScheduledOpType.ARCHIVE -> R.string.scheduled_ops_op_archive
            ScheduledOpType.WATCH_MESSAGE -> R.string.scheduled_ops_op_watch_message
            ScheduledOpType.FILL_FREE_SPACE -> R.string.scheduled_ops_op_fill
            ScheduledOpType.AUTO_SORT_RULES -> R.string.scheduled_ops_op_auto_sort_rules
        }
    )

    /** Maps the dropdown text back to its type; COPY is the dropdown's own default for an empty field. */
    private fun resolveOperationType(text: String): ScheduledOpType =
        offeredOperations.firstOrNull { operationLabel(it) == text } ?: ScheduledOpType.COPY

    override fun onStart() {
        super.onStart()
        DialogHelpEntryManager.attach(this, "dialog_scheduled_operation")
    }

    // The base bundle carries the id-bearing text fields only: both switch rows wrap an inner switch
    // with the same id, so the hierarchy restores one row's value into both, and the staged folder
    // picks live outside the views, so Save would otherwise resolve nothing behind a restored name.
    override fun onSaveInstanceState(): Bundle = super.onSaveInstanceState().apply {
        putString(STATE_SOURCE_PATH, stagedSourceFolderPath)
        putString(STATE_SOURCE_NAME, stagedSourceFolderName)
        putBoolean(STATE_SOURCE_READ_ONLY, stagedSourceReadOnly)
        putString(STATE_TARGET_PATH, stagedTargetFolderPath)
        putString(STATE_TARGET_NAME, stagedTargetFolderName)
        selectedSourceId?.let { putLong(STATE_SELECTED_SOURCE_ID, it) }
        selectedTargetId?.let { putLong(STATE_SELECTED_TARGET_ID, it) }
        putInt(STATE_FILE_TYPE_MASK, buildFileTypeMask())
        putBoolean(STATE_OVERWRITE, b.switchOverwrite.isChecked)
        putBoolean(STATE_SILENT_MODE, b.switchSilentMode.isChecked)
        putBoolean(STATE_SOURCE_TOUCHED, sourceTouched)
        putBoolean(STATE_TARGET_TOUCHED, targetTouched)
        watchForm.saveState(this)
    }

    // View visibility and enabled state are not part of the saved hierarchy, so everything derived
    // from the restored field values is recomputed here.
    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        stagedSourceFolderPath = savedInstanceState.getString(STATE_SOURCE_PATH)
        stagedSourceFolderName = savedInstanceState.getString(STATE_SOURCE_NAME)
        stagedSourceReadOnly = savedInstanceState.getBoolean(STATE_SOURCE_READ_ONLY)
        stagedTargetFolderPath = savedInstanceState.getString(STATE_TARGET_PATH)
        stagedTargetFolderName = savedInstanceState.getString(STATE_TARGET_NAME)
        selectedSourceId = savedInstanceState.takeIf { it.containsKey(STATE_SELECTED_SOURCE_ID) }
            ?.getLong(STATE_SELECTED_SOURCE_ID)
        selectedTargetId = savedInstanceState.takeIf { it.containsKey(STATE_SELECTED_TARGET_ID) }
            ?.getLong(STATE_SELECTED_TARGET_ID)
        applyFileTypeMask(savedInstanceState.getInt(STATE_FILE_TYPE_MASK, FileTypeFlags.DEFAULT))
        b.switchOverwrite.isChecked = savedInstanceState.getBoolean(STATE_OVERWRITE)
        b.switchSilentMode.isChecked = savedInstanceState.getBoolean(STATE_SILENT_MODE)
        sourceTouched = savedInstanceState.getBoolean(STATE_SOURCE_TOUCHED)
        targetTouched = savedInstanceState.getBoolean(STATE_TARGET_TOUCHED)
        watchForm.restoreState(savedInstanceState)
        applyOperationVisibility(resolveOperationType(b.actvOperation.text.toString()))
        if (stagedSourceFolderPath != null) {
            applyReadOnlyState(stagedSourceReadOnly)
        } else {
            applyReadOnlySourceConstraint(resolvePicked(resources, selectedSourceId, b.actvSource.text.toString()))
        }
        updateSaveButtonState()
    }

    private fun setupConditionsCollapse() {
        sectionsManager.register(
            header = b.headerConditions,
            container = b.containerConditionsContent,
            key = "scheduled_operation__conditions",
            defaultExpanded = false,
        )
    }

    private fun setupSaveButtonState() {
        trackTouched(b.actvSource) { sourceTouched = true }
        trackTouched(b.actvTarget) { targetTouched = true }
        b.actvOperation.doAfterTextChanged { updateSaveButtonState() }
        updateSaveButtonState()
    }

    // A required-field error belongs to a field the user already left or edited; one painted on open
    // reads as a rejection of input nobody gave. The previous focus listener is chained because the
    // exposed-dropdown end icon keeps its own state there.
    private fun trackTouched(field: TextView, markTouched: () -> Unit) {
        field.doAfterTextChanged {
            if (field.hasFocus()) markTouched()
            updateSaveButtonState()
        }
        val previous = field.onFocusChangeListener
        field.setOnFocusChangeListener { v, hasFocus ->
            previous?.onFocusChange(v, hasFocus)
            if (!hasFocus) {
                markTouched()
                updateSaveButtonState()
            }
        }
    }

    /** Sets up the dialog action pair. */
    private fun updateSaveButtonState() {
        if (isWatchMessageSelected()) {
            b.tilSource.error = null
            b.tilTarget.error = null
            b.btnSave.isEnabled = watchForm.refreshValidation()
            return
        }
        watchForm.clearValidation()
        val sourceEmpty = b.actvSource.text.isNullOrBlank()
        val usesTarget = resolveOperationType(b.actvOperation.text.toString()).usesTarget
        val targetEmpty = usesTarget && b.actvTarget.text.isNullOrBlank()

        b.tilSource.error =
            if (sourceEmpty && sourceTouched) context.getString(R.string.scheduled_ops_error_source_required) else null
        b.tilTarget.error =
            if (targetEmpty && targetTouched) context.getString(R.string.scheduled_ops_error_target_required) else null

        b.btnSave.isEnabled = !sourceEmpty && !targetEmpty
    }

    private fun setupTimePicker() {
        if (existing == null) {
            val now = Calendar.getInstance()
            b.etStartHour.setText(now.get(Calendar.HOUR_OF_DAY).toString())
            b.etStartMinute.setText(now.get(Calendar.MINUTE).toString().padStart(2, '0'))
        }
        b.btnPickTime.setOnClickListener {
            val hour = b.etStartHour.text.toString().toIntOrNull() ?: Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            val minute = b.etStartMinute.text.toString().toIntOrNull() ?: Calendar.getInstance().get(Calendar.MINUTE)
            TimePickerDialog(context, { _, h, m ->
                b.etStartHour.setText(h.toString())
                b.etStartMinute.setText(m.toString().padStart(2, '0'))
            }, hour, minute, true).showBoundToHost(context)
        }
    }

    private fun setupIntervalPicker() {
        if (existing == null) {
            b.etIntervalHours.setText("24")
            b.etIntervalMinutes.setText("00")
        }
        b.btnPickInterval.setOnClickListener { showIntervalPickerDialog() }
    }

    private fun showIntervalPickerDialog() {
        val currentHours = b.etIntervalHours.text.toString().toIntOrNull() ?: 24
        val currentMinutes = b.etIntervalMinutes.text.toString().toIntOrNull() ?: 0
        val pickerHours = NumberPicker(context).apply {
            minValue = 0; maxValue = 1440; value = currentHours.coerceIn(0, 1440); wrapSelectorWheel = false
        }
        val pickerMinutes = NumberPicker(context).apply {
            minValue = 0; maxValue = 59; value = currentMinutes.coerceIn(0, 59); wrapSelectorWheel = true
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            val pad = (24 * context.resources.displayMetrics.density).toInt()
            setPadding(pad, 0, pad, 0)
            addView(pickerHours, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(pickerMinutes, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
            .setTitle(context.getString(R.string.scheduled_ops_col_schedule))
            .setView(row)
            .setPositiveButton(R.string.ok) { _, _ ->
                b.etIntervalHours.setText(pickerHours.value.toString())
                b.etIntervalMinutes.setText(pickerMinutes.value.toString().padStart(2, '0'))
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundToHost(context)
    }

    private fun updateFileTypeCheckboxVisibility() {
        b.cbFileTypeAudio.visibility = if (mediaCapabilities.supportsAudio) View.VISIBLE else View.GONE
        b.cbFileTypeVideo.visibility = if (mediaCapabilities.supportsVideo) View.VISIBLE else View.GONE
        b.cbFileTypeDocs.visibility = if (mediaCapabilities.supportsDocuments) View.VISIBLE else View.GONE
        // Hidden options must not remain selected or be persisted on unsupported flavors.
        if (!mediaCapabilities.supportsAudio) b.cbFileTypeAudio.isChecked = false
        if (!mediaCapabilities.supportsVideo) b.cbFileTypeVideo.isChecked = false
        if (!mediaCapabilities.supportsDocuments) b.cbFileTypeDocs.isChecked = false
    }

    private fun setupFileTypeInterlock() {
        // When ALL_FILES is checked, disable and uncheck other type checkboxes
        b.cbFileTypeAllFiles.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                listOf(b.cbFileTypeImages, b.cbFileTypeAudio, b.cbFileTypeVideo, b.cbFileTypeDocs).forEach {
                    it.isChecked = false
                    it.isEnabled = false
                }
            } else {
                listOf(b.cbFileTypeImages, b.cbFileTypeAudio, b.cbFileTypeVideo, b.cbFileTypeDocs).forEach {
                    it.isEnabled = true
                }
            }
        }
    }

    /** Reads checked checkboxes and builds the bitmask. Returns 0 if nothing is selected. */
    private fun buildFileTypeMask(): Int {
        var mask = 0
        if (b.cbFileTypeAllFiles.isChecked) mask = mask or FileTypeFlags.ALL_FILES
        if (b.cbFileTypeImages.isChecked) mask = mask or FileTypeFlags.IMAGES
        if (mediaCapabilities.supportsAudio && b.cbFileTypeAudio.isChecked) mask = mask or FileTypeFlags.AUDIO
        if (mediaCapabilities.supportsVideo && b.cbFileTypeVideo.isChecked) mask = mask or FileTypeFlags.VIDEO
        if (mediaCapabilities.supportsDocuments && b.cbFileTypeDocs.isChecked) mask = mask or FileTypeFlags.DOCUMENTS
        return mask
    }

    /** Restores checkbox state from a saved bitmask. */
    private fun applyFileTypeMask(mask: Int) {
        val normalizedMask = normalizeMaskForFlavor(mask)
        val allFiles = FileTypeFlags.isAllFiles(normalizedMask)
        b.cbFileTypeAllFiles.isChecked = allFiles
        if (allFiles) {
            // interlock will fire via setOnCheckedChangeListener
        } else {
            b.cbFileTypeImages.isChecked = FileTypeFlags.hasImages(normalizedMask)
            b.cbFileTypeAudio.isChecked = mediaCapabilities.supportsAudio && FileTypeFlags.hasAudio(normalizedMask)
            b.cbFileTypeVideo.isChecked = mediaCapabilities.supportsVideo && FileTypeFlags.hasVideo(normalizedMask)
            b.cbFileTypeDocs.isChecked = mediaCapabilities.supportsDocuments && FileTypeFlags.hasDocuments(normalizedMask)
        }
    }

    private fun normalizeMaskForFlavor(mask: Int): Int {
        if (FileTypeFlags.isAllFiles(mask)) return FileTypeFlags.ALL_FILES
        var result = mask and FileTypeFlags.IMAGES
        if (mediaCapabilities.supportsAudio) result = result or (mask and FileTypeFlags.AUDIO)
        if (mediaCapabilities.supportsVideo) result = result or (mask and FileTypeFlags.VIDEO)
        if (mediaCapabilities.supportsDocuments) result = result or (mask and FileTypeFlags.DOCUMENTS)
        return result
    }

    private fun applyReadOnlySourceConstraint(source: MediaResource?) {
        applyReadOnlyState(source?.isReadOnly == true)
    }

    /** Forces COPY + reveals the target when the chosen source cannot be written (read-only or SAF-RO). */
    private fun applyReadOnlyState(isReadOnly: Boolean) {
        b.tvReadOnlySourceHint.visibility = if (isReadOnly) View.VISIBLE else View.GONE
        if (isReadOnly) {
            b.actvOperation.setText(operationLabel(ScheduledOpType.COPY), false)
            b.actvOperation.isEnabled = false
            // Restores the overwrite row too: a previously chosen DELETE or ARCHIVE had hidden it.
            applyOperationVisibility(ScheduledOpType.COPY)
        } else {
            b.actvOperation.isEnabled = true
        }
    }

    /**
     * S1009: receive a staged ad-hoc local folder from the host SAF picker and reflect it in the field.
     * A read-only source forces COPY; a non-writable receiver is rejected by the host before it reaches here.
     */
    fun onLocalFolderPicked(side: SchedOpPickSide, folderPath: String, folderName: String, readOnly: Boolean) {
        when (side) {
            SchedOpPickSide.SOURCE -> {
                stagedSourceFolderPath = folderPath
                stagedSourceFolderName = folderName
                stagedSourceReadOnly = readOnly
                b.actvSource.setText(folderName, false)
                applyReadOnlyState(readOnly)
            }
            SchedOpPickSide.TARGET -> {
                stagedTargetFolderPath = folderPath
                stagedTargetFolderName = folderName
                b.actvTarget.setText(folderName, false)
            }
        }
    }

    private fun clearStagedSource() {
        stagedSourceFolderPath = null
        stagedSourceFolderName = null
        stagedSourceReadOnly = false
    }

    private fun clearStagedTarget() {
        stagedTargetFolderPath = null
        stagedTargetFolderName = null
    }

    private fun setupNextRunPreview() {
        val watcher = object : TextWatcher {
            override fun afterTextChanged(s: Editable?) = updateNextRunPreview()
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        }
        b.etStartHour.addTextChangedListener(watcher)
        b.etStartMinute.addTextChangedListener(watcher)
        b.etIntervalHours.addTextChangedListener(watcher)
        b.etIntervalMinutes.addTextChangedListener(watcher)
    }

    private fun updateNextRunPreview() {
        val startHour = b.etStartHour.text.toString().toIntOrNull()?.coerceIn(0, 23) ?: return
        val startMinute = b.etStartMinute.text.toString().toIntOrNull()?.coerceIn(0, 59) ?: return
        val intervalHours = b.etIntervalHours.text.toString().toIntOrNull() ?: 0
        val intervalMinutes = b.etIntervalMinutes.text.toString().toIntOrNull() ?: 0

        val nextRunAt = computeNextRunAt(
            startHour,
            startMinute,
            intervalHours,
            intervalMinutes,
            System.currentTimeMillis()
        )
        val label = context.getString(R.string.scheduled_ops_next_run)
        val nextRunText = unitSeam.quantityFormatter()
            .format(Quantity.DateTime(nextRunAt), unitSeam.unitSystemProvider().value)
        b.tvNextRun.text = "$label $nextRunText"
        b.tvNextRun.visibility = View.VISIBLE
    }

    /** Pre-fill source dropdown when opening dialog from Browse with a pre-selected resource. */
    private fun applyPrefilledSource() {
        if (existing == null) {
            if (preselectAutoSort) {
                b.actvOperation.setText(operationLabel(ScheduledOpType.AUTO_SORT_RULES), false)
                applyOperationVisibility(ScheduledOpType.AUTO_SORT_RULES)
            }
            val srcResource = prefilledSourceId?.let { id -> resources.find { it.id == id } }
            if (srcResource != null) {
                selectedSourceId = srcResource.id
                b.actvSource.setText(srcResource.name, false)
                if (!preselectAutoSort) {
                    applyReadOnlySourceConstraint(srcResource)
                }
            }
        }
    }

    private fun populateExisting() {
        val op = existing ?: return
        b.tvDialogTitle.text = context.getString(R.string.edit)

        // Source
        val srcResource = resources.find { it.id == op.sourceResourceId }
        selectedSourceId = srcResource?.id
        b.actvSource.setText(srcResource?.name ?: "", false)
        applyReadOnlySourceConstraint(srcResource)

        // Operation type
        b.actvOperation.setText(operationLabel(op.operationType), false)
        applyOperationVisibility(op.operationType)
        if (op.operationType == ScheduledOpType.WATCH_MESSAGE) watchForm.fill(op)

        // Target
        val destResource = destinations.find { it.id == op.targetResourceId }
        selectedTargetId = destResource?.id
        b.actvTarget.setText(destResource?.name ?: "", false)

        // Filters
        applyFileTypeMask(op.fileTypeMask)

        val timeIdx = op.timeFilter.ordinal
        val timeLabels = listOf(
            context.getString(R.string.scheduled_ops_time_all),
            context.getString(R.string.scheduled_ops_time_since_last),
            context.getString(R.string.scheduled_ops_time_last_hour),
            context.getString(R.string.scheduled_ops_time_last_day)
        )
        b.actvTimeFilter.setText(timeLabels.getOrNull(timeIdx) ?: timeLabels[0], false)
        conditionsForm.fill(op.fileConditions)

        // Time
        b.etStartHour.setText(op.startTimeHour.toString())
        b.etStartMinute.setText(op.startTimeMinute.toString().padStart(2, '0'))
        b.etIntervalHours.setText(op.intervalHours.toString())
        b.etIntervalMinutes.setText(op.intervalMinutes.toString())

        b.switchOverwrite.isChecked = op.overwrite
        b.switchSilentMode.isChecked = op.silentMode
    }

    /**
     * The remembered id wins while the field still shows its name; typed text falls back to a name
     * match only when that name is unambiguous, so a duplicate never resolves to an arbitrary row.
     */
    private fun resolvePicked(candidates: List<MediaResource>, pickedId: Long?, text: String): MediaResource? =
        candidates.find { it.id == pickedId && it.name == text }
            ?: candidates.singleOrNull { it.name == text }

    private fun trySave() {
        val stagedSource = stagedSourceFolderPath
        val sourceId: Long
        if (stagedSource != null) {
            // Host resolves the staged folder to a reused-visible or newly created hidden id on Save.
            sourceId = existing?.sourceResourceId ?: 0L
        } else {
            val source = resolvePicked(resources, selectedSourceId, b.actvSource.text.toString())
            if (source == null) {
                Toast.makeText(context, R.string.scheduled_ops_error_source_required, Toast.LENGTH_SHORT).show()
                return
            }
            sourceId = source.id
        }

        val opType = resolveOperationType(b.actvOperation.text.toString())

        var targetId: Long? = null
        val stagedTarget = if (opType != ScheduledOpType.DELETE) stagedTargetFolderPath else null
        if (opType != ScheduledOpType.DELETE && stagedTarget == null) {
            val target = resolvePicked(destinations, selectedTargetId, b.actvTarget.text.toString())
            if (target == null) {
                Toast.makeText(context, R.string.scheduled_ops_error_target_required, Toast.LENGTH_SHORT).show()
                return
            }
            targetId = target.id
        }

        val fileTypeMask = buildFileTypeMask()
        if (fileTypeMask == 0) {
            Toast.makeText(context, R.string.scheduled_ops_filter_select_at_least_one, Toast.LENGTH_SHORT).show()
            return
        }

        val timeText = b.actvTimeFilter.text.toString()
        val timeFilter = when (timeText) {
            context.getString(R.string.scheduled_ops_time_since_last) -> TimeFilter.SINCE_LAST
            context.getString(R.string.scheduled_ops_time_last_hour) -> TimeFilter.LAST_HOUR
            context.getString(R.string.scheduled_ops_time_last_day) -> TimeFilter.LAST_DAY
            else -> TimeFilter.ALL
        }

        val fileConditions = conditionsForm.read()
        if (fileConditions.hasContradictoryBounds) {
            Toast.makeText(context, R.string.scheduled_ops_cond_contradiction, Toast.LENGTH_LONG).show()
            return
        }

        val startHour = b.etStartHour.text.toString().toIntOrNull()?.coerceIn(0, 23) ?: 0
        val startMinute = b.etStartMinute.text.toString().toIntOrNull()?.coerceIn(0, 59) ?: 0
        val (intervalHours, intervalMinutes) = readIntervalWithFloor()

        val op = ScheduledOperation(
            id = existing?.id ?: 0L,
            isEnabled = existing?.isEnabled ?: true,
            sourceResourceId = sourceId,
            operationType = opType,
            targetResourceId = targetId,
            fileTypeMask = fileTypeMask,
            timeFilter = timeFilter,
            startTimeHour = startHour,
            startTimeMinute = startMinute,
            intervalHours = intervalHours,
            intervalMinutes = intervalMinutes,
            overwrite = b.switchOverwrite.isChecked,
            silentMode = b.switchSilentMode.isChecked,
            lastRunAt = existing?.lastRunAt,
            lastRunStatus = existing?.lastRunStatus,
            workerId = existing?.workerId,
            fileConditions = fileConditions,
            lastSuccessAt = existing?.lastSuccessAt
        )
        onSave(
            ScheduledOperationDraft(
                operation = op,
                sourceFolderPath = stagedSource,
                sourceFolderName = stagedSourceFolderName,
                sourceFolderReadOnly = stagedSourceReadOnly,
                targetFolderPath = stagedTarget,
                targetFolderName = stagedTargetFolderName,
            )
        )
        dismiss()
    }

    /** Enforces the 15-minute floor every scheduled kind shares, telling the user when it corrected the value. */
    private fun readIntervalWithFloor(): Pair<Int, Int> {
        var intervalHours = b.etIntervalHours.text.toString().toIntOrNull() ?: 0
        var intervalMinutes = b.etIntervalMinutes.text.toString().toIntOrNull() ?: 0
        if (intervalHours == 0 && intervalMinutes == 0) {
            intervalHours = 1
            Toast.makeText(context, R.string.scheduled_ops_interval_corrected_1h, Toast.LENGTH_SHORT).show()
        } else if (intervalHours == 0 && intervalMinutes < MIN_INTERVAL_MINUTES) {
            intervalMinutes = MIN_INTERVAL_MINUTES
            Toast.makeText(context, R.string.scheduled_ops_interval_corrected_15, Toast.LENGTH_SHORT).show()
        }
        return intervalHours to intervalMinutes
    }

    /** S4248: no source, no target and no file filters; only the slot and the message itself. */
    private fun trySaveWatchMessage() {
        if (!watchForm.validate()) return
        val fields = watchForm.read()
        val startHour = b.etStartHour.text.toString().toIntOrNull()?.coerceIn(0, 23) ?: 0
        val startMinute = b.etStartMinute.text.toString().toIntOrNull()?.coerceIn(0, 59) ?: 0
        val (intervalHours, intervalMinutes) = readIntervalWithFloor()
        val op = ScheduledOperation(
            id = existing?.id ?: 0L,
            isEnabled = existing?.isEnabled ?: true,
            sourceResourceId = null,
            operationType = ScheduledOpType.WATCH_MESSAGE,
            targetResourceId = null,
            fileTypeMask = FileTypeFlags.DEFAULT,
            timeFilter = TimeFilter.ALL,
            startTimeHour = startHour,
            startTimeMinute = startMinute,
            intervalHours = intervalHours,
            intervalMinutes = intervalMinutes,
            silentMode = b.switchSilentMode.isChecked,
            lastRunAt = existing?.lastRunAt,
            lastRunStatus = existing?.lastRunStatus,
            workerId = existing?.workerId,
            lastSuccessAt = existing?.lastSuccessAt,
            watchTitle = fields.title,
            watchText = fields.text,
            watchImageUri = fields.imageUri
        )
        onSave(ScheduledOperationDraft(operation = op))
        dismiss()
    }

    /**
     * S4522: a fill keeps only the source and the slot. The host checks the storage and asks for
     * confirmation before it saves, so this dialog stays open until the host closes it.
     */
    private fun trySaveFill() {
        val stagedSource = stagedSourceFolderPath
        val pickedSource = if (stagedSource == null) {
            resolvePicked(resources, selectedSourceId, b.actvSource.text.toString())
        } else {
            null
        }
        if (stagedSource == null && pickedSource == null) {
            Toast.makeText(context, R.string.scheduled_ops_error_source_required, Toast.LENGTH_SHORT).show()
            return
        }
        val startHour = b.etStartHour.text.toString().toIntOrNull()?.coerceIn(0, 23) ?: 0
        val startMinute = b.etStartMinute.text.toString().toIntOrNull()?.coerceIn(0, 59) ?: 0
        val (intervalHours, intervalMinutes) = readIntervalWithFloor()
        val op = ScheduledOperation(
            id = existing?.id ?: 0L,
            isEnabled = existing?.isEnabled ?: true,
            sourceResourceId = pickedSource?.id ?: existing?.sourceResourceId ?: 0L,
            operationType = ScheduledOpType.FILL_FREE_SPACE,
            targetResourceId = null,
            fileTypeMask = FileTypeFlags.DEFAULT,
            timeFilter = TimeFilter.ALL,
            startTimeHour = startHour,
            startTimeMinute = startMinute,
            intervalHours = intervalHours,
            intervalMinutes = intervalMinutes,
            silentMode = b.switchSilentMode.isChecked,
            lastRunAt = existing?.lastRunAt,
            lastRunStatus = existing?.lastRunStatus,
            workerId = existing?.workerId,
            lastSuccessAt = existing?.lastSuccessAt
        )
        val draft = ScheduledOperationDraft(
            operation = op,
            sourceFolderPath = stagedSource,
            sourceFolderName = stagedSourceFolderName,
            sourceFolderReadOnly = stagedSourceReadOnly,
        )
        onSave(draft)
    }

    private fun trySaveAutoSort() {
        val stagedSource = stagedSourceFolderPath
        val pickedSource = resolvePicked(resources, selectedSourceId, b.actvSource.text.toString())
            .takeIf { stagedSource == null }
        if (stagedSource == null && pickedSource == null) {
            Toast.makeText(context, R.string.scheduled_ops_error_source_required, Toast.LENGTH_SHORT).show()
            return
        }
        val (intervalHours, intervalMinutes) = readIntervalWithFloor()
        onSave(
            ScheduledOpAutoSortSaveHelper.buildDraft(
                AutoSortScheduleInput(
                    existing = existing,
                    sourceId = pickedSource?.id ?: existing?.sourceResourceId ?: 0L,
                    stagedSource = stagedSource,
                    stagedSourceName = stagedSourceFolderName,
                    stagedSourceReadOnly = stagedSourceReadOnly,
                    startHour = b.etStartHour.text.toString().toIntOrNull()?.coerceIn(0, 23) ?: 0,
                    startMinute = b.etStartMinute.text.toString().toIntOrNull()?.coerceIn(0, 59) ?: 0,
                    intervalHours = intervalHours,
                    intervalMinutes = intervalMinutes,
                    silentMode = b.switchSilentMode.isChecked,
                )
            )
        )
        dismiss()
    }

    /** S4248: a picture chosen through the host's document picker. */
    fun onWatchImagePicked(uri: String, name: String) = watchForm.setImage(uri, name)

    private companion object {
        const val WIDE_HEIGHT_FRACTION = 0.90
        const val MIN_INTERVAL_MINUTES = 15

        // Dropdown order; the item-click position indexes this list.
        val OPERATION_ORDER = listOf(
            ScheduledOpType.COPY,
            ScheduledOpType.MOVE,
            ScheduledOpType.DELETE,
            ScheduledOpType.ARCHIVE
        )
        const val STATE_SOURCE_PATH = "scheduled_op_staged_source_path"
        const val STATE_SOURCE_NAME = "scheduled_op_staged_source_name"
        const val STATE_SOURCE_READ_ONLY = "scheduled_op_staged_source_read_only"
        const val STATE_TARGET_PATH = "scheduled_op_staged_target_path"
        const val STATE_TARGET_NAME = "scheduled_op_staged_target_name"
        const val STATE_FILE_TYPE_MASK = "scheduled_op_file_type_mask"
        const val STATE_OVERWRITE = "scheduled_op_overwrite"
        const val STATE_SILENT_MODE = "scheduled_op_silent_mode"
        const val STATE_SELECTED_SOURCE_ID = "scheduled_op_selected_source_id"
        const val STATE_SELECTED_TARGET_ID = "scheduled_op_selected_target_id"
        const val STATE_SOURCE_TOUCHED = "scheduled_op_source_touched"
        const val STATE_TARGET_TOUCHED = "scheduled_op_target_touched"
    }
}
