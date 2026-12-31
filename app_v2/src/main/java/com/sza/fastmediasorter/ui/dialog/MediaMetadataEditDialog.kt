package com.sza.fastmediasorter.ui.dialog

import android.app.Dialog
import android.content.Context
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.share.ShareableContent
import com.sza.fastmediasorter.core.util.PermissionHelper
import com.sza.fastmediasorter.databinding.DialogMediaMetadataEditBinding
import com.sza.fastmediasorter.di.MetadataEditEntryPoint
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.MetadataBatchInspection
import com.sza.fastmediasorter.domain.model.MetadataEditBatchOutcome
import com.sza.fastmediasorter.domain.model.MetadataEditTargetType
import com.sza.fastmediasorter.domain.model.MetadataSaveMode
import com.sza.fastmediasorter.domain.model.MetadataSaveOptions
import com.sza.fastmediasorter.domain.model.PhotoMetadataEditSpec
import com.sza.fastmediasorter.ui.common.dialog.DialogWindowSizer
import com.sza.fastmediasorter.ui.common.help.DialogHelpEntryManager
import com.sza.fastmediasorter.ui.dialog.helpers.MediaMetadataFormHelper
import com.sza.fastmediasorter.util.showBoundToHost
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File

/**
 * Dialog for clearing private photo details, editing/shifting capture dates and descriptions,
 * and editing audio Artist/Title/Album tags across single or multi-selected files.
 */
class MediaMetadataEditDialog(
    context: Context,
    private val files: List<MediaFile>,
    private val isResourceReadOnly: Boolean = false,
    private val onSaved: () -> Unit = {},
) : Dialog(context) {

    private lateinit var binding: DialogMediaMetadataEditBinding
    private lateinit var formHelper: MediaMetadataFormHelper
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var inspection: MetadataBatchInspection? = null
    private var pendingPermissionRecheck = false

    private val entryPoint: MetadataEditEntryPoint by lazy {
        EntryPointAccessors.fromApplication(context.applicationContext, MetadataEditEntryPoint::class.java)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = DialogMediaMetadataEditBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // The landscape form has two columns, which the shared phone width cannot hold.
        val landscape = context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        DialogWindowSizer.applyTo(this, wide = landscape)
        // The keyboard must shrink the scrolling part, not push the actions off the screen.
        window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        formHelper = MediaMetadataFormHelper(context, binding)
        setupButtons()
        loadInspection()
    }

    override fun onStart() {
        super.onStart()
        DialogHelpEntryManager.attach(this, "dialog_media_metadata_edit")
    }

    override fun onStop() {
        super.onStop()
        scope.cancel()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && pendingPermissionRecheck) {
            pendingPermissionRecheck = false
            loadInspection()
        }
    }

    private fun setupButtons() {
        binding.btnCancel.setOnClickListener { dismiss() }
        binding.btnSave.setOnClickListener { submit(MetadataSaveMode.IN_PLACE_WITH_TRASH, null) }
        binding.btnSaveAsCopy.setOnClickListener { submit(MetadataSaveMode.SAVE_AS_COPY, null) }
        binding.btnSaveCopyToFolder.setOnClickListener { openDestinationPicker() }
        binding.btnShareCleanCopy.setOnClickListener { shareCleanCopy() }
        binding.btnGrantStorageAccess.setOnClickListener { requestStorageAccess() }
    }

    private fun requestStorageAccess() {
        val activity = DialogHelpEntryManager.activityOf(context) ?: return
        pendingPermissionRecheck = true
        PermissionHelper.requestStoragePermission(activity)
    }

    private fun loadInspection() {
        setBusy(true, R.string.metadata_loading)
        scope.launch {
            try {
                val result = entryPoint.inspectMediaMetadataUseCase()(files, isResourceReadOnly)
                inspection = result
                formHelper.bindInspection(result)
                setBusy(false, R.string.metadata_loading)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalStateException) {
                Timber.w(e, "MediaMetadataEditDialog: inspection failed")
                setBusy(false, R.string.metadata_loading)
                Toast.makeText(context, R.string.metadata_save_failed, Toast.LENGTH_SHORT).show()
                dismiss()
            }
        }
    }

    private fun openDestinationPicker() {
        val current = inspection ?: return
        if (!hasValidChange(current, allowDefaultClean = true)) return
        scope.launch {
            val destinations = entryPoint.getWritableMetadataDestinationsUseCase()()
            if (destinations.isEmpty()) {
                Toast.makeText(context, R.string.metadata_save_failed, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val labels = destinations.map { it.name }.toTypedArray()
            MaterialAlertDialogBuilder(context)
                .setTitle(R.string.metadata_pick_folder_title)
                .setItems(labels) { _, index ->
                    submit(MetadataSaveMode.SAVE_COPY_TO_FOLDER, destinations[index].path)
                }
                .setNegativeButton(R.string.cancel, null)
                .showBoundToHost(context)
        }
    }

    private fun submit(saveMode: MetadataSaveMode, destinationDirPath: String?) {
        val current = inspection ?: return
        val allowDefaultClean = saveMode == MetadataSaveMode.SAVE_COPY_TO_FOLDER
        if (!hasValidChange(current, allowDefaultClean)) return
        setBusy(true, R.string.metadata_saving)
        scope.launch {
            val options = MetadataSaveOptions(
                saveMode = saveMode,
                destinationDirPath = destinationDirPath,
                isResourceReadOnly = isResourceReadOnly,
            )
            val outcome = executeEdit(current, options, allowDefaultClean)
            setBusy(false, R.string.metadata_saving)
            handleOutcome(outcome, saveMode)
        }
    }

    private suspend fun executeEdit(
        current: MetadataBatchInspection,
        options: MetadataSaveOptions,
        allowDefaultClean: Boolean,
    ): MetadataEditBatchOutcome = when (current.targetType) {
        MetadataEditTargetType.PHOTO -> {
            val rawSpec = formHelper.buildPhotoEditSpec()
            val effectiveSpec = if (rawSpec.isNoOp && allowDefaultClean) {
                PhotoMetadataEditSpec.CLEAN_SHARE
            } else {
                rawSpec
            }
            entryPoint.applyPhotoMetadataEditUseCase()(files, effectiveSpec, options)
        }
        MetadataEditTargetType.AUDIO -> {
            val spec = formHelper.buildAudioEditSpec(current.eligibleCount > 1)
            entryPoint.applyAudioTagsEditUseCase()(files, spec, options)
        }
        MetadataEditTargetType.UNSUPPORTED ->
            MetadataEditBatchOutcome(succeeded = 0, failed = files.size, skipped = 0, trashedCount = 0)
    }

    private fun hasValidChange(current: MetadataBatchInspection, allowDefaultClean: Boolean): Boolean {
        val valid = when (current.targetType) {
            MetadataEditTargetType.PHOTO ->
                allowDefaultClean || !formHelper.buildPhotoEditSpec().isNoOp
            MetadataEditTargetType.AUDIO ->
                !formHelper.buildAudioEditSpec(current.eligibleCount > 1).isNoOp
            MetadataEditTargetType.UNSUPPORTED -> false
        }
        if (!valid) {
            Toast.makeText(context, R.string.metadata_nothing_changed, Toast.LENGTH_SHORT).show()
        }
        return valid
    }

    private fun handleOutcome(outcome: MetadataEditBatchOutcome, saveMode: MetadataSaveMode) {
        if (outcome.succeeded > 0) {
            val message = when {
                saveMode != MetadataSaveMode.IN_PLACE_WITH_TRASH && outcome.succeeded == 1 ->
                    context.getString(R.string.metadata_saved_copy)
                outcome.succeeded == 1 && outcome.failed == 0 ->
                    context.getString(R.string.metadata_saved_single)
                else -> context.getString(
                    R.string.metadata_saved_batch,
                    outcome.succeeded,
                    outcome.succeeded + outcome.failed,
                )
            }
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            onSaved()
            dismiss()
        } else {
            Toast.makeText(context, R.string.metadata_save_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun shareCleanCopy() {
        val activity = DialogHelpEntryManager.activityOf(context) as? FragmentActivity
        val photos = files.filter { it.type == MediaType.IMAGE }
        if (activity == null || photos.isEmpty()) {
            Toast.makeText(context, R.string.share_clean_copy_failed, Toast.LENGTH_SHORT).show()
            return
        }
        scope.launch {
            val settings = entryPoint.getSettingsSnapshotUseCase()()
            val content = buildShareContent(photos)
            entryPoint.sendToMenuManager().show(activity, content, settings, initialCleanShare = true)
            dismiss()
        }
    }

    private fun buildShareContent(photos: List<MediaFile>): ShareableContent {
        val first = photos.first()
        val isRemote = first.path.contains("://") && !first.path.startsWith("content://")
        return if (isRemote && photos.size == 1) {
            ShareableContent(
                uris = emptyList(),
                mime = ShareableContent.mimeForMediaType(first.name, first.type),
                mediaType = first.type,
                displayName = first.name,
                mediaFile = first,
                sourcePath = first.path,
                containsPhotos = true,
            )
        } else {
            val uris = photos.mapNotNull { photo ->
                if (photo.path.startsWith("content://")) {
                    Uri.parse(photo.path)
                } else {
                    val file = File(photo.path)
                    if (file.exists()) {
                        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                    } else {
                        null
                    }
                }
            }
            ShareableContent(
                uris = uris,
                mime = if (uris.size == 1) {
                    ShareableContent.mimeForMediaType(first.name, first.type)
                } else {
                    "image/*"
                },
                mediaType = first.type,
                displayName = first.name,
                mediaFile = first.takeIf { photos.size == 1 },
                containsPhotos = true,
            )
        }
    }

    private fun setBusy(busy: Boolean, labelRes: Int) {
        binding.layoutMetadataProgress.isVisible = busy
        binding.tvMetadataProgress.setText(labelRes)
        binding.btnSave.isEnabled = !busy
        binding.btnSaveAsCopy.isEnabled = !busy
        binding.btnSaveCopyToFolder.isEnabled = !busy
        binding.btnShareCleanCopy.isEnabled = !busy
        binding.btnGrantStorageAccess.isEnabled = !busy
    }
}
