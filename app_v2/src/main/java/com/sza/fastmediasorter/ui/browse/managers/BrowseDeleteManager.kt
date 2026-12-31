package com.sza.fastmediasorter.ui.browse.managers

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.FileOperationType
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.DeleteByFileSizeUseCase
import com.sza.fastmediasorter.domain.usecase.DeletePathPolicy
import com.sza.fastmediasorter.domain.usecase.FileOperationResult
import com.sza.fastmediasorter.ui.browse.BrowseEvent
import com.sza.fastmediasorter.ui.browse.BrowseState
import com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferCoordinator
import com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferRequest
import com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferSource
import com.sza.fastmediasorter.ui.browse.transfer.TransferDoneMessage
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

/**
 * Manages file and directory deletion operations in the Browse screen.
 *
 * Responsibilities:
 * - Delete selected files and directories by enqueueing a [BrowseFileTransferRequest].
 * - Handle Android 11+ batch-delete permission grant callback.
 * - Scan/delete files by size ([scanBySize], [executeBySizeDeleteConfirmed]).
 *
 * Extracted from BrowseViewModel (Wave 1 decomposition - IV.1).
 */
@Suppress("LongParameterList") // Mirrors the host-supplied surface one-to-one, as the sibling browse managers do.
class BrowseDeleteManager(
    private val context: Context,
    private val settingsRepository: SettingsRepository,
    private val deleteByFileSizeUseCase: DeleteByFileSizeUseCase,
    private val browseTransferCoordinator: BrowseFileTransferCoordinator,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val stateFlow: StateFlow<BrowseState>,
    private val sendEvent: (BrowseEvent) -> Unit,
    private val setLoading: (Boolean) -> Unit,
    private val clearSelection: () -> Unit,
    private val removeFiles: (List<String>) -> Unit,
    private val reloadFiles: () -> Unit,
    private val loadResource: () -> Unit,
    private val refreshResourceCounts: suspend (Long) -> Unit = {},
    private val clearUndoOperation: () -> Unit = {},
    private val discardCopies: suspend (List<String>) -> Unit = {},
) {
    // The operation and the copies the consent on screen belongs to; a "no" removes the copies.
    private var consentOperation = FileOperationType.DELETE
    private var consentCopies: List<String> = emptyList()

    // Paths of the last delete handed to the worker, run again after a grant-only consent.
    @Volatile
    private var lastDeletePaths: Set<String> = emptySet()

    // Whether the last delete handed to the worker was a soft one: then an accepted consent means Android's trash.
    @Volatile
    private var lastDeleteSoft = false

    // What an accepted grant-only consent (API 29) still has to run; null when the system dialog does
    // the delete itself. Held here because the ViewModel outlives an activity recreation.
    private var pendingReplay: (() -> Unit)? = null

    // Prefer structured delete failures so browse surfaces reuse localized copy when handlers provide it.
    private fun formatFailureDetails(result: FileOperationResult.Failure): String {
        return if (result.errorRes != null) {
            context.getString(result.errorRes, *result.formatArgs.toTypedArray())
        } else {
            result.error.ifBlank { context.getString(R.string.error_reason_unknown) }
        }
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Delete files. Uses soft-delete (trash) when possible; hard-delete otherwise.
     * Emits [BrowseEvent.PermissionRequired] for Android 11+ scoped-storage batch ops.
     *
     * @param overridePaths When non-null, deletes exactly these paths instead of the
     *   global multiselect. Used by the per-file overflow menu so the user's existing
     *   multiselect remains untouched. When non-null, [clearSelection] is also skipped.
     */
    fun deleteSelectedFiles(overridePaths: Set<String>? = null) {
        val selectedPaths = (overridePaths ?: stateFlow.value.selectedFiles).toList()
        if (selectedPaths.isEmpty()) {
            sendEvent(BrowseEvent.ShowMessage(context.getString(R.string.no_files_selected)))
            return
        }
        val resource = stateFlow.value.resource ?: return
        val selectedSet = selectedPaths.toSet()
        val knownFiles = stateFlow.value.mediaFiles.associateBy { it.path }
        // The path the screen shows, as copy/move pass it: the file's parent differs from it in a flat
        // listing, and BrowseFileOperationsManager.maybeReattachToBrowseFolder would then navigate away.
        val screenBrowsePath = stateFlow.value.currentPath
        val settings = settingsRepository.getSettings()
        scope.launch(ioDispatcher) {
            val softDelete = settings.first().useTrash &&
                DeletePathPolicy.canUseSoftDelete(selectedPaths)
            val request = BrowseFileTransferRequest(
                operationType = FileOperationType.DELETE,
                sourceResourceId = resource.id,
                sourceResourceName = resource.name,
                sourceCredentialsId = resource.credentialsId,
                currentBrowsePath = screenBrowsePath,
                destinationPath = resource.path,
                destinationName = resource.name,
                overwriteFiles = false,
                sources = selectedPaths.map { path ->
                    val file = knownFiles[path]
                    BrowseFileTransferSource(
                        path = path,
                        displayName = file?.name ?: path.substringAfterLast('/'),
                        size = file?.size ?: 0L,
                        isDirectory = file?.isDirectory == true,
                    )
                },
                softDelete = softDelete,
            )
            when (browseTransferCoordinator.enqueueIfIdle(request)) {
                is BrowseFileTransferCoordinator.EnqueueResult.ActiveAlreadyRunning -> {
                    sendEvent(BrowseEvent.ShowMessage(context.getString(R.string.browse_transfer_already_running)))
                }
                is BrowseFileTransferCoordinator.EnqueueResult.Enqueued -> {
                    lastDeletePaths = selectedSet
                    lastDeleteSoft = softDelete
                    if (selectedSet.size > 10) {
                        val count = selectedSet.size
                        val message =
                            context.resources.getQuantityString(R.plurals.deleting_n_files_plural, count, count)
                        sendEvent(BrowseEvent.ShowMessage(message))
                    }
                }
            }
        }
    }

    /** Records what [onDeletePermissionGranted] must do if the consent about to be shown is accepted. */
    fun onConsentRequested(operationType: FileOperationType, grantOnly: Boolean, copies: List<String> = emptyList()) {
        consentOperation = operationType
        consentCopies = copies
        pendingReplay = if (grantOnly) replayFor(operationType) else null
    }

    private fun replayFor(operationType: FileOperationType): () -> Unit {
        val paths = lastDeletePaths
        return if (operationType == FileOperationType.DELETE && paths.isNotEmpty()) {
            { replayDelete(paths) }
        } else {
            // A second copy or move would meet the destination the first one already wrote.
            { sendEvent(BrowseEvent.ShowMessage(context.getString(R.string.permission_error_retry))) }
        }
    }

    /**
     * The user accepted a consent dialog. A grant-only consent (API 29) changed nothing, so the armed
     * replay runs. Otherwise (Android 11+) the system has deleted the files it was asked about: the disk
     * says which, and what is still there is deleted now or reported as not moved.
     */
    fun onDeletePermissionGranted() {
        Timber.i("BrowseDeleteManager.onDeletePermissionGranted: called")
        val replay = pendingReplay
        pendingReplay = null
        if (replay != null) {
            Timber.i("BrowseDeleteManager: consent only granted access, running the operation again")
            replay()
            return
        }
        val operation = consentOperation
        val selected = stateFlow.value.selectedFiles.toList()
        val asked = lastDeletePaths.toList()
            .takeIf { operation == FileOperationType.DELETE && it.isNotEmpty() }
            ?: selected
        val listed = stateFlow.value.mediaFiles.map { it.path }
        consentOperation = FileOperationType.DELETE
        consentCopies = emptyList()
        // At once: what Android removes is not in the trash, so an older Undo must not outlive it.
        clearUndoOperation()
        clearSelection()
        scope.launch(ioDispatcher) {
            val (left, goneAsked) = asked.partition { isStillOnDisk(it) }
            val gone = if (operation == FileOperationType.DELETE) {
                goneAsked
            } else {
                (goneAsked + listed.filter { isRemovedLocalFile(it) }).distinct()
            }
            Timber.i("BrowseDeleteManager: after consent %d gone, %d still there", gone.size, left.size)
            val inSystemTrash = operation == FileOperationType.DELETE && lastDeleteSoft
            withContext(Dispatchers.Main) { reportAfterConsent(operation, gone, left, inSystemTrash) }
        }
    }

    /** The user said no: a move takes its copies back and says what had already left. */
    fun onDeletePermissionDenied() {
        val operation = consentOperation
        val copies = consentCopies
        val listed = stateFlow.value.mediaFiles.map { it.path }
        pendingReplay = null
        consentOperation = FileOperationType.DELETE
        consentCopies = emptyList()
        scope.launch(ioDispatcher) {
            discardCopies(copies)
            // The app's own files may have been moved before Android was asked about the others.
            val moved = listed.filter { operation == FileOperationType.MOVE && isRemovedLocalFile(it) }
            withContext(Dispatchers.Main) {
                if (moved.isEmpty()) reloadFiles() else reportAfterConsent(operation, moved, emptyList(), false)
            }
        }
    }

    // Only a local path can be looked at; any other address counts as handled, as the system dialog is
    // never raised for one.
    private fun isStillOnDisk(path: String): Boolean = path.startsWith("/") && File(path).exists()

    private fun isRemovedLocalFile(path: String): Boolean = path.startsWith("/") && !File(path).exists()

    private fun replayDelete(paths: Set<String>) {
        scope.launch(ioDispatcher) {
            val left = paths.filterNotTo(mutableSetOf()) { isRemovedLocalFile(it) }
            if (left.isNotEmpty()) deleteSelectedFiles(left) else withContext(Dispatchers.Main) { reloadFiles() }
        }
    }

    private fun reportAfterConsent(
        operation: FileOperationType,
        gone: List<String>,
        left: List<String>,
        inSystemTrash: Boolean,
    ) {
        if (gone.isNotEmpty()) removeFiles(gone)
        reloadFiles()
        stateFlow.value.resource?.id?.let { resourceId ->
            scope.launch(ioDispatcher) { refreshResourceCounts(resourceId) }
        }
        if (gone.isNotEmpty()) {
            val message = if (inSystemTrash) {
                context.getString(R.string.delete_moved_to_system_trash)
            } else {
                TransferDoneMessage.format(context, operation, gone.size)
            }
            sendEvent(BrowseEvent.ShowMessage(message))
        }
        when {
            left.isEmpty() -> Unit
            operation == FileOperationType.DELETE -> deleteSelectedFiles(left.toSet())
            else -> sendEvent(
                BrowseEvent.ShowMessage(context.getString(R.string.warning_files_may_remain_in_source, left.size)),
            )
        }
    }

    /**
     * Alias: triggers [scanBySize] (Phase 1 of delete-by-size flow).
     */
    fun deleteBySize(minSizeMb: Float?, maxSizeMb: Float?) = scanBySize(minSizeMb, maxSizeMb)

    /**
     * Phase 1: scan resource for files matching size criteria and show preview dialog.
     */
    fun scanBySize(minSizeMb: Float?, maxSizeMb: Float?) {
        val resource = stateFlow.value.resource ?: return
        scope.launch(ioDispatcher) {
            Timber.d("BrowseDeleteManager.scanBySize: minSizeMb=$minSizeMb, maxSizeMb=$maxSizeMb")
            setLoading(true)
            val scanResult = try {
                deleteByFileSizeUseCase.scan(resource, maxSizeMb = maxSizeMb, minSizeMb = minSizeMb)
            } finally {
                setLoading(false)
            }
            withContext(Dispatchers.Main) {
                if (scanResult.files.isEmpty()) {
                    sendEvent(BrowseEvent.ShowMessage(context.getString(R.string.delete_by_size_no_matches)))
                } else {
                    sendEvent(
                        BrowseEvent.ShowDeleteBySizePreview(
                            count = scanResult.files.size,
                            totalBytes = scanResult.totalBytes,
                            matchedFiles = scanResult.files
                        )
                    )
                }
            }
        }
    }

    /**
     * Phase 2: execute confirmed deletion of [files] returned by [scanBySize].
     */
    fun executeBySizeDeleteConfirmed(files: List<com.sza.fastmediasorter.domain.model.MediaFile>) {
        if (files.isEmpty()) return
        scope.launch(ioDispatcher) {
            Timber.d("BrowseDeleteManager.executeBySizeDeleteConfirmed: deleting ${files.size} files")
            when (val result = deleteByFileSizeUseCase.execute(files)) {
                is FileOperationResult.Success -> {
                    withContext(Dispatchers.Main) {
                        clearUndoOperation()
                        sendBySizeDone(result.processedCount, result.systemTrashPaths.isNotEmpty())
                        loadResource()
                    }
                }
                is FileOperationResult.PartialSuccess -> {
                    withContext(Dispatchers.Main) {
                        if (result.processedCount > 0) clearUndoOperation()
                        sendEvent(
                            BrowseEvent.ShowError(
                                context.getString(R.string.error_partial_success),
                                context.resources.getQuantityString(
                                    R.plurals.deleted_n_of_m_files_plural,
                                    result.processedCount + result.failedCount,
                                    result.processedCount,
                                    result.processedCount + result.failedCount
                                )
                            )
                        )
                        loadResource()
                    }
                }
                is FileOperationResult.Failure -> {
                    Timber.e("BrowseDeleteManager.executeBySizeDeleteConfirmed: failure - ${result.error}")
                    withContext(Dispatchers.Main) {
                        sendEvent(
                            BrowseEvent.ShowError(
                                context.getString(R.string.error_deletion_failed),
                                formatFailureDetails(result)
                            )
                        )
                    }
                }
                is FileOperationResult.PermissionRequired -> {
                    withContext(Dispatchers.Main) {
                        // Android 11+ removes the files it asked about; the rest still has to be deleted.
                        pendingReplay = { replayBySize(files, result.toSystemTrash) }
                        sendEvent(BrowseEvent.PermissionRequired(result.pendingIntent))
                    }
                }
                is FileOperationResult.AuthenticationRequired -> {
                    withContext(Dispatchers.Main) {
                        sendEvent(BrowseEvent.CloudAuthRequired(result.provider, result.message))
                    }
                }
            }
        }
    }

    private fun sendBySizeDone(count: Int, inSystemTrash: Boolean) {
        val message = if (inSystemTrash) {
            context.getString(R.string.delete_moved_to_system_trash)
        } else {
            TransferDoneMessage.format(context, FileOperationType.DELETE, count)
        }
        sendEvent(BrowseEvent.ShowMessage(message))
    }

    private fun replayBySize(files: List<com.sza.fastmediasorter.domain.model.MediaFile>, inSystemTrash: Boolean) {
        scope.launch(ioDispatcher) {
            val left = files.filterNot { isRemovedLocalFile(it.path) }
            if (left.isNotEmpty()) {
                executeBySizeDeleteConfirmed(left)
            } else {
                withContext(Dispatchers.Main) {
                    clearUndoOperation()
                    sendBySizeDone(files.size, inSystemTrash)
                    loadResource()
                }
            }
        }
    }
}
