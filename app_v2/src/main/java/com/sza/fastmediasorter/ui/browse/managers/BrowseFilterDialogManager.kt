package com.sza.fastmediasorter.ui.browse.managers

import android.app.DatePickerDialog
import android.content.res.Configuration
import android.view.LayoutInflater
import android.view.View
import android.widget.CheckBox
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.util.Consumer
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.core.di.UnitSystemEntryPoint
import com.sza.fastmediasorter.databinding.DialogFilterBinding
import com.sza.fastmediasorter.domain.model.FileFilter
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.Quantity
import com.sza.fastmediasorter.ui.common.dialog.DialogWindowSizer
import com.sza.fastmediasorter.ui.common.help.DialogHelpEntryManager
import com.sza.fastmediasorter.ui.settings.SettingsActivity
import com.sza.fastmediasorter.util.showBoundToHost
import dagger.hilt.android.EntryPointAccessors
import java.util.Calendar

internal class BrowseFilterDialogManager(
    private val activity: AppCompatActivity,
    private val callbacks: BrowseDialogHelper.DialogCallbacks,
    private val mediaCapabilities: MediaCapabilities
) {
    // S2795: built by hand rather than by Hilt, so it reaches the format seam the way the project's
    // other out-of-graph surfaces do. The system itself is read per call, which is what makes a
    // switched setting show the next time the dialog is built.
    private val unitSeam: UnitSystemEntryPoint by lazy {
        EntryPointAccessors.fromApplication(activity.applicationContext, UnitSystemEntryPoint::class.java)
    }

    // Held here rather than inside one dialog: a date picker left open across a rotation answers into
    // the rebuilt dialog.
    private var minDate: Long? = null
    private var maxDate: Long? = null
    private var openBinding: DialogFilterBinding? = null
    private var datePicker: DatePickerDialog? = null

    fun showFilterDialog(
        currentFilter: FileFilter?,
        allowedMediaTypes: Set<MediaType>? = null,
        hiddenBySizeLimitCount: Int = 0
    ) {
        val dialogBinding = DialogFilterBinding.inflate(LayoutInflater.from(activity))

        val allowed = allowedMediaTypes ?: MediaType.entries.toSet()
        val allTypesSelected = currentFilter?.mediaTypes == null
        val typeOptions = listOf(
            MediaTypeOption(MediaType.IMAGE, dialogBinding.cbFilterImage, mediaCapabilities.supportsImages),
            MediaTypeOption(MediaType.VIDEO, dialogBinding.cbFilterVideo, mediaCapabilities.supportsVideo),
            MediaTypeOption(MediaType.AUDIO, dialogBinding.cbFilterAudio, mediaCapabilities.supportsAudio),
            MediaTypeOption(MediaType.GIF, dialogBinding.cbFilterGif, mediaCapabilities.supportsImages),
            MediaTypeOption(MediaType.TEXT, dialogBinding.cbFilterText, mediaCapabilities.supportsDocuments),
            MediaTypeOption(MediaType.PDF, dialogBinding.cbFilterPdf, mediaCapabilities.supportsDocuments),
            MediaTypeOption(MediaType.EPUB, dialogBinding.cbFilterEpub, mediaCapabilities.supportsEpub),
            MediaTypeOption(MediaType.OFFICE_DOCUMENT, dialogBinding.cbFilterOffice, mediaCapabilities.supportsDocuments)
        )

        typeOptions.forEach { option ->
            val isVisible = option.type in allowed && option.isSupported
            option.applyState(
                visible = isVisible,
                checked = isVisible && (
                    allTypesSelected || currentFilter?.mediaTypes?.contains(option.type) == true
                )
            )
        }

        openBinding = dialogBinding
        bindDateFields(dialogBinding, currentFilter)

        currentFilter?.minSizeMb?.let {
            dialogBinding.etMinSize.setText(activity.getString(R.string.string_format, it.toString()))
        }
        currentFilter?.maxSizeMb?.let {
            dialogBinding.etMaxSize.setText(activity.getString(R.string.string_format, it.toString()))
        }
        dialogBinding.rowShowSystemFolders.isChecked = currentFilter?.showSystemFolders == true

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.filter)
            .setView(dialogBinding.root)
            .create()

        bindGlobalSizeLimitsHint(dialogBinding, dialog, hiddenBySizeLimitCount)
        bindFilterDialogButtons(dialogBinding, dialog, typeOptions, allowed, currentFilter?.nameContains)

        dialog.showBoundToHost(activity)?.let { shown ->
            DialogWindowSizer.applyTo(shown, maxWidthRes = R.dimen.dialog_filter_max_width)
            DialogHelpEntryManager.attach(shown, "dialog_filter")
            rebuildOnRotation(shown) {
                reopenWithInput(dialogBinding, shown, typeOptions, currentFilter?.nameContains) { typed ->
                    showFilterDialog(typed, allowedMediaTypes, hiddenBySizeLimitCount)
                }
            }
        }
        com.sza.fastmediasorter.core.ui.DialogAccessibilityHelper.applyInitialFocus(dialog)
    }

    private fun bindDateFields(dialogBinding: DialogFilterBinding, currentFilter: FileFilter?) {
        minDate = currentFilter?.minDate
        maxDate = currentFilter?.maxDate
        minDate?.let { dialogBinding.etMinDate.setText(formatDate(it)) }
        maxDate?.let { dialogBinding.etMaxDate.setText(formatDate(it)) }

        dialogBinding.etMinDate.setOnClickListener {
            showDatePicker(minDate) { selectedDate ->
                minDate = selectedDate
                openBinding?.etMinDate?.setText(formatDate(selectedDate))
            }
        }
        dialogBinding.etMaxDate.setOnClickListener {
            showDatePicker(maxDate) { selectedDate ->
                maxDate = selectedDate
                openBinding?.etMaxDate?.setText(formatDate(selectedDate))
            }
        }
    }

    // The activity absorbs a rotation, so an open window keeps the other orientation's layout and its
    // body collapses.
    private fun rebuildOnRotation(dialog: AlertDialog, rebuild: () -> Unit) {
        val shownIn = activity.resources.configuration.orientation
        val listener = object : Consumer<Configuration> {
            override fun accept(value: Configuration) {
                if (value.orientation == shownIn) return
                activity.removeOnConfigurationChangedListener(this)
                val picker = datePicker?.takeIf { it.isShowing }
                if (picker == null) {
                    rebuild()
                } else {
                    picker.setOnDismissListener { rebuild() }
                }
            }
        }
        activity.addOnConfigurationChangedListener(listener)
        dialog.setOnDismissListener { activity.removeOnConfigurationChangedListener(listener) }
    }

    private fun reopenWithInput(
        dialogBinding: DialogFilterBinding,
        dialog: AlertDialog,
        typeOptions: List<MediaTypeOption>,
        nameContains: String?,
        show: (FileFilter) -> Unit
    ) {
        if (!dialog.isShowing) return
        val typed = readInput(dialogBinding, typeOptions, nameContains)
        // The raw text, so that "1" does not come back as "1.0".
        val minSizeText = dialogBinding.etMinSize.text?.toString()
        val maxSizeText = dialogBinding.etMaxSize.text?.toString()
        dialog.dismiss()
        show(typed)
        openBinding?.etMinSize?.setText(minSizeText)
        openBinding?.etMaxSize?.setText(maxSizeText)
    }

    /** The form as it stands: the media types are the ticked ones, none of them included. */
    private fun readInput(
        dialogBinding: DialogFilterBinding,
        typeOptions: List<MediaTypeOption>,
        nameContains: String?
    ): FileFilter = FileFilter(
        nameContains = nameContains,
        minDate = minDate,
        maxDate = maxDate,
        minSizeMb = dialogBinding.etMinSize.text?.toString()?.trim()?.toFloatOrNull(),
        maxSizeMb = dialogBinding.etMaxSize.text?.toString()?.trim()?.toFloatOrNull(),
        mediaTypes = typeOptions
            .filter { it.checkbox.isChecked && it.checkbox.visibility == View.VISIBLE }
            .mapTo(mutableSetOf()) { it.type },
        showSystemFolders = dialogBinding.rowShowSystemFolders.isChecked
    )

    private fun bindGlobalSizeLimitsHint(
        dialogBinding: DialogFilterBinding,
        dialog: androidx.appcompat.app.AlertDialog,
        hiddenBySizeLimitCount: Int
    ) {
        dialogBinding.tvGlobalSizeLimitsNote.text = if (hiddenBySizeLimitCount > 0) {
            activity.getString(R.string.filter_global_size_limits_hidden_note, hiddenBySizeLimitCount)
        } else {
            activity.getString(R.string.filter_global_size_limits_note)
        }
        dialogBinding.btnOpenSizeLimitsSettings.setOnClickListener {
            dialog.dismiss()
            activity.startActivity(SettingsActivity.openMediaSectionIntent(activity))
        }
    }

    private fun bindFilterDialogButtons(
        dialogBinding: DialogFilterBinding,
        dialog: androidx.appcompat.app.AlertDialog,
        typeOptions: List<MediaTypeOption>,
        allowed: Set<MediaType>,
        nameContains: String?
    ) {
        dialogBinding.btnClearFilter.setOnClickListener {
            callbacks.onFilterApplied(null)
            dialog.dismiss()
        }
        dialogBinding.btnResetTypes.setOnClickListener {
            typeOptions.forEach { option ->
                if (option.checkbox.visibility == View.VISIBLE) {
                    option.checkbox.isChecked = true
                }
            }
        }
        dialogBinding.btnCancelFilter.setOnClickListener {
            dialog.dismiss()
        }
        dialogBinding.btnApplyFilter.setOnClickListener {
            val typed = readInput(dialogBinding, typeOptions, nameContains)
            val selectedTypes = typed.mediaTypes.orEmpty()
            val filter = typed.copy(
                mediaTypes = if (selectedTypes == allowed) null else selectedTypes.ifEmpty { null }
            )
            callbacks.onFilterApplied(if (filter.isEmpty()) null else filter)
            dialog.dismiss()
        }
    }

    fun formatDate(timestamp: Long): String =
        unitSeam.quantityFormatter().format(Quantity.Date(timestamp), unitSeam.unitSystemProvider().value)

    private fun showDatePicker(currentDate: Long?, onDateSelected: (Long) -> Unit) {
        val calendar = Calendar.getInstance()
        if (currentDate != null) {
            calendar.timeInMillis = currentDate
        }

        datePicker = DatePickerDialog(
            activity,
            { _, year, month, dayOfMonth ->
                calendar.set(year, month, dayOfMonth)
                onDateSelected(calendar.timeInMillis)
            },
            calendar.get(Calendar.YEAR),
            calendar.get(Calendar.MONTH),
            calendar.get(Calendar.DAY_OF_MONTH)
        ).also { it.show() }
    }

    private data class MediaTypeOption(
        val type: MediaType,
        val checkbox: CheckBox,
        val isSupported: Boolean
    ) {
        fun applyState(visible: Boolean, checked: Boolean) {
            val visibility = if (visible) View.VISIBLE else View.GONE
            (checkbox.parent as View).visibility = visibility
            checkbox.visibility = visibility
            checkbox.isChecked = checked
        }
    }
}
