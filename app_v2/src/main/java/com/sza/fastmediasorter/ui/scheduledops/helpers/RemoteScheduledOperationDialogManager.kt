package com.sza.fastmediasorter.ui.scheduledops.helpers

import android.app.TimePickerDialog
import android.view.LayoutInflater
import android.widget.ArrayAdapter
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.DialogRemoteScheduledOperationBinding
import com.sza.fastmediasorter.domain.model.ExchangeDiagnosis
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleAction
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleCodec
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleConflict
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleDefinition
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleFileType
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleLocation
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleOperation
import com.sza.fastmediasorter.domain.remoteschedule.RemoteSchedulePlace
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleTimeFilter
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleTimeOfDay
import com.sza.fastmediasorter.ui.common.help.DialogHelpEntryManager
import com.sza.fastmediasorter.ui.exchange.helpers.ExchangeMessageText
import com.sza.fastmediasorter.util.showBoundTo

/**
 * Create/edit dialog for remote schedules (`DEVICE-EXCHANGE` 1.15 items `FR`, `FS`, `FT`).
 * Enforces read-only place rules, minimum 15-minute intervals, relative subfolder paths, and `sealed` lock.
 */
@Suppress("TooManyFunctions")
class RemoteScheduledOperationDialogManager(
    private val activity: AppCompatActivity,
    private val onSubmitCreate: (RemoteScheduleDefinition, (ExchangeDiagnosis?) -> Unit) -> Unit,
    private val onSubmitEdit: (
        String,
        RemoteScheduleDefinition,
        RemoteScheduleDefinition,
        (ExchangeDiagnosis?) -> Unit,
    ) -> Unit,
) {
    private var dialog: AlertDialog? = null
    private var binding: DialogRemoteScheduledOperationBinding? = null
    private var targetDeviceName: String = ""
    private var editing: RemoteScheduleOperation? = null
    private var places: List<RemoteSchedulePlace> = emptyList()
    private var selectedAction: RemoteScheduleAction = RemoteScheduleAction.COPY
    private var selectedSource: RemoteScheduleLocation? = null
    private var selectedDest: RemoteScheduleLocation? = null
    private var selectedTimeFilter: RemoteScheduleTimeFilter = RemoteScheduleTimeFilter.ALL
    private var selectedConflict: RemoteScheduleConflict = RemoteScheduleConflict.SKIP
    private var selectedHour: Int = DEFAULT_START_HOUR
    private var selectedMinute: Int = 0
    private var formErrorShowing = false

    fun show(
        deviceName: String,
        existing: RemoteScheduleOperation?,
        initialPlaces: List<RemoteSchedulePlace>,
        placesLoading: Boolean,
        placesFailure: ExchangeDiagnosis?,
    ) {
        dialog?.dismiss()
        targetDeviceName = deviceName
        editing = existing
        formErrorShowing = false
        val b = DialogRemoteScheduledOperationBinding.inflate(LayoutInflater.from(activity))
        binding = b
        initializeState(existing)
        bindStaticControls(b, existing)
        updatePlaces(initialPlaces, placesLoading, placesFailure)
        val created = MaterialAlertDialogBuilder(activity)
            .setView(b.root)
            .setOnDismissListener {
                dialog = null
                binding = null
            }
            .showBoundTo(activity) ?: return
        dialog = created
        DialogHelpEntryManager.attach(created, "dialog_remote_scheduled_operation")
        b.btnRemoteCancel.setOnClickListener { created.dismiss() }
        b.btnRemoteSave.setOnClickListener { submit(b) }
    }

    fun updatePlaces(
        newPlaces: List<RemoteSchedulePlace>,
        loading: Boolean,
        failure: ExchangeDiagnosis?,
    ) {
        val b = binding ?: return
        places = newPlaces
        b.progressRemotePlaces.isVisible = loading
        // A save or validation refusal owns the error line until the next submit; the section
        // manager calls this on every uiState emission (including busy=false after a failed
        // save), so touching the line here would wipe the refusal the user just received.
        if (!formErrorShowing) {
            when {
                failure != null -> showPlacesError(b, ExchangeMessageText.twoParts(activity, failure.message))
                !loading && newPlaces.isEmpty() && editing == null ->
                    showPlacesError(b, activity.getString(R.string.remote_schedule_no_places, targetDeviceName))
                else -> b.tvRemoteDialogError.isVisible = false
            }
        }
        bindPlaceDropdowns(b)
        refreshReadOnlyHints(b)
    }

    private fun initializeState(existing: RemoteScheduleOperation?) {
        val def = existing?.definition
        selectedAction = def?.action ?: RemoteScheduleAction.COPY
        selectedSource = def?.source
        selectedDest = def?.destination
        selectedTimeFilter = def?.timeFilter ?: RemoteScheduleTimeFilter.ALL
        selectedConflict = def?.conflict ?: RemoteScheduleConflict.SKIP
        selectedHour = def?.at?.hour ?: DEFAULT_START_HOUR
        selectedMinute = def?.at?.minute ?: 0
    }

    private fun bindStaticControls(b: DialogRemoteScheduledOperationBinding, existing: RemoteScheduleOperation?) {
        val def = existing?.definition
        val isSealed = def?.sealed == true
        b.tvRemoteDialogTitle.text = if (existing == null) {
            activity.getString(R.string.remote_schedule_dialog_create_title, targetDeviceName)
        } else {
            activity.getString(R.string.remote_schedule_dialog_edit_title, targetDeviceName)
        }
        b.tvRemoteDialogClockNotice.text = activity.getString(R.string.remote_schedule_clock_notice, targetDeviceName)
        b.tvRemoteDialogSealedWarning.isVisible = isSealed
        b.tvRemoteDialogSealedWarning.text =
            activity.getString(R.string.remote_schedule_error_sealed_readonly, targetDeviceName)

        b.etRemoteOpName.setText(def?.name.orEmpty())
        b.etRemoteSourcePath.setText((def?.source as? RemoteScheduleLocation.Resource)?.path.orEmpty())
        b.etRemoteDestPath.setText((def?.destination as? RemoteScheduleLocation.Resource)?.path.orEmpty())

        bindActionDropdown(b)
        bindTimeFilterDropdown(b)
        bindConflictDropdown(b)
        bindFileTypeCheckboxes(b, def?.fileTypes.orEmpty())

        updateTimeButton(b)
        b.btnRemoteStartTime.setOnClickListener { openTimePicker(b) }

        val totalMinutes = def?.intervalMinutes ?: DEFAULT_INTERVAL_MINUTES
        b.etRemoteIntervalHours.setText((totalMinutes / MINUTES_PER_HOUR).toString())
        b.etRemoteIntervalMinutes.setText((totalMinutes % MINUTES_PER_HOUR).toString())
        b.switchRemoteDeleteOriginals.setCheckedSilently(def?.deleteOriginalsAfterVerify == true)
        b.switchRemoteDeleteOriginals.setOnCheckedChangeListener { refreshReadOnlyHints(b) }
        b.etRemoteKeepCount.setText((def?.keepCount ?: DEFAULT_KEEP_COUNT).toString())
        b.switchRemoteOpEnabled.setCheckedSilently(def?.enabled ?: true)

        updateActionVisibility(b)
        applySealedLock(b, isSealed)
    }

    private fun bindActionDropdown(b: DialogRemoteScheduledOperationBinding) {
        val actions = RemoteScheduleAction.entries
        val labels = actions.map(::actionLabel)
        b.actvRemoteAction.setAdapter(ArrayAdapter(activity, android.R.layout.simple_list_item_1, labels))
        b.actvRemoteAction.setText(actionLabel(selectedAction), false)
        b.actvRemoteAction.setOnItemClickListener { _, _, position, _ ->
            selectedAction = actions[position]
            updateActionVisibility(b)
            refreshReadOnlyHints(b)
        }
    }

    private fun bindTimeFilterDropdown(b: DialogRemoteScheduledOperationBinding) {
        val filters = RemoteScheduleTimeFilter.entries
        val labels = filters.map(::timeFilterLabel)
        b.actvRemoteTimeFilter.setAdapter(ArrayAdapter(activity, android.R.layout.simple_list_item_1, labels))
        b.actvRemoteTimeFilter.setText(timeFilterLabel(selectedTimeFilter), false)
        b.actvRemoteTimeFilter.setOnItemClickListener { _, _, position, _ ->
            selectedTimeFilter = filters[position]
        }
    }

    private fun bindConflictDropdown(b: DialogRemoteScheduledOperationBinding) {
        val conflicts = RemoteScheduleConflict.entries
        val labels = conflicts.map(::conflictLabel)
        b.actvRemoteConflict.setAdapter(ArrayAdapter(activity, android.R.layout.simple_list_item_1, labels))
        b.actvRemoteConflict.setText(conflictLabel(selectedConflict), false)
        b.actvRemoteConflict.setOnItemClickListener { _, _, position, _ ->
            selectedConflict = conflicts[position]
        }
    }

    private fun bindFileTypeCheckboxes(
        b: DialogRemoteScheduledOperationBinding,
        types: Set<RemoteScheduleFileType>,
    ) {
        val all = types.isEmpty()
        b.cbRemoteTypeImages.isChecked = all || RemoteScheduleFileType.IMAGES in types
        b.cbRemoteTypeAudio.isChecked = all || RemoteScheduleFileType.AUDIO in types
        b.cbRemoteTypeVideo.isChecked = all || RemoteScheduleFileType.VIDEO in types
        b.cbRemoteTypeDocs.isChecked = all || RemoteScheduleFileType.DOCUMENTS in types
    }

    private fun bindPlaceDropdowns(b: DialogRemoteScheduledOperationBinding) {
        val labels = places.map(::placeLabel)
        val sourceAdapter = ArrayAdapter(activity, android.R.layout.simple_list_item_1, labels)
        val destAdapter = ArrayAdapter(activity, android.R.layout.simple_list_item_1, labels)
        b.actvRemoteSourcePlace.setAdapter(sourceAdapter)
        b.actvRemoteDestPlace.setAdapter(destAdapter)

        b.actvRemoteSourcePlace.setText(locationLabel(selectedSource), false)
        b.actvRemoteDestPlace.setText(locationLabel(selectedDest), false)

        b.actvRemoteSourcePlace.setOnItemClickListener { _, _, position, _ ->
            val place = places[position]
            selectedSource = RemoteScheduleLocation.Resource(
                place.deviceId,
                place.resourceId,
                b.etRemoteSourcePath.text?.toString()?.trim().orEmpty(),
            )
            refreshReadOnlyHints(b)
        }
        b.actvRemoteDestPlace.setOnItemClickListener { _, _, position, _ ->
            val place = places[position]
            selectedDest = RemoteScheduleLocation.Resource(
                place.deviceId,
                place.resourceId,
                b.etRemoteDestPath.text?.toString()?.trim().orEmpty(),
            )
            refreshReadOnlyHints(b)
        }
    }

    private fun updateActionVisibility(b: DialogRemoteScheduledOperationBinding) {
        b.containerRemoteDestination.isVisible = selectedAction.requiresDestination
        b.containerRemoteFilters.isVisible = selectedAction.supportsFilters
        b.tilRemoteConflict.isVisible = selectedAction.supportsConflict
        b.switchRemoteDeleteOriginals.isVisible = selectedAction == RemoteScheduleAction.ARCHIVE
        b.tilRemoteKeepCount.isVisible = selectedAction == RemoteScheduleAction.BACKUP
    }

    private fun applySealedLock(b: DialogRemoteScheduledOperationBinding, isSealed: Boolean) {
        val editable = !isSealed
        b.etRemoteOpName.isEnabled = editable
        b.actvRemoteAction.isEnabled = editable
        b.actvRemoteSourcePlace.isEnabled = editable
        b.etRemoteSourcePath.isEnabled = editable
        b.actvRemoteDestPlace.isEnabled = editable
        b.etRemoteDestPath.isEnabled = editable
        b.cbRemoteTypeImages.isEnabled = editable
        b.cbRemoteTypeAudio.isEnabled = editable
        b.cbRemoteTypeVideo.isEnabled = editable
        b.cbRemoteTypeDocs.isEnabled = editable
        b.actvRemoteTimeFilter.isEnabled = editable
        b.btnRemoteStartTime.isEnabled = editable
        b.etRemoteIntervalHours.isEnabled = editable
        b.etRemoteIntervalMinutes.isEnabled = editable
        b.actvRemoteConflict.isEnabled = editable
        b.switchRemoteDeleteOriginals.isEnabled = editable
        b.etRemoteKeepCount.isEnabled = editable
    }

    private fun openTimePicker(b: DialogRemoteScheduledOperationBinding) {
        TimePickerDialog(
            activity,
            { _, hour, minute ->
                selectedHour = hour
                selectedMinute = minute
                updateTimeButton(b)
            },
            selectedHour,
            selectedMinute,
            true,
        ).show()
    }

    private fun updateTimeButton(b: DialogRemoteScheduledOperationBinding) {
        val hh = selectedHour.toString().padStart(2, '0')
        val mm = selectedMinute.toString().padStart(2, '0')
        b.btnRemoteStartTime.text = "$hh:$mm"
    }

    private fun refreshReadOnlyHints(b: DialogRemoteScheduledOperationBinding) {
        val srcPlace = placeFor(selectedSource)
        val dstPlace = placeFor(selectedDest)
        val archiveDeletes = selectedAction == RemoteScheduleAction.ARCHIVE &&
            b.switchRemoteDeleteOriginals.isChecked
        val sourceNeedsWrite = selectedAction.writesToSource || archiveDeletes
        b.tvRemoteSourceReadOnlyHint.isVisible = srcPlace?.readOnly == true && sourceNeedsWrite
        b.tvRemoteDestReadOnlyHint.isVisible =
            selectedAction.requiresDestination && dstPlace?.readOnly == true
    }

    private fun submit(b: DialogRemoteScheduledOperationBinding) {
        // A retry withdraws the previous refusal: the line is reused for the next verdict,
        // and a passing build must not leave a stale error on screen.
        formErrorShowing = false
        val existing = editing
        if (existing?.definition?.sealed == true) {
            val toggled = existing.definition.copy(enabled = b.switchRemoteOpEnabled.isChecked)
            sendEdit(b, existing, toggled)
            return
        }
        val built = validateAndBuild(b) ?: return
        if (existing == null) {
            sendCreate(b, built)
        } else {
            sendEdit(b, existing, built)
        }
    }

    private fun sendCreate(b: DialogRemoteScheduledOperationBinding, definition: RemoteScheduleDefinition) {
        setBusy(b, true)
        onSubmitCreate(definition) { diagnosis ->
            setBusy(b, false)
            if (diagnosis == null) {
                dialog?.dismiss()
            } else {
                showError(b, ExchangeMessageText.twoParts(activity, diagnosis.message))
            }
        }
    }

    private fun sendEdit(
        b: DialogRemoteScheduledOperationBinding,
        existing: RemoteScheduleOperation,
        edited: RemoteScheduleDefinition,
    ) {
        setBusy(b, true)
        onSubmitEdit(existing.operationId, existing.definition, edited) { diagnosis ->
            setBusy(b, false)
            if (diagnosis == null) {
                dialog?.dismiss()
            } else {
                showError(b, ExchangeMessageText.twoParts(activity, diagnosis.message))
            }
        }
    }

    private fun validateAndBuild(b: DialogRemoteScheduledOperationBinding): RemoteScheduleDefinition? {
        val source = resolveLocationInput(selectedSource, b.etRemoteSourcePath.text?.toString().orEmpty())
        val dest = resolveLocationInput(selectedDest, b.etRemoteDestPath.text?.toString().orEmpty())
        val intervalMinutes = parseIntervalMinutes(b)
        val keepCount = b.etRemoteKeepCount.text?.toString()?.trim()?.toIntOrNull()
        val error = firstValidationError(b, source, dest, intervalMinutes, keepCount)
        return if (error != null) {
            showError(b, error)
            null
        } else {
            buildDefinition(b, requireNotNull(source), dest, intervalMinutes, keepCount)
        }
    }

    private fun firstValidationError(
        b: DialogRemoteScheduledOperationBinding,
        source: RemoteScheduleLocation?,
        dest: RemoteScheduleLocation?,
        intervalMinutes: Int,
        keepCount: Int?,
    ): String? {
        val archiveDeletes = selectedAction == RemoteScheduleAction.ARCHIVE &&
            b.switchRemoteDeleteOriginals.isChecked
        val sourceNeedsWrite = selectedAction.writesToSource || archiveDeletes
        val srcPath = b.etRemoteSourcePath.text?.toString()?.trim().orEmpty()
        val dstPath = b.etRemoteDestPath.text?.toString()?.trim().orEmpty()
        return when {
            source == null -> activity.getString(R.string.remote_schedule_error_source_required)
            !RemoteScheduleCodec.isValidRelativePath(srcPath) ->
                activity.getString(R.string.remote_schedule_error_path_invalid)
            placeFor(source)?.readOnly == true && sourceNeedsWrite ->
                activity.getString(R.string.remote_schedule_error_source_readonly)
            selectedAction.requiresDestination && dest == null ->
                activity.getString(R.string.remote_schedule_error_dest_required)
            selectedAction.requiresDestination && !RemoteScheduleCodec.isValidRelativePath(dstPath) ->
                activity.getString(R.string.remote_schedule_error_path_invalid)
            selectedAction.requiresDestination && placeFor(dest)?.readOnly == true ->
                activity.getString(R.string.remote_schedule_error_dest_readonly)
            intervalMinutes < RemoteScheduleCodec.MIN_INTERVAL_MINUTES ->
                activity.getString(R.string.remote_schedule_error_interval_min)
            selectedAction == RemoteScheduleAction.BACKUP &&
                keepCount !in RemoteScheduleCodec.MIN_KEEP_COUNT..RemoteScheduleCodec.MAX_KEEP_COUNT ->
                activity.getString(R.string.remote_schedule_error_keep_count)
            else -> null
        }
    }

    private fun buildDefinition(
        b: DialogRemoteScheduledOperationBinding,
        source: RemoteScheduleLocation,
        dest: RemoteScheduleLocation?,
        intervalMinutes: Int,
        keepCount: Int?,
    ): RemoteScheduleDefinition {
        val selectedTypes = collectFileTypes(b)
        val conditions = editing?.definition?.conditions
        return RemoteScheduleDefinition(
            name = b.etRemoteOpName.text?.toString()?.trim()?.takeIf { it.isNotEmpty() },
            enabled = b.switchRemoteOpEnabled.isChecked,
            action = selectedAction,
            source = source,
            destination = if (selectedAction.requiresDestination) dest else null,
            fileTypes = selectedTypes,
            timeFilter = selectedTimeFilter,
            conditions = conditions,
            at = RemoteScheduleTimeOfDay(selectedHour, selectedMinute),
            intervalMinutes = intervalMinutes,
            conflict = if (selectedAction.supportsConflict) selectedConflict else null,
            deleteOriginalsAfterVerify = if (selectedAction == RemoteScheduleAction.ARCHIVE) {
                b.switchRemoteDeleteOriginals.isChecked
            } else {
                null
            },
            keepCount = if (selectedAction == RemoteScheduleAction.BACKUP) keepCount else null,
            sealed = false,
        )
    }

    private fun collectFileTypes(b: DialogRemoteScheduledOperationBinding): Set<RemoteScheduleFileType> {
        val chosen = buildSet {
            if (b.cbRemoteTypeImages.isChecked) add(RemoteScheduleFileType.IMAGES)
            if (b.cbRemoteTypeAudio.isChecked) add(RemoteScheduleFileType.AUDIO)
            if (b.cbRemoteTypeVideo.isChecked) add(RemoteScheduleFileType.VIDEO)
            if (b.cbRemoteTypeDocs.isChecked) add(RemoteScheduleFileType.DOCUMENTS)
        }
        return if (chosen.size == RemoteScheduleFileType.entries.size) emptySet() else chosen
    }

    private fun parseIntervalMinutes(b: DialogRemoteScheduledOperationBinding): Int {
        val hours = b.etRemoteIntervalHours.text?.toString()?.trim()?.toIntOrNull() ?: 0
        val minutes = b.etRemoteIntervalMinutes.text?.toString()?.trim()?.toIntOrNull() ?: 0
        return hours * MINUTES_PER_HOUR + minutes
    }

    private fun resolveLocationInput(base: RemoteScheduleLocation?, rawPath: String): RemoteScheduleLocation? =
        when (base) {
            is RemoteScheduleLocation.Resource -> base.copy(path = rawPath.trim())
            is RemoteScheduleLocation.LocalDisplay -> base
            null -> null
        }

    private fun setBusy(b: DialogRemoteScheduledOperationBinding, busy: Boolean) {
        b.btnRemoteSave.isEnabled = !busy
        b.btnRemoteCancel.isEnabled = !busy
        b.progressRemotePlaces.isVisible = busy
    }

    private fun showError(b: DialogRemoteScheduledOperationBinding, message: String) {
        b.tvRemoteDialogError.text = message
        b.tvRemoteDialogError.isVisible = true
        formErrorShowing = true
    }

    private fun showPlacesError(b: DialogRemoteScheduledOperationBinding, message: String) {
        b.tvRemoteDialogError.text = message
        b.tvRemoteDialogError.isVisible = true
    }

    private fun placeFor(location: RemoteScheduleLocation?): RemoteSchedulePlace? =
        (location as? RemoteScheduleLocation.Resource)?.let { res ->
            places.firstOrNull { it.deviceId == res.deviceId && it.resourceId == res.resourceId }
        }

    private fun placeLabel(place: RemoteSchedulePlace): String =
        if (place.readOnly) {
            activity.getString(R.string.remote_schedule_readonly_tag, place.name)
        } else {
            place.name
        }

    private fun locationLabel(location: RemoteScheduleLocation?): String = when (location) {
        is RemoteScheduleLocation.LocalDisplay ->
            activity.getString(R.string.remote_schedule_local_folder_tag, location.label)
        is RemoteScheduleLocation.Resource ->
            placeFor(location)?.let(::placeLabel) ?: location.resourceId
        null -> ""
    }

    private fun actionLabel(action: RemoteScheduleAction): String = when (action) {
        RemoteScheduleAction.COPY -> activity.getString(R.string.scheduled_ops_op_copy)
        RemoteScheduleAction.MOVE -> activity.getString(R.string.scheduled_ops_op_move)
        RemoteScheduleAction.DELETE -> activity.getString(R.string.scheduled_ops_op_delete)
        RemoteScheduleAction.ARCHIVE -> activity.getString(R.string.scheduled_ops_op_archive)
        RemoteScheduleAction.BACKUP -> activity.getString(R.string.remote_schedule_action_backup)
    }

    private fun timeFilterLabel(filter: RemoteScheduleTimeFilter): String = when (filter) {
        RemoteScheduleTimeFilter.ALL -> activity.getString(R.string.scheduled_ops_time_all)
        RemoteScheduleTimeFilter.SINCE_LAST_RUN -> activity.getString(R.string.scheduled_ops_time_since_last)
        RemoteScheduleTimeFilter.LAST_HOUR -> activity.getString(R.string.scheduled_ops_time_last_hour)
        RemoteScheduleTimeFilter.LAST_DAY -> activity.getString(R.string.scheduled_ops_time_last_day)
    }

    private fun conflictLabel(conflict: RemoteScheduleConflict): String = when (conflict) {
        RemoteScheduleConflict.SKIP -> activity.getString(R.string.remote_schedule_conflict_skip)
        RemoteScheduleConflict.OVERWRITE -> activity.getString(R.string.remote_schedule_conflict_overwrite)
        RemoteScheduleConflict.KEEP_BOTH -> activity.getString(R.string.remote_schedule_conflict_keep_both)
    }

    private companion object {
        const val DEFAULT_START_HOUR = 2
        const val DEFAULT_INTERVAL_MINUTES = 1_440
        const val DEFAULT_KEEP_COUNT = 5
        const val MINUTES_PER_HOUR = 60
    }
}
