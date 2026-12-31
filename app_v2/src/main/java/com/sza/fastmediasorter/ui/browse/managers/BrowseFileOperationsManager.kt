package com.sza.fastmediasorter.ui.browse.managers

import android.app.Dialog
import android.content.Context
import android.widget.Toast
import androidx.lifecycle.LifecycleOwner
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.data.transfer.CloudFileHandle
import com.sza.fastmediasorter.domain.cloud.operationPath
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.FileOperationType
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.UndoOperation
import com.sza.fastmediasorter.domain.transfer.WatchFilePath
import com.sza.fastmediasorter.domain.usecase.FileOperation
import com.sza.fastmediasorter.domain.usecase.FileOperationResult
import com.sza.fastmediasorter.domain.usecase.FileOperationUseCase
import com.sza.fastmediasorter.domain.usecase.GetDestinationsUseCase
import com.sza.fastmediasorter.domain.usecase.hostKeyMismatch
import com.sza.fastmediasorter.domain.usecase.isPinRefused
import com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferCoordinator
import com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferProgressSnapshot
import com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferRequest
import com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferSource
import com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferTerminalEvent
import com.sza.fastmediasorter.ui.browse.transfer.TransferDoneMessage
import com.sza.fastmediasorter.ui.browse.transfer.TransferSkipSummary
import com.sza.fastmediasorter.ui.browse.transfer.transferOverallPercent
import com.sza.fastmediasorter.ui.browse.undo.UndoOfferPolicy
import com.sza.fastmediasorter.ui.common.executeAskingForAccess
import com.sza.fastmediasorter.ui.dialog.FileOperationDestinationDialog
import com.sza.fastmediasorter.ui.dialog.FileOperationProgressDialog
import com.sza.fastmediasorter.util.directoryLandingPath
import com.sza.fastmediasorter.utils.SafHelper
import com.sza.fastmediasorter.utils.collectOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

private val PATH_OPERATION_URI_SCHEMES = setOf("smb", "sftp", "ftp", "cloud", "content")

/** Pending move operation for retry after permission grant. Includes pre-selected destination. */
data class PendingMoveOperation(
    val selectedPaths: List<String>,
    val mediaFiles: List<MediaFile>,
    val sourceResource: MediaResource,
    val destinationResource: MediaResource,
    val settings: AppSettings
)

/** Manages copy/move/delete/share operations in BrowseActivity. */
class BrowseFileOperationsManager(
    private val context: Context,
    private val coroutineScope: CoroutineScope,
    private val lifecycleOwner: LifecycleOwner,
    private val fileOperationUseCase: FileOperationUseCase,
    private val getDestinationsUseCase: GetDestinationsUseCase,
    private val browseTransferCoordinator: BrowseFileTransferCoordinator,
    private val sendToMenuManager: com.sza.fastmediasorter.ui.share.SendToMenuManager,
    private val callbacks: FileOperationCallbacks,
    private val dirOperationHandler: com.sza.fastmediasorter.data.transfer.UnifiedFileOperationHandler? = null
) {
    private val shareOperationsHelper = BrowseShareOperationsHelper(
        context = context,
        coroutineScope = coroutineScope,
        fileOperationUseCase = fileOperationUseCase,
        sendToMenuManager = sendToMenuManager,
        callbacks = callbacks,
        showFailureError = ::showFailureError,
        showUnexpectedError = ::showUnexpectedError
    )

    private var pendingMoveOperation: PendingMoveOperation? = null
    private var activeTransferDialog: FileOperationProgressDialog? = null
    private var destinationDialog: Dialog? = null
    private var modalDetachedByUser: Boolean = false
    private var lastAutoAttachPath: String? = null

    // S1227: the running transfer's type and latest snapshot, mirrored here so re-opening the modal
    // and rendering the strip never re-read the request store from the main thread (see S1230).
    private var activeOperationType: FileOperationType? = null
    private var activeDestinationName: String? = null
    private var lastProgressSnapshot: BrowseFileTransferProgressSnapshot? = null
    private var lastIndicatorLabel: String? = null

    interface FileOperationCallbacks {
        fun onOperationCompleted()
        fun saveUndoOperation(undoOp: UndoOperation)
        fun clearUndoOperation() {}
        fun clearSelection()
        fun getCacheDir(): File?
        fun getExternalCacheDir(): File?
        fun onAuthRequest(provider: String)
        fun onPermissionRequired(
            pendingIntent: android.app.PendingIntent,
            operationType: FileOperationType,
            grantOnly: Boolean,
            copies: List<String>,
        )
        fun onShowMessage(message: String)
        fun onShowError(message: String, details: String? = null)

        /** A readable [message]; [technicalDetails] stays behind the dialog's details toggle. */
        fun onShowReadableError(title: String, message: String, technicalDetails: String)

        /**
         * S4037: a transfer failed on a typed SFTP host-key mismatch. Returns true when the host took over
         * with the re-pin confirmation (it then calls [onDeclined] if the user cancels, so the static
         * message still shows); false leaves the static message to the caller.
         */
        fun onHostKeyMismatch(expected: String, actual: String, onDeclined: () -> Unit): Boolean = false

        /** Prompts for a renewed resource PIN after a transfer stopped on PIN refusal. */
        fun onResourcePinRefused(resourceId: Long?, onAccepted: () -> Unit, onDeclined: () -> Unit): Boolean = false

        fun getCurrentResource(): MediaResource?
        fun getCurrentBrowsePath(): String?
        fun navigateToFolder(path: String)

        /** Called after a successful Move or Copy operation. [count] = number of processed files. */
        fun onSortOperationSuccess(count: Int) {}

        /**
         * S1227: shows or updates the non-modal strip for a transfer whose progress dialog the owner
         * sent to the background; [label] null hides it. Emitted only while the modal is detached -
         * with the modal on screen the strip would duplicate it.
         */
        fun onBackgroundTransferProgress(label: String?) {}

        /** The copy or move destination dialog is on screen, so the host can bring it back after recreation. */
        fun onDestinationDialogShown(dialog: Dialog, operationType: FileOperationType, paths: List<String>) {}

        /** Called when user clicks "Select folder" in the destination dialog. */
        fun onFolderPickerRequested(
            operationType: FileOperationType,
            sourceFiles: List<File>,
            sourceCredentialsId: String?,
            resourceType: com.sza.fastmediasorter.domain.model.ResourceType,
            resource: MediaResource,
            dirItems: List<MediaFile> = emptyList()
        )
    }

    init {
        observeBackgroundTransfers()
    }

    // Use formatArgs (the per-file reason text) directly as dialog details; fall back to errorRes-formatted
    // string only when no formatArgs are available. This avoids the redundant localized wrapper prefix.
    private fun showFailureError(messageRes: Int, result: FileOperationResult.Failure) {
        if (result.isPinRefused() && callbacks.offerPinRenewal(null) { showStaticFailureError(messageRes, result) }) {
            return
        }
        if (offerHostKeyRepin(result.hostKeyMismatch()) { showStaticFailureError(messageRes, result) }) return
        showStaticFailureError(messageRes, result)
    }

    // S4037: the typed pair travels as data on terminal events and as the first throwable on direct results.
    private fun offerHostKeyRepin(expected: String?, actual: String?, onDeclined: () -> Unit): Boolean =
        expected != null && actual != null && callbacks.onHostKeyMismatch(expected, actual, onDeclined)

    private fun offerHostKeyRepin(pair: Pair<String, String>?, onDeclined: () -> Unit): Boolean =
        pair != null && offerHostKeyRepin(pair.first, pair.second, onDeclined)

    private fun showStaticFailureError(messageRes: Int, result: FileOperationResult.Failure) {
        val details = result.formatArgs
            .firstOrNull()
            ?.toString()
            ?.takeIf { it.isNotBlank() }
            ?: result.errorRes?.let { context.getString(it, *result.formatArgs.toTypedArray()) }
        callbacks.onShowError(context.getString(messageRes), details)
    }

    private fun showPartialFirstError(result: FileOperationResult.PartialSuccess) {
        val firstError = result.errors.first()
        if (result.isPinRefused() && callbacks.offerPinRenewal(null) { callbacks.onShowError(firstError) }) return
        if (offerHostKeyRepin(result.hostKeyMismatch()) { callbacks.onShowError(firstError) }) return
        callbacks.onShowError(firstError)
    }

    private fun showUnexpectedError(messageRes: Int) {
        callbacks.onShowError(
            context.getString(messageRes),
            context.getString(R.string.error_reason_unknown)
        )
    }

    private fun destinationLabel(destinationPath: String): String {
        if (destinationPath.startsWith("content:/")) {
            val normalized = SafHelper.normalizeContentUri(destinationPath)
            val treeName = SafHelper.getTreeRoot(context, normalized)?.name
            if (!treeName.isNullOrBlank()) {
                return treeName
            }
            val resolved = runCatching {
                com.sza.fastmediasorter.core.util.UriPathResolver.getPath(context, android.net.Uri.parse(normalized))
            }.getOrNull()
            return resolved?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: normalized
        }
        return destinationPath.substringAfterLast('/').ifBlank { destinationPath }
    }

    private fun observeBackgroundTransfers() {
        lifecycleOwner.collectOnLifecycle(browseTransferCoordinator.terminalEvents) { event ->
            if (!browseTransferCoordinator.isTerminalHandled(event.workId)) {
                handleTerminalEvent(event, clearStoredMirror = true)
            }
        }

        lifecycleOwner.collectOnLifecycle(browseTransferCoordinator.activeTransferFlow()) { state ->
            if (state.isActive) {
                state.request?.let {
                    maybeReattachToBrowseFolder(it)
                    activeOperationType = it.operationType
                    activeDestinationName = it.destinationName
                }
                if (activeTransferDialog == null && !modalDetachedByUser) {
                    state.request?.let {
                        showTransferDialog(it.operationType, it.destinationName, showImmediately = true)
                    }
                }
                state.progress?.let {
                    lastProgressSnapshot = it
                    activeTransferDialog?.updateSnapshot(it)
                }
                publishDetachedIndicator()
                return@collectOnLifecycle
            }

            if (state.isTerminal && state.workId != null && !browseTransferCoordinator.isTerminalHandled(state.workId)) {
                val stored = browseTransferCoordinator.consumeStoredTerminalEvent()
                val terminalEvent = stored ?: state.terminalFallback
                // The consume suspends on IO, and the terminalEvents collector may handle the same
                // work id in that window.
                if (terminalEvent != null && !browseTransferCoordinator.isTerminalHandled(state.workId)) {
                    handleTerminalEvent(terminalEvent, clearStoredMirror = false)
                }
            }

            if (!state.isActive) {
                dismissTransferDialog()
            }
        }
    }

    private fun maybeReattachToBrowseFolder(request: BrowseFileTransferRequest) {
        val currentResource = callbacks.getCurrentResource() ?: return
        val targetPath = request.currentBrowsePath ?: return
        if (currentResource.id != request.sourceResourceId) return
        val currentBrowsePath = callbacks.getCurrentBrowsePath()
        if (currentBrowsePath?.trimEnd('/') == targetPath.trimEnd('/')) return
        if (currentBrowsePath == null && targetPath.trimEnd('/') == currentResource.path.trimEnd('/')) return
        if (lastAutoAttachPath == targetPath) return
        lastAutoAttachPath = targetPath
        callbacks.navigateToFolder(targetPath)
    }

    private fun showTransferDialog(
        operationType: FileOperationType,
        destinationName: String? = null,
        showImmediately: Boolean,
    ) {
        if (activeTransferDialog != null) return
        modalDetachedByUser = false
        val dest = destinationName?.takeIf { it.isNotBlank() }
        val title = when {
            dest != null && operationType == FileOperationType.COPY ->
                context.getString(R.string.msg_copy_started, dest)
            dest != null && operationType == FileOperationType.MOVE ->
                context.getString(R.string.msg_move_started, dest)
            else -> context.getString(progressTitleRes(operationType))
        }
        activeTransferDialog = FileOperationProgressDialog.show(
            context = context,
            operationType = title,
            onCancel = {
                coroutineScope.launch { browseTransferCoordinator.cancelActiveTransfer() }
            },
            onBackground = {
                modalDetachedByUser = true
                // The dialog dismisses itself on this click; dropping our reference is what lets
                // reattachTransferDialog() past showTransferDialog's already-showing guard.
                activeTransferDialog = null
                callbacks.onShowMessage(context.getString(R.string.browse_transfer_sent_to_background))
                publishDetachedIndicator()
            },
            showImmediately = showImmediately,
        )
    }

    /**
     * S1227: brings back the modal the owner sent to the background, for the transfer running now.
     * [showTransferDialog] clears [modalDetachedByUser], so the choice does not leak into the next
     * operation.
     */
    fun reattachTransferDialog() {
        val operationType = activeOperationType
        if (operationType == null) return
        hideTransferIndicator()
        showTransferDialog(operationType, activeDestinationName, showImmediately = true)
        lastProgressSnapshot?.let { activeTransferDialog?.updateSnapshot(it) }
    }

    /**
     * S1227: while the modal is detached the strip is the only in-app place the transfer is visible,
     * so it carries operation, percent and current file. Re-emitting only on a changed label keeps
     * byte-level progress ticks from re-laying out the strip on every emission.
     */
    private fun publishDetachedIndicator() {
        // A detached modal with no live operation type means the transfer is already gone, so both
        // conditions collapse into the same "nothing to show" branch.
        val operationType = activeOperationType
        if (!modalDetachedByUser || operationType == null) {
            hideTransferIndicator()
            return
        }
        val snapshot = lastProgressSnapshot
        val percent = snapshot?.let {
            transferOverallPercent(
                completedOperationBytes = it.completedOperationBytes,
                totalOperationBytes = it.totalOperationBytes,
                currentIndex = it.currentIndex,
                totalFiles = it.totalFiles,
            )
        } ?: 0
        val label = context.getString(
            R.string.browse_transfer_indicator,
            context.getString(progressTitleRes(operationType)),
            percent,
            snapshot?.currentFile?.substringAfterLast('/').orEmpty(),
        )
        if (label != lastIndicatorLabel) {
            lastIndicatorLabel = label
            callbacks.onBackgroundTransferProgress(label)
        }
    }

    private fun hideTransferIndicator() {
        if (lastIndicatorLabel == null) return
        lastIndicatorLabel = null
        callbacks.onBackgroundTransferProgress(null)
    }

    private fun dismissTransferDialog() {
        // Runs on every non-active emission, so it is also where the strip and the mirrored transfer
        // state are released - both must clear even when no dialog is currently held.
        activeOperationType = null
        activeDestinationName = null
        lastProgressSnapshot = null
        hideTransferIndicator()
        val dialog = activeTransferDialog ?: return
        activeTransferDialog = null
        runCatching { dialog.dismiss() }
    }

    internal fun handleTerminalEvent(
        event: BrowseFileTransferTerminalEvent,
        clearStoredMirror: Boolean,
    ) {
        dismissTransferDialog()
        lastAutoAttachPath = null
        modalDetachedByUser = false
        if (clearStoredMirror) {
            // Launched rather than awaited so markTerminalHandled below stays synchronous and the
            // activeTransferFlow collector cannot handle this event a second time.
            coroutineScope.launch { browseTransferCoordinator.clearStoredTerminalEvent() }
        }
        browseTransferCoordinator.markTerminalHandled(event.workId)
        browseTransferCoordinator.clearTerminalReplay()

        when (event) {
            is BrowseFileTransferTerminalEvent.Success -> {
                if (event.undoOperation != null) {
                    callbacks.saveUndoOperation(event.undoOperation)
                } else {
                    callbacks.clearUndoOperation()
                }
                callbacks.clearSelection()
                callbacks.onOperationCompleted()
                callbacks.onSortOperationSuccess(event.processedCount)
                showTerminalDoneMessage(
                    event.operationType,
                    event.processedCount,
                    event.skippedCount,
                    event.skippedNames,
                    undoOffered(event.undoOperation),
                    event.destinationName,
                )
                event.trashFallbackNotice(context)?.let(callbacks::onShowMessage)
                TransferSkipSummary.dateNotice(context, event)?.let { TransferSkipSummary.showDateNotice(context, it) }
            }
            is BrowseFileTransferTerminalEvent.PartialSuccess -> callbacks.handleTerminalPartial(
                context = context,
                event = event,
                showDone = {
                    showTerminalDoneMessage(
                        event.operationType,
                        event.processedCount,
                        event.skippedCount,
                        event.skippedNames,
                        undoOffered(event.undoOperation),
                        event.destinationName,
                    )
                    TransferSkipSummary.dateNotice(context, event)?.let {
                        TransferSkipSummary.showDateNotice(context, it)
                    }
                },
            )
            is BrowseFileTransferTerminalEvent.Failure -> callbacks.handleTerminalFailure(
                context = context,
                event = event,
                fallbackMessage = context.getString(failureMessageRes(event.operationType)),
            )
            is BrowseFileTransferTerminalEvent.AuthenticationRequired -> {
                callbacks.onAuthRequest(event.provider)
            }
            is BrowseFileTransferTerminalEvent.PermissionRequired -> {
                val pendingIntent = event.pendingIntent
                if (pendingIntent != null) {
                    callbacks.onPermissionRequired(
                        pendingIntent,
                        event.operationType,
                        event.grantOnly,
                        event.pendingCopies,
                    )
                } else {
                    callbacks.onShowError(context.getString(R.string.permission_error_retry))
                }
            }
            is BrowseFileTransferTerminalEvent.Cancelled -> {
                // S1325: a cancelled tree leaves whatever was already written at the destination, so
                // the message says so - "cancelled" alone reads as "nothing happened".
                callbacks.clearUndoOperation()
                callbacks.onShowMessage(
                    context.getString(cancelledMessageRes(event.operationType)) + " " +
                        context.getString(R.string.browse_transfer_folder_partial_state)
                )
            }
        }
    }

    // The host's onShowMessage is a short toast, too brief to read a list of skipped names.
    private fun showTerminalDoneMessage(
        operationType: FileOperationType,
        processedCount: Int,
        skippedCount: Int,
        skippedNames: List<String>,
        undoOffered: Boolean,
        destinationName: String? = null,
    ) {
        if (skippedCount > 0 && processedCount == 0) {
            val skipOnly = TransferSkipSummary.format(context, skippedCount, skippedNames)
            if (skipOnly != null) {
                Toast.makeText(context, skipOnly, Toast.LENGTH_LONG).show()
            }
            return
        }
        val base = TransferDoneMessage.format(context, operationType, processedCount, destinationName)
        if (skippedCount > 0) {
            val text = TransferSkipSummary.append(context, base, skippedCount, skippedNames)
            Toast.makeText(context, text, Toast.LENGTH_LONG).show()
        } else if (!undoOffered) {
            callbacks.onShowMessage(base)
        }
    }

    // A system toast always draws above the Undo snackbar, which already states the same count and
    // destination; only a record the undo manager will actually offer makes the toast redundant.
    private fun undoOffered(undoOperation: UndoOperation?): Boolean =
        undoOperation != null && UndoOfferPolicy.isOffered(undoOperation)

    private fun showDoneToast(base: String, result: FileOperationResult, undoOffered: Boolean = false) {
        TransferSkipSummary.dateNotice(context, result)?.let { TransferSkipSummary.showDateNotice(context, it) }
        if (undoOffered && TransferSkipSummary.skippedCount(result) == 0) return
        Toast.makeText(
            context,
            TransferSkipSummary.append(context, base, result),
            TransferSkipSummary.toastLength(result)
        ).show()
    }

    private fun progressTitleRes(operationType: FileOperationType): Int = when (operationType) {
        FileOperationType.MOVE -> R.string.moving_files
        FileOperationType.DELETE -> R.string.deleting_files
        else -> R.string.copying_files
    }

    private fun failureMessageRes(operationType: FileOperationType): Int = when (operationType) {
        FileOperationType.MOVE -> R.string.move_failed
        FileOperationType.DELETE -> R.string.delete_failed
        else -> R.string.copy_failed
    }

    private fun cancelledMessageRes(operationType: FileOperationType): Int = when (operationType) {
        FileOperationType.MOVE -> R.string.toast_move_cancelled
        FileOperationType.DELETE -> R.string.toast_delete_cancelled
        else -> R.string.toast_copy_cancelled
    }

    fun hasPendingMoveOperation(): Boolean = pendingMoveOperation != null

    fun retryPendingMoveOperation() {
        val pending = pendingMoveOperation ?: return
        pendingMoveOperation = null
        executeMoveDirectly(pending)
    }

    private fun executeMoveDirectly(pending: PendingMoveOperation) {
        val mediaFilesMap = pending.mediaFiles.associateBy { it.path }
        val selectedSet = pending.selectedPaths.toSet()
        val (dirItems, fileItems) = pending.mediaFiles.filter { it.path in selectedSet }.partition { it.isDirectory }
        val unresolvedPaths = selectedSet - pending.mediaFiles.map { it.path }.toSet()
        val fileOnlyPaths = fileItems.map { it.path } + unresolvedPaths
        val selectedFiles = fileOnlyPaths.map { path ->
            val size = mediaFilesMap[path]?.size ?: 0L
            if (path.startsWith("smb://") || path.startsWith("sftp://") ||
                path.startsWith("ftp://") || path.startsWith("cloud://")
            ) {
                object : File(path) {
                    override fun getAbsolutePath(): String = path
                    override fun getPath(): String = path
                    override fun length(): Long = size
                }
            } else {
                File(path)
            }
        }

        Toast.makeText(
            context,
            context.getString(R.string.msg_move_started, pending.destinationResource.name),
            Toast.LENGTH_SHORT
        ).show()

        coroutineScope.launch {
            try {
                if (selectedFiles.isNotEmpty()) {
                    val operation = FileOperation.Move(
                        sources = selectedFiles,
                        destination = File(pending.destinationResource.operationPath()),
                        overwrite = pending.settings.overwriteOnMove,
                        sourceCredentialsId = pending.sourceResource.credentialsId
                    )
                    when (val result = fileOperationUseCase.executeAskingForAccess(context, operation)) {
                        is FileOperationResult.Success -> {
                            showDoneToast(
                                TransferDoneMessage.format(context, FileOperationType.MOVE, result.processedCount),
                                result
                            )
                            callbacks.onSortOperationSuccess(result.processedCount)
                        }
                        is FileOperationResult.PartialSuccess -> {
                            showDoneToast(
                                TransferDoneMessage.format(context, FileOperationType.MOVE, result.processedCount),
                                result
                            )
                            // Surface the first error so access-denied / partial failures are not silently hidden
                            if (result.errors.isNotEmpty()) showPartialFirstError(result)
                        }
                        is FileOperationResult.Failure -> showFailureError(R.string.move_failed, result)
                        is FileOperationResult.PermissionRequired -> Toast.makeText(
                            context,
                            R.string.permission_error_retry,
                            Toast.LENGTH_LONG
                        ).show()
                        is FileOperationResult.AuthenticationRequired -> callbacks.onAuthRequest(result.provider)
                    }
                }
                if (dirItems.isNotEmpty() && dirOperationHandler != null) {
                    val destPath = pending.destinationResource.operationPath()
                    for (dir in dirItems) {
                        dirOperationHandler.executeMoveDirectory(dir.path, destPath)
                    }
                }
                callbacks.clearSelection()
                callbacks.onOperationCompleted()
            } catch (e: CancellationException) {
                Timber.w("executeMoveDirectly: cancelled")
            } catch (e: Exception) {
                Timber.e(e, "executeMoveDirectly: Exception during move")
                showUnexpectedError(R.string.move_failed)
            }
        }
    }

    /**
     * Clear any pending move operation (e.g., when permission is denied).
     */
    fun clearPendingMoveOperation() {
        pendingMoveOperation = null
    }

    /**
     * Execute a copy or move operation to a custom folder path selected via folder picker.
     * Called from BrowseActivity after the system/network/cloud picker returns a result.
     *
     * @param operationType COPY or MOVE
     * @param sourceFiles   The list of source files to operate on
     * @param destinationPath The absolute path (local) or protocol-prefixed path for the destination
     * @param sourceCredentialsId Credentials ID for the source resource (may be null for local)
     * @param overwriteFiles Whether to overwrite existing files at destination
     * @param transferScope Keeps the file operation in the same batch as the folder operations
     * @param onFilesChanged Reports a committed file result, including partial success
     */
    fun executeOperationToPath(
        operationType: FileOperationType,
        sourceFiles: List<File>,
        destinationPath: String,
        sourceCredentialsId: String?,
        overwriteFiles: Boolean,
        transferScope: CoroutineScope,
        onFilesChanged: () -> Unit,
    ) {
        Timber.i("executeOperationToPath: $operationType → $destinationPath (${sourceFiles.size} files)")

        transferScope.launch {
            try {
                // The caller is an ActivityResult callback on Main; stat() per source is disk I/O.
                val totalSize = withContext(Dispatchers.IO) {
                    sourceFiles.sumOf { runCatching { it.length() }.getOrDefault(0L) }
                }
                if (totalSize > 1024 * 1024) {
                    val msgRes = when (operationType) {
                        FileOperationType.COPY -> R.string.msg_copy_started
                        FileOperationType.MOVE -> R.string.msg_move_started
                        else -> R.string.msg_copy_started
                    }
                    val folderName = destinationLabel(destinationPath)
                    Toast.makeText(context, context.getString(msgRes, folderName), Toast.LENGTH_LONG).show()
                }

                val destinationScheme = destinationPath.substringBefore("://", missingDelimiterValue = "")
                val destinationFolder = if (destinationScheme in PATH_OPERATION_URI_SCHEMES) {
                    object : File(destinationPath) {
                        override fun getAbsolutePath(): String = destinationPath
                        override fun getPath(): String = destinationPath
                    }
                } else {
                    File(destinationPath)
                }

                val operation = when (operationType) {
                    FileOperationType.COPY -> FileOperation.Copy(
                        sources = sourceFiles,
                        destination = destinationFolder,
                        overwrite = overwriteFiles,
                        sourceCredentialsId = sourceCredentialsId
                    )
                    FileOperationType.MOVE -> FileOperation.Move(
                        sources = sourceFiles,
                        destination = destinationFolder,
                        overwrite = overwriteFiles,
                        sourceCredentialsId = sourceCredentialsId
                    )
                    else -> throw IllegalArgumentException("Unsupported operation: $operationType")
                }

                val result = withContext(Dispatchers.IO) {
                    fileOperationUseCase.execute(operation).also { outcome ->
                        val processedCount = when (outcome) {
                            is FileOperationResult.Success -> outcome.processedCount
                            is FileOperationResult.PartialSuccess -> outcome.processedCount
                            else -> 0
                        }
                        if (processedCount > 0) onFilesChanged()
                    }
                }

                handlePathOperationResult(operationType, sourceFiles, destinationPath, result)
            } catch (e: CancellationException) {
                Timber.w("executeOperationToPath: cancelled")
                throw e
            } catch (e: Exception) {
                Timber.e(e, "executeOperationToPath: exception")
                showUnexpectedError(R.string.error_operation_failed)
            }
        }
    }

    internal fun handlePathOperationResult(
        operationType: FileOperationType,
        sourceFiles: List<File>,
        destinationPath: String,
        result: FileOperationResult,
    ) {
        when (result) {
            is FileOperationResult.Success -> {
                Timber.i("executeOperationToPath: SUCCESS - ${result.processedCount} files")
                val undoOp = UndoOperation(
                    type = operationType,
                    sourceFiles = sourceFiles.map { it.absolutePath },
                    destinationFolder = destinationPath,
                    copiedFiles = result.copiedFilePaths,
                    oldNames = null,
                    timestamp = System.currentTimeMillis()
                )
                callbacks.saveUndoOperation(undoOp)
                showDoneToast(
                    TransferDoneMessage.format(context, operationType, result.processedCount),
                    result,
                    undoOffered(undoOp)
                )
                callbacks.clearSelection()
                callbacks.onOperationCompleted()
                callbacks.onSortOperationSuccess(result.processedCount)
            }
            is FileOperationResult.PartialSuccess -> {
                Timber.w("executeOperationToPath: PARTIAL - ${result.processedCount}/${result.failedCount}")
                if (result.processedCount > 0) callbacks.clearUndoOperation()
                showDoneToast(
                    TransferDoneMessage.format(context, operationType, result.processedCount),
                    result
                )
                callbacks.clearSelection()
                callbacks.onOperationCompleted()
                // Surface SFTP partial failure details (access-denied, copied-source-remains, etc.)
                if (result.errors.isNotEmpty()) showPartialFirstError(result)
            }
            is FileOperationResult.Failure -> {
                Timber.e("executeOperationToPath: FAILURE - ${result.error}")
                val messageRes = when (operationType) {
                    FileOperationType.COPY -> R.string.copy_failed
                    FileOperationType.MOVE -> R.string.move_failed
                    else -> R.string.error_operation_failed
                }
                showFailureError(messageRes, result)
            }
            is FileOperationResult.AuthenticationRequired -> {
                Timber.w("executeOperationToPath: Auth required for ${result.provider}")
                callbacks.onAuthRequest(result.provider)
            }
            is FileOperationResult.PermissionRequired -> {
                Timber.w("executeOperationToPath: Permission required")
                callbacks.onPermissionRequired(result.pendingIntent, operationType, result.grantOnly, result.copies)
            }
        }
    }

    private fun buildTransferSources(
        selectedPaths: List<String>,
        mediaFiles: List<MediaFile>,
    ): List<BrowseFileTransferSource> {
        val mediaFilesMap = mediaFiles.associateBy { it.path }
        return selectedPaths.map { path ->
            val mediaFile = mediaFilesMap[path]
            BrowseFileTransferSource(
                path = path,
                displayName = mediaFile?.name ?: path.substringAfterLast('/'),
                size = mediaFile?.size ?: 0L,
                isDirectory = mediaFile?.isDirectory == true,
            )
        }
    }

    private fun buildTransferRequest(
        operationType: FileOperationType,
        selectedPaths: List<String>,
        mediaFiles: List<MediaFile>,
        resource: MediaResource,
        destination: MediaResource,
        overwriteFiles: Boolean,
    ): BrowseFileTransferRequest {
        val currentBrowsePath = callbacks.getCurrentBrowsePath()
        return BrowseFileTransferRequest(
            operationType = operationType,
            sourceResourceId = resource.id,
            sourceResourceName = resource.name,
            sourceCredentialsId = resource.credentialsId,
            currentBrowsePath = currentBrowsePath,
            destinationPath = destination.operationPath(),
            destinationName = destination.name,
            destinationResourceId = destination.id,
            overwriteFiles = overwriteFiles,
            sources = buildTransferSources(selectedPaths, mediaFiles),
        )
    }

    private fun reattachExistingTransfer() {
        modalDetachedByUser = false
        coroutineScope.launch {
            val request = browseTransferCoordinator.readActiveRequest() ?: return@launch
            showTransferDialog(request.operationType, request.destinationName, showImmediately = true)
        }
    }

    fun requestTransferDialogReattach() {
        reattachExistingTransfer()
    }

    /**
     * S1326: register an undo record for folders transferred through the picked-destination path,
     * which runs outside the worker and so produced no record of its own.
     *
     * [sourcePaths] must contain only folders that fully succeeded; the landing paths are derived with
     * [directoryLandingPath], the same rule the transfer itself used.
     */
    fun saveDirectoryUndoRecord(
        operationType: FileOperationType,
        sourcePaths: List<String>,
        destinationParent: String,
    ) {
        if (sourcePaths.isEmpty()) {
            callbacks.clearUndoOperation()
            return
        }
        callbacks.saveUndoOperation(
            UndoOperation(
                type = operationType,
                sourceFiles = emptyList(),
                destinationFolder = destinationParent,
                copiedFiles = null,
                sourceDirectories = sourcePaths,
                copiedDirectories = sourcePaths.map { directoryLandingPath(it, destinationParent) },
            ),
        )
    }

    /**
     * S1326: carry [treePaths] back into [destinationParent] as a normal foreground transfer.
     *
     * Built directly rather than through [buildTransferRequest], which expects the `MediaFile` objects a
     * moved tree no longer has. Returns the enqueue verdict instead of routing through
     * [startBackgroundTransfer], which is fire-and-forget: the caller keeps the undo record when the
     * worker refuses, so the user can press undo again once the running transfer finishes.
     *
     * No `refuseUnsafeDirectoryOperation` pre-check is needed. The tree sits under the forward
     * destination and travels to its original parent, so SAME_LOCATION cannot fire, and
     * DESTINATION_INSIDE_SOURCE could only fire for a nesting the forward operation already refused.
     */
    suspend fun enqueueDirectoryUndoTransfer(treePaths: List<String>, destinationParent: String): Boolean {
        val resource = callbacks.getCurrentResource()
        if (treePaths.isEmpty() || resource == null) return false
        val request = BrowseFileTransferRequest(
            operationType = FileOperationType.MOVE,
            sourceResourceId = resource.id,
            sourceResourceName = resource.name,
            sourceCredentialsId = resource.credentialsId,
            currentBrowsePath = destinationParent,
            destinationPath = destinationParent,
            destinationName = destinationParent.trimEnd('/').substringAfterLast('/'),
            overwriteFiles = false,
            sources = treePaths.map { path ->
                BrowseFileTransferSource(
                    path = path,
                    displayName = path.trimEnd('/').substringAfterLast('/'),
                    size = 0L,
                    isDirectory = true,
                )
            },
            isUndo = true,
        )
        return when (browseTransferCoordinator.enqueueIfIdle(request)) {
            is BrowseFileTransferCoordinator.EnqueueResult.ActiveAlreadyRunning -> false
            is BrowseFileTransferCoordinator.EnqueueResult.Enqueued -> true
        }
    }

    private fun startBackgroundTransfer(request: BrowseFileTransferRequest) {
        coroutineScope.launch {
            when (val result = browseTransferCoordinator.enqueueIfIdle(request)) {
                is BrowseFileTransferCoordinator.EnqueueResult.ActiveAlreadyRunning -> {
                    callbacks.onShowMessage(context.getString(R.string.browse_transfer_already_running))
                    reattachExistingTransfer()
                }
                is BrowseFileTransferCoordinator.EnqueueResult.Enqueued -> {
                    Timber.i("BrowseFileOperationsManager: background transfer enqueued workId=%s", result.workId)
                }
            }
        }
    }

    fun showCopyDialog(
        selectedPaths: List<String>,
        mediaFiles: List<MediaFile>,
        resource: MediaResource,
        settings: AppSettings
    ) {
        Timber.d("showCopyDialog: Triggered for ${selectedPaths.size} files, resource=${resource.name}")
        if (selectedPaths.isEmpty()) {
            Toast.makeText(context, R.string.no_files_selected, Toast.LENGTH_SHORT).show()
            return
        }

        coroutineScope.launch {
            if (browseTransferCoordinator.hasActiveTransfer()) {
                callbacks.onShowMessage(context.getString(R.string.browse_transfer_already_running))
                reattachExistingTransfer()
                return@launch
            }

            val mediaFilesMap = mediaFiles.associateBy { it.path }
            val selectedSet = selectedPaths.toSet()
            val (dirItems, fileItems) = mediaFiles
                .filter { it.path in selectedSet }
                .partition { it.isDirectory }
            val unresolvedPaths = selectedSet - mediaFiles.map { it.path }.toSet()
            val fileOnlyPaths = fileItems.map { it.path } + unresolvedPaths

            val selectedFiles = fileOnlyPaths.map { path ->
                val size = mediaFilesMap[path]?.size ?: 0L
                when {
                    path.startsWith("cloud://") -> CloudFileHandle(
                        cloudPath = path,
                        displayName = mediaFilesMap[path]?.name ?: path.substringAfterLast('/'),
                        size = size,
                    )
                    path.startsWith("smb://") || path.startsWith("sftp://") || path.startsWith("ftp://") ||
                        WatchFilePath.isWatchFile(path) -> {
                        object : File(path) {
                            override fun getAbsolutePath(): String = path
                            override fun getPath(): String = path
                            override fun length(): Long = size
                        }
                    }
                    else -> File(path)
                }
            }

            val dialog = FileOperationDestinationDialog(
                context = context,
                operationType = FileOperationType.COPY,
                sourceFiles = selectedFiles,
                sourceFolderName = resource.name,
                currentResourceId = resource.id,
                currentBrowsePath = callbacks.getCurrentBrowsePath(),
                sourceCredentialsId = resource.credentialsId,
                fileOperationUseCase = fileOperationUseCase,
                getDestinationsUseCase = getDestinationsUseCase,
                overwriteFiles = false,
                showDetailedErrors = settings.showDetailedErrors,
                onComplete = {},
                onSelectFolderClicked = { opType, files, credId ->
                    callbacks.onFolderPickerRequested(opType, files, credId, resource.type, resource, dirItems)
                },
                onOperationRequested = { destination ->
                    startBackgroundTransfer(
                        buildTransferRequest(
                            operationType = FileOperationType.COPY,
                            selectedPaths = selectedPaths,
                            mediaFiles = mediaFiles,
                            resource = resource,
                            destination = destination,
                            overwriteFiles = false,
                        )
                    )
                }
            )
            dialog.directoryCount = dirItems.size
            destinationDialog = dialog.apply { show() }
            callbacks.onDestinationDialogShown(dialog, FileOperationType.COPY, selectedPaths)
        }
    }

    fun showMoveDialog(
        selectedPaths: List<String>,
        mediaFiles: List<MediaFile>,
        resource: MediaResource,
        settings: AppSettings
    ) {
        Timber.d("showMoveDialog: Triggered for ${selectedPaths.size} files, resource=${resource.name}")
        if (selectedPaths.isEmpty()) {
            Toast.makeText(context, R.string.no_files_selected, Toast.LENGTH_SHORT).show()
            return
        }

        coroutineScope.launch {
            if (browseTransferCoordinator.hasActiveTransfer()) {
                callbacks.onShowMessage(context.getString(R.string.browse_transfer_already_running))
                reattachExistingTransfer()
                return@launch
            }

            showMoveDialogInternal(selectedPaths, mediaFiles, resource, settings)
        }
    }

    private fun showMoveDialogInternal(
        selectedPaths: List<String>,
        mediaFiles: List<MediaFile>,
        resource: MediaResource,
        settings: AppSettings
    ) {
        val mediaFilesMap = mediaFiles.associateBy { it.path }
        val selectedSet = selectedPaths.toSet()
        val (dirItems, fileItems) = mediaFiles
            .filter { it.path in selectedSet }
            .partition { it.isDirectory }
        val unresolvedPaths = selectedSet - mediaFiles.map { it.path }.toSet()
        val fileOnlyPaths = fileItems.map { it.path } + unresolvedPaths

        val selectedFiles = fileOnlyPaths.map { path ->
            val size = mediaFilesMap[path]?.size ?: 0L
            when {
                path.startsWith("cloud://") -> CloudFileHandle(
                    cloudPath = path,
                    displayName = mediaFilesMap[path]?.name ?: path.substringAfterLast('/'),
                    size = size,
                )
                path.startsWith("smb://") || path.startsWith("sftp://") || path.startsWith("ftp://") ||
                    WatchFilePath.isWatchFile(path) -> {
                    object : File(path) {
                        override fun getAbsolutePath(): String = path
                        override fun getPath(): String = path
                        override fun length(): Long = size
                    }
                }
                else -> File(path)
            }
        }

        val dialog = FileOperationDestinationDialog(
            context = context,
            operationType = FileOperationType.MOVE,
            sourceFiles = selectedFiles,
            sourceFolderName = resource.name,
            currentResourceId = resource.id,
            currentBrowsePath = callbacks.getCurrentBrowsePath(),
            sourceCredentialsId = resource.credentialsId,
            fileOperationUseCase = fileOperationUseCase,
            getDestinationsUseCase = getDestinationsUseCase,
            overwriteFiles = settings.overwriteOnMove,
            showDetailedErrors = settings.showDetailedErrors,
            onComplete = {},
            onSelectFolderClicked = { opType, files, credId ->
                callbacks.onFolderPickerRequested(opType, files, credId, resource.type, resource, dirItems)
            },
            onOperationRequested = { destination ->
                startBackgroundTransfer(
                    buildTransferRequest(
                        operationType = FileOperationType.MOVE,
                        selectedPaths = selectedPaths,
                        mediaFiles = mediaFiles,
                        resource = resource,
                        destination = destination,
                        overwriteFiles = settings.overwriteOnMove,
                    )
                )
            }
        )
        dialog.directoryCount = dirItems.size
        dialog.confirmMove = settings.enableSafeMode && settings.confirmMove
        destinationDialog = dialog.apply { show() }
        callbacks.onDestinationDialogShown(dialog, FileOperationType.MOVE, selectedPaths)
    }

    // S0459 Phase 07: single outbound path - stages Uris then routes through the unified «Send to..» menu.
    fun sendFilesToMenu(
        selectedFiles: List<MediaFile>,
        resource: MediaResource,
        settings: AppSettings,
    ) = shareOperationsHelper.sendFilesToMenu(selectedFiles, resource, settings)

    fun cleanup() {
        dismissTransferDialog()
        // A plain Dialog is not bound to the host lifecycle, so its window would leak on recreation.
        destinationDialog?.dismiss()
        destinationDialog = null
    }
}

private fun BrowseFileOperationsManager.FileOperationCallbacks.offerPinRenewal(
    resourceId: Long?,
    onDeclined: () -> Unit,
): Boolean = onResourcePinRefused(
    resourceId = resourceId ?: getCurrentResource()?.id,
    onAccepted = { onOperationCompleted() },
    onDeclined = onDeclined,
)

private fun BrowseFileOperationsManager.FileOperationCallbacks.handleTerminalPartial(
    context: Context,
    event: BrowseFileTransferTerminalEvent.PartialSuccess,
    showDone: () -> Unit,
) {
    if (event.undoOperation != null) {
        saveUndoOperation(event.undoOperation)
    } else if (event.processedCount > 0) {
        clearUndoOperation()
    }
    clearSelection()
    onOperationCompleted()
    if (event.undoOperation != null) onSortOperationSuccess(event.processedCount)
    if (event.processedCount > 0 || event.skippedCount > 0) showDone()
    event.trashFallbackNotice(context)?.let(::onShowMessage)
    val showStatic = { showPartialTransferFailure(context, event) }
    val handledByPin = event.pinRefused && offerPinRenewal(event.pinRefusedResourceId, showStatic)
    val handledByKey = !handledByPin &&
        event.hostKeyExpected != null &&
        event.hostKeyActual != null &&
        onHostKeyMismatch(event.hostKeyExpected, event.hostKeyActual, showStatic)
    if (!handledByPin && !handledByKey) showStatic()
}

private fun BrowseFileOperationsManager.FileOperationCallbacks.handleTerminalFailure(
    context: Context,
    event: BrowseFileTransferTerminalEvent.Failure,
    fallbackMessage: String,
) {
    val showStatic = { showTransferFailure(context, event, event.message.ifBlank { fallbackMessage }) }
    val handledByPin = event.pinRefused && offerPinRenewal(event.pinRefusedResourceId, showStatic)
    val handledByKey = !handledByPin &&
        event.hostKeyExpected != null &&
        event.hostKeyActual != null &&
        onHostKeyMismatch(event.hostKeyExpected, event.hostKeyActual, showStatic)
    if (!handledByPin && !handledByKey) showStatic()
}

// The confirmation promised the trash; files that were deleted for good, or went into Android's trash,
// are told about explicitly instead of the user discovering a missing Undo later.
private fun BrowseFileTransferTerminalEvent.trashFallbackNotice(context: Context): String? {
    val (fallbackCount, systemTrashCount) = when (this) {
        is BrowseFileTransferTerminalEvent.Success -> softDeleteFallbackCount to systemTrashCount
        is BrowseFileTransferTerminalEvent.PartialSuccess -> softDeleteFallbackCount to systemTrashCount
        else -> 0 to 0
    }
    val messageRes = when {
        operationType != FileOperationType.DELETE -> null
        fallbackCount > 0 -> R.string.delete_trash_unavailable_fallback_to_hard_delete
        systemTrashCount > 0 -> R.string.delete_moved_to_system_trash
        else -> null
    }
    return messageRes?.let(context::getString)
}
