package com.sza.fastmediasorter.ui.search.helpers

import android.net.Uri
import android.view.View
import android.widget.Toast
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.FileProvider
import androidx.fragment.app.FragmentActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.share.ShareableContent
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.FileOperationType
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.search.UnifiedSearchResultItem
import com.sza.fastmediasorter.domain.usecase.FileOperationUseCase
import com.sza.fastmediasorter.domain.usecase.GetDestinationsUseCase
import com.sza.fastmediasorter.ui.browse.BrowseActivity
import com.sza.fastmediasorter.ui.dialog.FileOperationDestinationDialog
import com.sza.fastmediasorter.ui.player.PlayerActivity
import com.sza.fastmediasorter.ui.search.SearchResultActionKind
import com.sza.fastmediasorter.ui.search.UnifiedSearchViewModel
import com.sza.fastmediasorter.ui.share.SendToMenuManager
import com.sza.fastmediasorter.util.showBoundToHost
import timber.log.Timber
import java.io.File

/**
 * Owns result-row actions on the Unified Search screen: open in viewer, open parent folder,
 * Share, Copy, Move, and Delete.
 */
class UnifiedSearchFileActionsManager(
    private val activity: FragmentActivity,
    private val viewModel: UnifiedSearchViewModel,
    private val fileOperationUseCase: FileOperationUseCase,
    private val getDestinationsUseCase: GetDestinationsUseCase,
    private val sendToMenuManager: SendToMenuManager,
) {

    fun openInViewer(item: UnifiedSearchResultItem) {
        val intent = PlayerActivity.createPanelIntent(
            context = activity,
            resourceId = item.resourceId,
            initialIndex = 0,
            skipAvailabilityCheck = true,
            initialFilePath = item.file.path,
        )
        activity.startActivity(intent)
    }

    fun openParentFolder(item: UnifiedSearchResultItem) {
        val intent = BrowseActivity.createIntent(
            context = activity,
            resourceId = item.resourceId,
            skipAvailabilityCheck = true,
            initialFolderPath = item.parentFolderPath,
            initialFilePath = item.file.path,
        )
        activity.startActivity(intent)
    }

    fun showResultMenu(item: UnifiedSearchResultItem, anchor: View) {
        val popup = PopupMenu(activity, anchor)
        popup.menu.add(0, ACTION_OPEN_FOLDER, ORDER_OPEN_FOLDER, R.string.unified_search_action_open_folder)
        popup.menu.add(0, ACTION_SHARE, ORDER_SHARE, R.string.share)
        popup.menu.add(0, ACTION_COPY, ORDER_COPY, R.string.copy)
        popup.menu.add(0, ACTION_MOVE, ORDER_MOVE, R.string.move)
        popup.menu.add(0, ACTION_DELETE, ORDER_DELETE, R.string.delete)
        popup.setOnMenuItemClickListener { menuItem ->
            handleMenuSelection(menuItem.itemId, item)
        }
        popup.show()
    }

    fun dispatchResourceAction(
        item: UnifiedSearchResultItem,
        resource: MediaResource,
        settings: AppSettings,
        actionKind: SearchResultActionKind,
    ) {
        when (actionKind) {
            SearchResultActionKind.SHARE -> shareItem(item, resource, settings)
            SearchResultActionKind.COPY -> showTransferDialog(
                item = item,
                resource = resource,
                settings = settings,
                operationType = FileOperationType.COPY,
            )
            SearchResultActionKind.MOVE -> showTransferDialog(
                item = item,
                resource = resource,
                settings = settings,
                operationType = FileOperationType.MOVE,
            )
        }
    }

    private fun handleMenuSelection(itemId: Int, item: UnifiedSearchResultItem): Boolean {
        return when (itemId) {
            ACTION_OPEN_FOLDER -> {
                openParentFolder(item)
                true
            }
            ACTION_SHARE -> {
                viewModel.onRequestResourceAction(item, SearchResultActionKind.SHARE)
                true
            }
            ACTION_COPY -> {
                viewModel.onRequestResourceAction(item, SearchResultActionKind.COPY)
                true
            }
            ACTION_MOVE -> {
                viewModel.onRequestResourceAction(item, SearchResultActionKind.MOVE)
                true
            }
            ACTION_DELETE -> {
                confirmDelete(item)
                true
            }
            else -> false
        }
    }

    private fun shareItem(
        item: UnifiedSearchResultItem,
        resource: MediaResource,
        settings: AppSettings,
    ) {
        val mime = ShareableContent.mimeForMediaType(item.file.name, item.file.type)
        val containsPhotos = item.file.type == MediaType.IMAGE
        val content = if (resource.type == ResourceType.LOCAL) {
            val uri = if (item.file.path.startsWith(CONTENT_URI_PREFIX)) {
                // SAF folders expose content:// document URIs directly; File.exists() is always false for them.
                Uri.parse(item.file.path)
            } else {
                val localFile = File(item.file.path)
                if (!localFile.exists()) {
                    Toast.makeText(activity, R.string.error, Toast.LENGTH_SHORT).show()
                    return
                }
                try {
                    FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", localFile)
                } catch (exception: IllegalArgumentException) {
                    Timber.w(exception, "UnifiedSearch: FileProvider refused %s", item.file.path)
                    Toast.makeText(activity, R.string.error, Toast.LENGTH_SHORT).show()
                    return
                }
            }
            ShareableContent(
                uris = listOf(uri),
                mime = mime,
                mediaType = item.file.type,
                displayName = item.file.name,
                mediaFile = item.file,
                containsPhotos = containsPhotos,
            )
        } else {
            ShareableContent(
                uris = emptyList(),
                mime = mime,
                mediaType = item.file.type,
                displayName = item.file.name,
                mediaFile = item.file,
                sourcePath = item.file.path,
                containsPhotos = containsPhotos,
            )
        }
        sendToMenuManager.show(activity, content, settings)
    }

    private fun showTransferDialog(
        item: UnifiedSearchResultItem,
        resource: MediaResource,
        settings: AppSettings,
        operationType: FileOperationType,
    ) {
        val dialog = FileOperationDestinationDialog(
            context = activity,
            operationType = operationType,
            sourceFiles = listOf(File(item.file.path)),
            sourceFolderName = resource.name,
            currentResourceId = item.resourceId,
            currentBrowsePath = item.parentFolderPath,
            sourceCredentialsId = resource.credentialsId,
            fileOperationUseCase = fileOperationUseCase,
            getDestinationsUseCase = getDestinationsUseCase,
            overwriteFiles = if (operationType == FileOperationType.MOVE) {
                settings.overwriteOnMove
            } else {
                settings.overwriteOnCopy
            },
            showDetailedErrors = settings.showDetailedErrors,
            onComplete = {
                if (operationType == FileOperationType.MOVE) {
                    viewModel.onResultMoved(item)
                }
            },
        )
        dialog.showBoundToHost(activity)
    }

    private fun confirmDelete(item: UnifiedSearchResultItem) {
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.unified_search_delete_confirm_title)
            .setMessage(
                activity.getString(
                    R.string.unified_search_delete_confirm_message,
                    item.file.name,
                    item.resourceName,
                )
            )
            .setPositiveButton(R.string.delete) { _, _ ->
                viewModel.onDeleteResultConfirmed(
                    item = item,
                    deletedToastRes = R.string.unified_search_file_deleted_toast,
                    failedToastRes = R.string.unified_search_file_delete_failed_toast,
                )
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundToHost(activity)
    }

    private companion object {
        const val ACTION_OPEN_FOLDER = 1
        const val ACTION_SHARE = 2
        const val ACTION_COPY = 3
        const val ACTION_MOVE = 4
        const val ACTION_DELETE = 5

        const val ORDER_OPEN_FOLDER = 0
        const val ORDER_SHARE = 1
        const val ORDER_COPY = 2
        const val ORDER_MOVE = 3
        const val ORDER_DELETE = 4

        const val CONTENT_URI_PREFIX = "content://"
    }
}
