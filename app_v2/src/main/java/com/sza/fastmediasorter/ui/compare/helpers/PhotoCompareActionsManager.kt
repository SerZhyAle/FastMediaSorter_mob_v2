package com.sza.fastmediasorter.ui.compare.helpers

import android.text.format.DateFormat
import android.widget.Toast
import androidx.core.view.isVisible
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.formatFileSize
import com.sza.fastmediasorter.databinding.ActivityPhotoCompareBinding
import com.sza.fastmediasorter.databinding.ViewComparePhotoPaneBinding
import com.sza.fastmediasorter.domain.compare.ComparePaneSlot
import com.sza.fastmediasorter.domain.compare.ComparePhotoItem
import com.sza.fastmediasorter.domain.model.FileOperationType
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.ui.compare.ComparePaneUiState
import com.sza.fastmediasorter.ui.compare.PhotoCompareActivity
import com.sza.fastmediasorter.ui.compare.PhotoCompareEvent
import com.sza.fastmediasorter.ui.compare.PhotoCompareUiState
import com.sza.fastmediasorter.ui.compare.PhotoCompareViewModel
import com.sza.fastmediasorter.ui.dialog.FileOperationDestinationDialog
import com.sza.fastmediasorter.util.showBoundToHost
import java.util.Date

/**
 * Owns pane rendering, click wiring, image reload tracking, and Move/Delete dialogs so
 * [PhotoCompareActivity] stays a thin host (CLAUDE.md Rule 3).
 */
class PhotoCompareActionsManager(
    private val activity: PhotoCompareActivity,
    private val binding: ActivityPhotoCompareBinding,
    private val viewModel: PhotoCompareViewModel,
    private val imageLoader: PhotoCompareImageLoader,
    private val syncZoomController: CompareSyncZoomController,
) {
    private var lastLoadedVersionFirst = 0
    private var lastLoadedVersionSecond = 0
    private var activeMoveDialog: FileOperationDestinationDialog? = null

    fun setupListeners() {
        binding.btnSyncZoom.setOnClickListener {
            viewModel.toggleSyncZoom()
        }
        binding.paneFirst.photoView.contentDescription = activity.getString(R.string.compare_pane_first_cd)
        binding.paneSecond.photoView.contentDescription = activity.getString(R.string.compare_pane_second_cd)
        bindPaneClicks(binding.paneFirst, ComparePaneSlot.FIRST)
        bindPaneClicks(binding.paneSecond, ComparePaneSlot.SECOND)
    }

    fun render(state: PhotoCompareUiState) {
        if (binding.btnSyncZoom.isChecked != state.syncZoomEnabled) {
            binding.btnSyncZoom.isChecked = state.syncZoomEnabled
        }
        syncZoomController.setSyncEnabled(state.syncZoomEnabled)
        renderPane(binding.paneFirst, state.firstPane, state)
        renderPane(binding.paneSecond, state.secondPane, state)
    }

    fun handleEvent(event: PhotoCompareEvent) {
        when (event) {
            is PhotoCompareEvent.ShowMessage -> {
                Toast.makeText(activity, event.messageResId, Toast.LENGTH_SHORT).show()
            }
            is PhotoCompareEvent.RequestDeleteConfirm -> {
                showDeleteConfirmation(event.slot, event.item, event.softDelete)
            }
            is PhotoCompareEvent.OpenMoveDialog -> {
                showMoveDestinationDialog(event.slot, event.item, event.sourceResource)
            }
            is PhotoCompareEvent.FinishWithResult -> {
                event.toastResId?.let { Toast.makeText(activity, it, Toast.LENGTH_SHORT).show() }
                activity.finishWithComparisonResult(event.winnerPath, event.removedPaths)
            }
        }
    }

    fun release() {
        activeMoveDialog?.dismiss()
        activeMoveDialog = null
        syncZoomController.release()
        imageLoader.clear(binding.paneFirst.photoView, binding.paneSecond.photoView)
    }

    private fun bindPaneClicks(paneBinding: ViewComparePhotoPaneBinding, slot: ComparePaneSlot) {
        paneBinding.btnKeep.setOnClickListener { viewModel.keepPane(slot) }
        paneBinding.btnFavorite.setOnClickListener { viewModel.toggleFavorite(slot) }
        paneBinding.btnMove.setOnClickListener { viewModel.requestMove(slot) }
        paneBinding.btnDelete.setOnClickListener { viewModel.requestDelete(slot) }
        paneBinding.btnRetry.setOnClickListener { viewModel.retryPane(slot) }
    }

    private fun renderPane(
        paneBinding: ViewComparePhotoPaneBinding,
        paneState: ComparePaneUiState,
        overall: PhotoCompareUiState,
    ) {
        val item = paneState.item
        paneBinding.progressLoading.isVisible = paneState.isLoading
        paneBinding.layoutError.isVisible = paneState.hasError
        paneBinding.tvFileName.text = item?.name.orEmpty()
        paneBinding.tvFileMeta.text = formatMetadataLine(paneState)

        val isFavorite = item?.isFavorite == true
        paneBinding.btnFavorite.setIconResource(
            if (isFavorite) R.drawable.ic_star_filled else R.drawable.ic_star_outline
        )

        val enabled = !overall.isActionBusy && item != null
        paneBinding.btnKeep.isEnabled = enabled
        paneBinding.btnFavorite.isEnabled = enabled
        paneBinding.btnMove.isEnabled = enabled && overall.enableMoving && paneState.isWritable
        paneBinding.btnDelete.isEnabled = enabled && overall.allowDelete && paneState.isWritable

        maybeLoadPaneImage(paneBinding, paneState)
    }

    private fun maybeLoadPaneImage(
        paneBinding: ViewComparePhotoPaneBinding,
        paneState: ComparePaneUiState,
    ) {
        val request = paneState.imageRequest ?: return
        val lastVersion = if (paneState.slot == ComparePaneSlot.FIRST) {
            lastLoadedVersionFirst
        } else {
            lastLoadedVersionSecond
        }
        if (paneState.loadVersion <= lastVersion) return
        if (paneState.slot == ComparePaneSlot.FIRST) {
            lastLoadedVersionFirst = paneState.loadVersion
        } else {
            lastLoadedVersionSecond = paneState.loadVersion
        }

        syncZoomController.markReady(paneState.slot, false)
        imageLoader.load(
            targetView = paneBinding.photoView,
            request = request,
            onLoadStarted = { viewModel.onPaneLoadStarted(paneState.slot) },
            onLoaded = { width, height ->
                syncZoomController.markReady(paneState.slot, true)
                viewModel.onPaneLoaded(paneState.slot, width, height)
            },
            onLoadFailed = {
                syncZoomController.markReady(paneState.slot, false)
                viewModel.onPaneLoadFailed(paneState.slot)
            },
        )
    }

    private fun formatMetadataLine(paneState: ComparePaneUiState): String {
        val item = paneState.item ?: return ""
        val parts = mutableListOf<String>()
        val width = paneState.effectiveWidth
        val height = paneState.effectiveHeight
        if (width != null && height != null) {
            parts += "${width}x$height"
        }
        if (item.size > 0L) {
            parts += formatFileSize(activity, item.size)
        }
        val timestamp = item.displayTimestamp
        if (timestamp > 0L) {
            parts += DateFormat.getMediumDateFormat(activity).format(Date(timestamp))
        }
        return parts.joinToString(" - ")
    }

    private fun showDeleteConfirmation(
        slot: ComparePaneSlot,
        item: ComparePhotoItem,
        softDelete: Boolean,
    ) {
        val messageRes = if (softDelete) {
            R.string.compare_delete_confirm_trash
        } else {
            R.string.compare_delete_confirm_permanent
        }
        MaterialAlertDialogBuilder(
            activity,
            R.style.ThemeOverlay_FastMediaSorter_MaterialAlertDialog_Destructive,
        )
            .setTitle(R.string.delete)
            .setMessage(activity.getString(messageRes, item.name))
            .setPositiveButton(R.string.delete) { _, _ -> viewModel.confirmDeletePane(slot) }
            .setNegativeButton(R.string.cancel, null)
            .showBoundToHost(activity)
    }

    private fun showMoveDestinationDialog(
        slot: ComparePaneSlot,
        item: ComparePhotoItem,
        sourceResource: MediaResource?,
    ) {
        val currentState = viewModel.state.value
        var pickedDestination: MediaResource? = null
        activeMoveDialog?.dismiss()
        val dialog = FileOperationDestinationDialog(
            context = activity,
            operationType = FileOperationType.MOVE,
            sourceFiles = listOf(PhotoCompareViewModel.toProtocolFile(item.path)),
            sourceFolderName = sourceResource?.name.orEmpty(),
            currentResourceId = sourceResource?.id ?: item.resourceId ?: DEFAULT_RESOURCE_ID,
            currentBrowsePath = sourceResource?.path,
            sourceCredentialsId = sourceResource?.credentialsId,
            fileOperationUseCase = viewModel.fileOperationUseCase,
            getDestinationsUseCase = viewModel.getDestinationsUseCase,
            overwriteFiles = currentState.overwriteFiles,
            showDetailedErrors = currentState.showDetailedErrors,
            onComplete = { undoOp ->
                val movedPath = undoOp?.copiedFiles?.firstOrNull()
                viewModel.onMoveCompleted(slot, pickedDestination, movedPath)
            },
            onDestinationSelected = { destination ->
                pickedDestination = destination
            },
        )
        activeMoveDialog = dialog
        dialog.setOnDismissListener {
            if (activeMoveDialog === dialog) {
                activeMoveDialog = null
            }
        }
        dialog.show()
    }

    private companion object {
        const val DEFAULT_RESOURCE_ID = -1L
    }
}
