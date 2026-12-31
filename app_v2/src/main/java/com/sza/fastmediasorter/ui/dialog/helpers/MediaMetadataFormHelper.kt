package com.sza.fastmediasorter.ui.dialog.helpers

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.DialogMediaMetadataEditBinding
import com.sza.fastmediasorter.domain.model.AudioTagEditSpec
import com.sza.fastmediasorter.domain.model.MetadataBatchInspection
import com.sza.fastmediasorter.domain.model.MetadataEditTargetType
import com.sza.fastmediasorter.domain.model.MetadataReadOnlyReason
import com.sza.fastmediasorter.domain.model.PhotoMetadataEditSpec
import com.sza.fastmediasorter.ui.browse.AdapterFileInfoFormatter
import com.sza.fastmediasorter.util.showBoundToHost
import java.util.Calendar

/**
 * Owns view binding, form state, date/time pickers, and edit-spec extraction for
 * [com.sza.fastmediasorter.ui.dialog.MediaMetadataEditDialog].
 */
internal class MediaMetadataFormHelper(
    private val context: Context,
    private val binding: DialogMediaMetadataEditBinding,
) {
    private companion object {
        const val MS_PER_MINUTE = 60_000L
        const val MS_PER_HOUR = 60L * MS_PER_MINUTE
    }

    private var pickedCalendar: Calendar = Calendar.getInstance()
    private var initialDescription: String = ""
    private var initialArtist: String = ""
    private var initialTitle: String = ""
    private var initialAlbum: String = ""

    fun bindInspection(inspection: MetadataBatchInspection) {
        bindHeaderSubtitle(inspection)
        bindNoticeAndActions(inspection)
        when (inspection.targetType) {
            MetadataEditTargetType.PHOTO -> {
                binding.sectionPhotoMetadata.isVisible = true
                binding.sectionAudioMetadata.isVisible = false
                bindPhotoSection(inspection)
            }
            MetadataEditTargetType.AUDIO -> {
                binding.sectionPhotoMetadata.isVisible = false
                binding.sectionAudioMetadata.isVisible = true
                bindAudioSection(inspection)
            }
            MetadataEditTargetType.UNSUPPORTED -> {
                binding.sectionPhotoMetadata.isVisible = false
                binding.sectionAudioMetadata.isVisible = false
            }
        }
    }

    private fun bindHeaderSubtitle(inspection: MetadataBatchInspection) {
        val countText = when (inspection.targetType) {
            MetadataEditTargetType.PHOTO -> context.getString(
                R.string.metadata_edit_selected_photos,
                inspection.eligibleCount,
            )
            MetadataEditTargetType.AUDIO -> context.getString(
                R.string.metadata_edit_selected_audio,
                inspection.eligibleCount,
            )
            MetadataEditTargetType.UNSUPPORTED -> ""
        }
        val skippedText = if (inspection.skippedCount > 0) {
            context.getString(R.string.metadata_edit_skipped_note, inspection.skippedCount)
        } else {
            ""
        }
        val combined = listOf(countText, skippedText).filter { it.isNotEmpty() }.joinToString(" · ")
        binding.tvMetadataSubtitle.isVisible = combined.isNotEmpty()
        binding.tvMetadataSubtitle.text = combined
    }

    private fun bindNoticeAndActions(inspection: MetadataBatchInspection) {
        val isPhoto = inspection.targetType == MetadataEditTargetType.PHOTO
        val isAudio = inspection.targetType == MetadataEditTargetType.AUDIO
        val allUnsupported = inspection.eligibleCount > 0 &&
            inspection.unsupportedFormatCount == inspection.eligibleCount
        val canWriteInPlace = inspection.writableCount > 0 && !inspection.isReadOnlySource

        val noticeText = when {
            inspection.readOnlyReason == MetadataReadOnlyReason.PERMISSION_MISSING ->
                context.getString(R.string.metadata_permission_missing_notice)
            inspection.readOnlyReason == MetadataReadOnlyReason.SCOPED_STORAGE_RESTRICTED ->
                context.getString(R.string.metadata_scoped_storage_notice)
            inspection.isReadOnlySource && (isPhoto || isAudio) ->
                context.getString(R.string.metadata_readonly_notice)
            isPhoto && allUnsupported ->
                context.getString(R.string.metadata_unsupported_image_notice)
            else -> null
        }
        val showGrantButton = inspection.readOnlyReason == MetadataReadOnlyReason.PERMISSION_MISSING
        binding.layoutMetadataNotice.isVisible = noticeText != null
        binding.tvMetadataNotice.text = noticeText.orEmpty()
        binding.btnGrantStorageAccess.isVisible = showGrantButton

        binding.btnSave.isVisible = canWriteInPlace
        binding.btnSaveAsCopy.isVisible = canWriteInPlace
        binding.btnSaveCopyToFolder.isVisible = !canWriteInPlace && !allUnsupported
        binding.btnShareCleanCopy.isVisible = isPhoto && (!canWriteInPlace || allUnsupported)
    }

    private fun bindPhotoSection(inspection: MetadataBatchInspection) {
        val n = inspection.eligibleCount.coerceAtLeast(1)
        binding.cbStripLocation.text = if (n > 1) {
            context.getString(R.string.metadata_clear_location_count, inspection.locationCount, n)
        } else {
            context.getString(R.string.metadata_clear_location)
        }
        binding.cbStripCamera.text = if (n > 1) {
            context.getString(R.string.metadata_clear_camera_count, inspection.cameraInfoCount, n)
        } else {
            context.getString(R.string.metadata_clear_camera)
        }
        binding.cbStripDateTime.text = if (n > 1) {
            context.getString(R.string.metadata_clear_datetime_count, inspection.dateTimeCount, n)
        } else {
            context.getString(R.string.metadata_clear_datetime)
        }

        val hasAny = inspection.anyRemovableCount > 0
        binding.tvNoPrivateDetails.isVisible = !hasAny
        binding.cbStripLocation.isEnabled = inspection.locationCount > 0
        binding.cbStripCamera.isEnabled = inspection.cameraInfoCount > 0
        binding.cbStripDateTime.isEnabled = inspection.dateTimeCount > 0
        binding.cbStripAll.isEnabled = hasAny

        pickedCalendar = Calendar.getInstance().apply {
            inspection.singlePhotoDateTimeMillis?.let { timeInMillis = it }
        }
        updateSelectedDateTimeLabel()

        initialDescription = inspection.singlePhotoDescription.orEmpty()
        binding.etPhotoDescription.setText(initialDescription)

        wirePhotoControls()
    }

    private fun wirePhotoControls() {
        binding.cbStripAll.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                if (binding.cbStripLocation.isEnabled) binding.cbStripLocation.isChecked = true
                if (binding.cbStripCamera.isEnabled) binding.cbStripCamera.isChecked = true
                if (binding.cbStripDateTime.isEnabled) binding.cbStripDateTime.isChecked = true
            }
            refreshPhotoEditEnabledState()
        }
        binding.cbStripDateTime.setOnCheckedChangeListener { _, _ -> refreshPhotoEditEnabledState() }

        binding.rgDateMode.setOnCheckedChangeListener { _, checkedId ->
            binding.layoutDateSetControls.isVisible = checkedId == R.id.rbDateSet
            binding.layoutDateShiftControls.isVisible = checkedId == R.id.rbDateShift
        }
        binding.btnPickDate.setOnClickListener { showDatePicker() }
        binding.btnPickTime.setOnClickListener { showTimePicker() }
    }

    private fun refreshPhotoEditEnabledState() {
        val clearingAll = binding.cbStripAll.isChecked
        val clearingDate = clearingAll || binding.cbStripDateTime.isChecked
        binding.rbDateKeep.isEnabled = !clearingDate
        binding.rbDateSet.isEnabled = !clearingDate
        binding.rbDateShift.isEnabled = !clearingDate
        if (clearingDate) {
            binding.rbDateKeep.isChecked = true
            binding.layoutDateSetControls.isVisible = false
            binding.layoutDateShiftControls.isVisible = false
        }
        binding.tilPhotoDescription.isEnabled = !clearingAll
    }

    private fun showDatePicker() {
        DatePickerDialog(
            context,
            { _, year, month, dayOfMonth ->
                pickedCalendar.set(Calendar.YEAR, year)
                pickedCalendar.set(Calendar.MONTH, month)
                pickedCalendar.set(Calendar.DAY_OF_MONTH, dayOfMonth)
                updateSelectedDateTimeLabel()
            },
            pickedCalendar.get(Calendar.YEAR),
            pickedCalendar.get(Calendar.MONTH),
            pickedCalendar.get(Calendar.DAY_OF_MONTH),
        ).showBoundToHost(context)
    }

    private fun showTimePicker() {
        TimePickerDialog(
            context,
            { _, hourOfDay, minute ->
                pickedCalendar.set(Calendar.HOUR_OF_DAY, hourOfDay)
                pickedCalendar.set(Calendar.MINUTE, minute)
                pickedCalendar.set(Calendar.SECOND, 0)
                updateSelectedDateTimeLabel()
            },
            pickedCalendar.get(Calendar.HOUR_OF_DAY),
            pickedCalendar.get(Calendar.MINUTE),
            true,
        ).showBoundToHost(context)
    }

    private fun updateSelectedDateTimeLabel() {
        binding.tvSelectedDateTime.text =
            AdapterFileInfoFormatter.formatTimestamp(context, pickedCalendar.timeInMillis)
    }

    private fun bindAudioSection(inspection: MetadataBatchInspection) {
        val allUnsupported = inspection.eligibleCount > 0 &&
            inspection.unsupportedFormatCount == inspection.eligibleCount
        binding.tvAudioUnsupported.isVisible = allUnsupported
        val isBatch = inspection.eligibleCount > 1
        binding.tvAudioBatchTitleNote.isVisible = isBatch && !allUnsupported
        binding.tilAudioTitle.isVisible = !isBatch

        initialArtist = inspection.audioArtist.orEmpty()
        initialTitle = inspection.audioTitle.orEmpty()
        initialAlbum = inspection.audioAlbum.orEmpty()

        binding.etAudioArtist.setText(initialArtist)
        binding.etAudioTitle.setText(initialTitle)
        binding.etAudioAlbum.setText(initialAlbum)

        val editable = !allUnsupported
        binding.tilAudioArtist.isEnabled = editable
        binding.tilAudioTitle.isEnabled = editable
        binding.tilAudioAlbum.isEnabled = editable
        if (allUnsupported) {
            binding.btnSave.isEnabled = false
            binding.btnSaveAsCopy.isEnabled = false
        }
    }

    fun buildPhotoEditSpec(): PhotoMetadataEditSpec {
        val stripAll = binding.cbStripAll.isChecked
        val stripDate = stripAll || binding.cbStripDateTime.isChecked
        val setDate = if (!stripDate && binding.rbDateSet.isChecked) pickedCalendar.timeInMillis else null
        val shiftMs = if (!stripDate && binding.rbDateShift.isChecked) readShiftMillis() else null
        val currentDesc = binding.etPhotoDescription.text?.toString().orEmpty()
        val updatedDesc = if (!stripAll && currentDesc != initialDescription) currentDesc else null

        return PhotoMetadataEditSpec(
            stripLocation = binding.cbStripLocation.isChecked,
            stripCameraInfo = binding.cbStripCamera.isChecked,
            stripSoftware = binding.cbStripCamera.isChecked,
            stripDateTime = binding.cbStripDateTime.isChecked,
            stripAllRemovable = stripAll,
            setDateTimeMillis = setDate,
            shiftDateTimeMillis = shiftMs,
            setDescription = updatedDesc,
        )
    }

    private fun readShiftMillis(): Long {
        val hours = binding.etShiftHours.text?.toString()?.toLongOrNull() ?: 0L
        val minutes = binding.etShiftMinutes.text?.toString()?.toLongOrNull() ?: 0L
        val magnitude = hours * MS_PER_HOUR + minutes * MS_PER_MINUTE
        return if (binding.rbShiftMinus.isChecked) -magnitude else magnitude
    }

    fun buildAudioEditSpec(isBatch: Boolean): AudioTagEditSpec {
        val artist = binding.etAudioArtist.text?.toString().orEmpty()
        val title = binding.etAudioTitle.text?.toString().orEmpty()
        val album = binding.etAudioAlbum.text?.toString().orEmpty()

        val updateArtist = artist != initialArtist || (isBatch && artist.isNotBlank())
        val updateTitle = !isBatch && title != initialTitle
        val updateAlbum = album != initialAlbum || (isBatch && album.isNotBlank())

        return AudioTagEditSpec(
            artist = artist,
            title = title,
            album = album,
            updateArtist = updateArtist,
            updateTitle = updateTitle,
            updateAlbum = updateAlbum,
        )
    }
}
