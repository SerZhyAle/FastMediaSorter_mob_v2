package com.sza.fastmediasorter.ui.player.helpers

import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.core.os.bundleOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.share.ShareableContent
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.core.util.recoverableSecurityActionIntent
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.FileOperationType
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.usecase.FileOperation
import com.sza.fastmediasorter.domain.usecase.FileOperationResult
import com.sza.fastmediasorter.domain.usecase.FileOperationUseCase
import com.sza.fastmediasorter.domain.usecase.GetDestinationsUseCase
import com.sza.fastmediasorter.domain.usecase.OpenInFmsTarget
import com.sza.fastmediasorter.domain.usecase.ResolveOpenInFmsTargetUseCase
import com.sza.fastmediasorter.domain.usecase.moveContentSource
import com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferCoordinator
import com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferRequest
import com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferSource
import com.sza.fastmediasorter.ui.browse.transfer.TransferSkipSummary
import com.sza.fastmediasorter.ui.common.awaitWriteConsent
import com.sza.fastmediasorter.ui.common.executeAskingForAccess
import com.sza.fastmediasorter.ui.dialog.FileOperationDestinationDialog
import com.sza.fastmediasorter.ui.main.MainActivity
import com.sza.fastmediasorter.ui.player.PlayerActivity
import com.sza.fastmediasorter.ui.player.fileops.createNetworkAwareFile
import com.sza.fastmediasorter.ui.share.SendToMenuManager
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.SafHelper
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

/**
 * Owns the file-mutating intent operations for [com.sza.fastmediasorter.ui.player.StandalonePlayerActivity]:
 * delete (file://, SAF, MediaStore R+, MediaStore Q recoverable), share via FileProvider,
 * "Open in FMS" reverse-routing, and rename (SAF rename + MediaStore DISPLAY_NAME update).
 *
 * Pending-delete state is held here and mirrored into the host's saved state, so construct it only
 * after the host's onCreate; the activity registers the launchers and forwards their
 * results via [handleBatchDeleteResult] / [handleRecoverableDeleteResult].
 *
 * Extracted to keep StandalonePlayerActivity below the 1000-line cap.
 */
@Suppress("LongParameterList")
class StandaloneFileOperationsHandler(
    private val activity: AppCompatActivity,
    private val root: View,
    private val getCurrentMediaFile: () -> MediaFile?,
    private val resolveOpenInFmsTarget: ResolveOpenInFmsTargetUseCase,
    private val onRenameComplete: (Uri, String) -> Unit,
    private val updateAudioMediaItem: (Uri) -> Unit,
    private val batchDeleteLauncher: ActivityResultLauncher<IntentSenderRequest>,
    private val recoverableDeleteLauncher: ActivityResultLauncher<IntentSenderRequest>,
    private val sendToMenuManager: SendToMenuManager,
    private val getCurrentSettings: suspend () -> AppSettings,
    private val ioDispatcher: CoroutineDispatcher,
    // S0610: only the image host wires the Copy/Move panels; other standalone hosts leave this null.
    private val fileOperationUseCase: FileOperationUseCase? = null,
    // S0681: copy-to-resource dialog dependencies. getDestinationsUseCase populates the recipient
    // list; onPickCustomFolderForCopy launches the host's SAF tree picker for the «..» entry. Hosts
    // that do not wire both leave the pinned «Select resource..» entry hidden.
    private val getDestinationsUseCase: GetDestinationsUseCase? = null,
    private val onPickCustomFolderForCopy: (MediaFile) -> Unit = {},
    private val browseTransferCoordinator: BrowseFileTransferCoordinator? = null,
) {

    private val safeViews = PlayerBindingSafeViews(root)

    private var pendingDeleteFileName: String? = null
    private var pendingDeleteUri: Uri? = null

    init {
        // The system delete confirmation runs in another task, so the result can land in a host
        // recreated after process death; the attribution must survive in the host's saved state.
        val registry = activity.savedStateRegistry
        if (registry.isRestored) {
            registry.consumeRestoredStateForKey(PENDING_DELETE_STATE_KEY)?.let { saved ->
                pendingDeleteFileName = saved.getString(KEY_PENDING_FILE_NAME)
                pendingDeleteUri = saved.getString(KEY_PENDING_URI)?.toUri()
            }
        }
        registry.registerSavedStateProvider(PENDING_DELETE_STATE_KEY) {
            bundleOf(
                KEY_PENDING_FILE_NAME to pendingDeleteFileName,
                KEY_PENDING_URI to pendingDeleteUri?.toString(),
            )
        }
        announceSkippedTransfers()
    }

    // The coordinator-backed transfer only toasts "Copying to .." on enqueue; its terminal event is the
    // one place a skipped same-name file is reported while the viewer is on screen.
    private fun announceSkippedTransfers() {
        val coordinator = browseTransferCoordinator ?: return
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                coordinator.terminalEvents.collect { event -> TransferSkipSummary.announce(activity, event) }
            }
        }
    }

    // ── Delete ────────────────────────────────────────────────────────────

    fun deleteCurrentFile() {
        val file = getCurrentMediaFile() ?: return
        MaterialAlertDialogBuilder(activity, R.style.ThemeOverlay_FastMediaSorter_MaterialAlertDialog_Destructive)
            .setTitle(R.string.confirm_delete_title)
            .setMessage(activity.getString(R.string.confirm_delete_standalone, file.name))
            .setPositiveButton(R.string.delete) { _, _ ->
                performDelete((file.contentUri ?: file.path).toUri(), file.name)
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(activity)
    }

    private fun performDelete(uri: Uri, fileName: String) {
        activity.lifecycleScope.launch {
            try {
                when {
                    uri.scheme == "file" -> {
                        val deleted = withContext(ioDispatcher) { File(uri.path!!).delete() }
                        if (deleted) {
                            onDeleteSuccess(fileName)
                        } else {
                            toastDeleteFailed()
                        }
                    }

                    uri.scheme == "content" && DocumentsContract.isDocumentUri(activity, uri) -> {
                        val deleted = withContext(ioDispatcher) {
                            DocumentsContract.deleteDocument(activity.contentResolver, uri)
                        }
                        if (deleted) {
                            onDeleteSuccess(fileName)
                        } else {
                            toastDeleteFailed()
                        }
                    }

                    uri.scheme == "content" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                        isMediaStoreSpecificUri(uri) -> {
                        // Try direct delete first: succeeds immediately for app-owned items without
                        // a system dialog. createDeleteRequest is for cross-app deletion - calling
                        // it on app-owned files throws IAE on some OEM builds
                        // (observed: API 35, content://media/external/downloads/<id> written by
                        // LinkDownloadWriter; exception originates inside the MediaStore provider
                        // via IPC, not the client-side URI check).
                        val ownedRows = withContext(ioDispatcher) {
                            try { activity.contentResolver.delete(uri, null, null) } catch (_: SecurityException) { -1 }
                        }
                        if (ownedRows > 0) {
                            onDeleteSuccess(fileName)
                            return@launch
                        }
                        // File not owned by this app - show system confirmation dialog.
                        val pendingIntent = MediaStore.createDeleteRequest(activity.contentResolver, listOf(uri))
                        pendingDeleteFileName = fileName
                        batchDeleteLauncher.launch(
                            IntentSenderRequest.Builder(pendingIntent.intentSender).build()
                        )
                    }

                    uri.scheme == "content" -> {
                        // API 26-29: direct delete; on API 29 catch RecoverableSecurityException,
                        // which withContext rethrows here on the main thread.
                        try {
                            val rows = withContext(ioDispatcher) { activity.contentResolver.delete(uri, null, null) }
                            if (rows > 0) {
                                onDeleteSuccess(fileName)
                            } else {
                                toastDeleteFailed()
                            }
                        } catch (se: SecurityException) {
                            val actionIntent = se.recoverableSecurityActionIntent()
                            if (actionIntent != null) {
                                pendingDeleteFileName = fileName
                                pendingDeleteUri = uri
                                recoverableDeleteLauncher.launch(
                                    IntentSenderRequest.Builder(actionIntent.intentSender).build()
                                )
                            } else {
                                throw se
                            }
                        }
                    }

                    else -> {
                        Timber.w("StandalonePlayer: delete not supported for scheme=${uri.scheme}")
                        toastDeleteFailed()
                    }
                }
            } catch (e: SecurityException) {
                Timber.w(e, "StandalonePlayer: non-recoverable delete permission denied for $fileName")
                safeViews.setVisibleIfPresent(R.id.btnDeleteCmd, false)
                Toast.makeText(activity, R.string.delete_permission_denied, Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                e.errorUnlessCancellation("StandalonePlayer: delete failed for $fileName")
                Toast.makeText(
                    activity,
                    activity.getString(R.string.delete_failed),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun onDeleteSuccess(fileName: String) {
        Toast.makeText(activity, activity.getString(R.string.file_deleted, fileName), Toast.LENGTH_SHORT).show()
        activity.finish()
    }

    private fun toastDeleteFailed() {
        // R.string.delete_failed has no format placeholder, so no argument is passed.
        Toast.makeText(activity, activity.getString(R.string.delete_failed), Toast.LENGTH_SHORT).show()
    }

    private fun retryDeleteAfterPermission(uri: Uri, fileName: String) {
        // Called after RecoverableSecurityException recovery on API 29 - permission now granted
        activity.lifecycleScope.launch {
            try {
                val rows = withContext(ioDispatcher) { activity.contentResolver.delete(uri, null, null) }
                if (rows > 0) {
                    onDeleteSuccess(fileName)
                } else {
                    toastDeleteFailed()
                }
            } catch (e: Exception) {
                e.errorUnlessCancellation("StandalonePlayer: retry delete failed for $fileName")
                Toast.makeText(
                    activity,
                    activity.getString(R.string.delete_failed),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    /** Forward the API 30+ batch-delete launcher result. */
    fun handleBatchDeleteResult(success: Boolean) {
        val name = pendingDeleteFileName ?: return
        if (success) {
            onDeleteSuccess(name)
        } else {
            Timber.w("StandalonePlayer: batch delete denied by user for $name")
            toastDeleteFailed()
        }
        pendingDeleteFileName = null
    }

    /** Forward the API 29 recoverable-delete launcher result. */
    fun handleRecoverableDeleteResult(success: Boolean) {
        val name = pendingDeleteFileName ?: return
        if (success) {
            val uri = pendingDeleteUri
            if (uri != null) retryDeleteAfterPermission(uri, name)
        } else {
            Timber.w("StandalonePlayer: recoverable delete denied for $name")
            toastDeleteFailed()
        }
        pendingDeleteFileName = null
        pendingDeleteUri = null
    }

    /**
     * Returns true only for MediaStore item URIs that [MediaStore.createDeleteRequest] accepts:
     * authority must be "media" and the last path segment must be a numeric item ID.
     * File-provider, external-share, and other content:// URIs return false and are handled
     * by the [android.content.ContentResolver.delete] branch instead.
     */
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private fun isMediaStoreSpecificUri(uri: Uri): Boolean {
        if (uri.authority != "media") return false
        return uri.lastPathSegment?.toLongOrNull() != null
    }

    // ── Share ─────────────────────────────────────────────────────────────

    /**
     * Open the unified «Send to..» menu for the current standalone file (S0459 Phase 06).
     * The shared btnShareCmd routes through here for every standalone host; receiver applicability
     * (not host type) decides which receivers appear.
     */
    fun shareCurrentFile() {
        val file = getCurrentMediaFile() ?: return
        val uri = (file.contentUri ?: file.path).toUri()
        val mimeType = activity.contentResolver.getType(uri) ?: "*/*"

        val shareUri = if (uri.scheme == "file") {
            try {
                FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", File(uri.path!!))
            } catch (e: Exception) {
                Timber.w(e, "StandalonePlayer: FileProvider failed, using original URI")
                uri
            }
        } else {
            uri
        }

        activity.lifecycleScope.launch {
            val settings = getCurrentSettings()
            val content = ShareableContent(
                uris = listOf(shareUri),
                mime = mimeType,
                mediaType = file.type,
                displayName = file.name,
                mediaFile = file,
            )
            // S0681: the pinned «Select resource..» entry appears only when this host wired both the
            // file-operation and destination use-cases (the unified copy-to-resource path).
            val onPickResource: (() -> Unit)? =
                if (fileOperationUseCase != null && getDestinationsUseCase != null) {
                    { showCopyDialog(file) }
                } else {
                    null
                }
            sendToMenuManager.show(activity, content, settings, onPickResource = onPickResource)
        }
    }

    /**
     * S0681: open the recipient picker (copy-to-resource) for [file] - the same
     * dialog the file browser's «Copy to» uses. Standalone has no resource context, so the source
     * resource id is -1 (full recipient list); the «..» entry routes to the host's SAF tree picker.
     * [file] is the file the «Send to..» menu was opened for, passed in rather than re-read from the
     * viewer: a running slideshow advances the current file under an open menu.
     */
    fun showCopyDialog(file: MediaFile) {
        val useCase = fileOperationUseCase ?: return
        val destinationsUseCase = getDestinationsUseCase ?: return
        activity.lifecycleScope.launch {
            val settings = getCurrentSettings()
            // A document URI keeps its folders percent-encoded inside the id, so its text has no parent path.
            val isDocument = SafHelper.isContentUri(file.path)
            val parentPath = if (isDocument) "" else file.path.substringBeforeLast('/', "")
            val parentName = if (isDocument) {
                SafHelper.documentIdOf(file.path)?.substringBeforeLast('/', "").orEmpty().substringAfterLast(':')
            } else {
                parentPath
            }
            val folderName = parentName.substringAfterLast('/').ifBlank { file.name }
            FileOperationDestinationDialog(
                context = activity,
                operationType = FileOperationType.COPY,
                sourceFiles = listOf(createNetworkAwareFile(file.path, file.name)),
                sourceFolderName = folderName,
                currentResourceId = -1L,
                currentBrowsePath = if (parentPath.isNotBlank()) "$parentPath/" else null,
                sourceCredentialsId = null,
                fileOperationUseCase = useCase,
                getDestinationsUseCase = destinationsUseCase,
                overwriteFiles = settings.overwriteOnCopy,
                showDetailedErrors = settings.showDetailedErrors,
                // Copy keeps the standalone viewer open - no navigation side effect.
                onComplete = { },
                // The dialog's own file: a slideshow keeps advancing the viewer underneath it.
                onSelectFolderClicked = { _, _, _ -> onPickCustomFolderForCopy(file) },
            ).show()
        }
    }

    /**
     * Open the «Send to..» menu for an explicit local image copy (S0680 crop-and-share). Builds the
     * share URI from [file]'s local path, NOT its contentUri: after an in-place crop of a MediaStore
     * screenshot the cropped bytes live only in the local writable copy, while contentUri still points
     * at the un-cropped original.
     */
    fun shareLocalCopy(file: MediaFile) {
        val shareUri = try {
            FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", File(file.path))
        } catch (e: Exception) {
            Timber.w(e, "StandalonePlayer: FileProvider failed for cropped copy, using file uri")
            file.path.toUri()
        }
        val mimeType = activity.contentResolver.getType(shareUri) ?: "image/*"

        activity.lifecycleScope.launch {
            val settings = getCurrentSettings()
            val content = ShareableContent(
                uris = listOf(shareUri),
                mime = mimeType,
                mediaType = file.type,
                displayName = file.name,
                mediaFile = file,
            )
            sendToMenuManager.show(activity, content, settings)
        }
    }

    // ── Open in FMS ──────────────────────────────────────────────────────

    fun openInFms() {
        val file = getCurrentMediaFile() ?: return
        val uri = (file.contentUri ?: file.path).toUri()
        activity.lifecycleScope.launch {
            val target = resolveOpenInFmsTarget(uri, file.type)
            when (target) {
                is OpenInFmsTarget.Resolved -> {
                    activity.startActivity(
                        PlayerActivity.createPanelIntent(
                            activity,
                            resourceId = target.resourceId,
                            skipAvailabilityCheck = true,
                            initialFilePath = target.absoluteFilePath
                        )
                    )
                    activity.finish()
                }

                OpenInFmsTarget.NotResolvable -> {
                    Toast.makeText(
                        activity,
                        R.string.open_in_fms_external_file_notice,
                        Toast.LENGTH_LONG
                    ).show()
                    launchMainActivity()
                    activity.finish()
                }
            }
        }
    }

    private fun launchMainActivity() {
        activity.startActivity(
            Intent(activity, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
        )
    }

    // ── Copy / Move to destination (S0610) ─────────────────────────────────
    // Standalone is single-file with no resource context: the operation runs through the shared
    // FileOperationUseCase directly (no PlayerFileOperationQueue / list navigation). Copy keeps the
    // viewer open; Move finishes it because the shown file no longer exists (mirrors delete).

    fun copyCurrentFileTo(destination: MediaResource) =
        transferCurrentFile(destination.path, destination.name, isMove = false)

    fun moveCurrentFileTo(destination: MediaResource) =
        transferCurrentFile(destination.path, destination.name, isMove = true)

    private fun transferCurrentFile(destinationPath: String, label: String, isMove: Boolean) {
        val file = getCurrentMediaFile() ?: return
        val source = BrowseFileTransferSource(file.path, file.name, file.size, file.isDirectory)
        transferToPath(source, destinationPath, label, isMove)
    }

    /**
     * Copy or move [source] to [destinationPath]. The custom-path («..») route passes the file bound
     * before its tree picker opened, which need not be the one on screen when the tree arrives.
     */
    fun transferToPath(source: BrowseFileTransferSource, destinationPath: String, label: String, isMove: Boolean) {
        activity.lifecycleScope.launch {
            val settings = getCurrentSettings()
            val startedRes = if (isMove) R.string.msg_move_started else R.string.msg_copy_started
            Toast.makeText(activity, activity.getString(startedRes, label), Toast.LENGTH_LONG).show()

            // Moving a local file may need Android's word, and the viewer must not close before it is moved.
            val movesLocalFile = isMove && (source.path.startsWith("/") || source.path.startsWith("content:"))
            val coordinator = browseTransferCoordinator.takeUnless { movesLocalFile }
            if (coordinator != null) {
                val request = BrowseFileTransferRequest(
                    operationType = if (isMove) FileOperationType.MOVE else FileOperationType.COPY,
                    sourceResourceId = -1L,
                    sourceResourceName = "",
                    sourceCredentialsId = null,
                    currentBrowsePath = null,
                    destinationPath = destinationPath,
                    destinationName = label,
                    destinationResourceId = null,
                    overwriteFiles = if (isMove) settings.overwriteOnMove else settings.overwriteOnCopy,
                    sources = listOf(source),
                )
                coordinator.enqueue(request)
                if (isMove) activity.finish()
            } else {
                val useCase = fileOperationUseCase ?: run {
                    Timber.w("StandalonePlayer: copy/move requested but no FileOperationUseCase wired for this host")
                    return@launch
                }
                val failedRes = if (isMove) R.string.error_move_failed else R.string.error_copy_failed
                try {
                    val sources = listOf(createNetworkAwareFile(source.path, source.displayName))
                    val dest = createNetworkAwareFile(destinationPath, null)
                    val operation = if (isMove) {
                        FileOperation.Move(sources, dest, overwrite = settings.overwriteOnMove)
                    } else {
                        FileOperation.Copy(sources, dest, overwrite = settings.overwriteOnCopy)
                    }
                    val result = runTransfer(useCase, operation, source.path)
                    when (result) {
                        is FileOperationResult.Success,
                        is FileOperationResult.PartialSuccess -> toastTransferDone(result, label, isMove)
                        else -> Toast.makeText(activity, failureRes(result, failedRes), Toast.LENGTH_LONG).show()
                    }
                } catch (e: Exception) {
                    e.rethrowIfCancellation()
                    Timber.e(e, "StandalonePlayer: ${if (isMove) "move" else "copy"} to $destinationPath failed")
                    Toast.makeText(activity, activity.getString(failedRes), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    // A content URI has no file to rename or delete: its original goes through the provider or Android.
    private suspend fun runTransfer(
        useCase: FileOperationUseCase,
        operation: FileOperation,
        sourcePath: String,
    ): FileOperationResult = if (operation is FileOperation.Move && sourcePath.startsWith("content:")) {
        useCase.moveContentSource(activity, operation) { activity.awaitWriteConsent(it) }
    } else {
        useCase.executeAskingForAccess(activity, operation)
    }

    private fun failureRes(result: FileOperationResult, fallbackRes: Int): Int =
        (result as? FileOperationResult.Failure)?.errorRes
            ?.takeIf { it == R.string.move_source_not_deleted }
            ?: fallbackRes

    // A same-name file with overwrite off reports Success with nothing transferred; for a move that also
    // means the shown file is still there, so the viewer stays open.
    private fun toastTransferDone(result: FileOperationResult, label: String, isMove: Boolean) {
        val skipLine = TransferSkipSummary.format(activity, result)
        if (skipLine != null) {
            Toast.makeText(activity, skipLine, Toast.LENGTH_LONG).show()
            return
        }
        val successRes = if (isMove) R.string.msg_move_success else R.string.msg_copy_success
        Toast.makeText(activity, activity.getString(successRes, label), Toast.LENGTH_SHORT).show()
        if (isMove) activity.finish()
    }

    // ── Rename ────────────────────────────────────────────────────────────

    /**
     * Decide rename-button visibility for the current media file.
     * SAF documents: check FLAG_SUPPORTS_RENAME via DocumentsContract query.
     * MediaStore URIs: optimistic - show button, handle failure at attempt time.
     * All other schemes: hidden.
     */
    fun updateRenameButtonVisibility() {
        val uri = getCurrentMediaFile()?.path?.toUri() ?: run {
            safeViews.setVisibleIfPresent(R.id.btnRenameCmd, false)
            return
        }
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val canRename = canRenameUri(uri)
            withContext(Dispatchers.Main) {
                safeViews.setVisibleIfPresent(R.id.btnRenameCmd, canRename)
            }
        }
    }

    private fun canRenameUri(uri: Uri): Boolean = when {
        DocumentsContract.isDocumentUri(activity, uri) -> {
            try {
                activity.contentResolver.query(
                    uri,
                    arrayOf(DocumentsContract.Document.COLUMN_FLAGS),
                    null, null, null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val flags = cursor.getInt(0)
                        flags and DocumentsContract.Document.FLAG_SUPPORTS_RENAME != 0
                    } else {
                        false
                    }
                } ?: false
            } catch (e: Exception) {
                Timber.w(e, "StandalonePlayer: canRename query failed for $uri")
                false
            }
        }
        uri.authority?.startsWith("com.android.providers.media") == true ||
            uri.toString().startsWith("content://media/") -> true // optimistic for MediaStore
        else -> false
    }

    fun showStandaloneRenameDialog() {
        val currentFile = getCurrentMediaFile() ?: return
        val currentName = currentFile.name
        val uri = currentFile.path.toUri()

        val input = EditText(activity).apply {
            setText(currentName)
            selectAll()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }

        MaterialAlertDialogBuilder(activity)
            .setTitle(activity.getString(R.string.rename))
            .setView(input)
            .setPositiveButton(R.string.apply) { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isNotBlank() && newName != currentName) {
                    performStandaloneRename(uri, newName)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(activity)
    }

    private fun performStandaloneRename(uri: Uri, newName: String) {
        activity.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val newUri: Uri? = if (DocumentsContract.isDocumentUri(activity, uri)) {
                    DocumentsContract.renameDocument(activity.contentResolver, uri, newName)
                } else {
                    // MediaStore: update DISPLAY_NAME; URI remains unchanged
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, newName)
                    }
                    val rows = activity.contentResolver.update(uri, values, null, null)
                    if (rows > 0) uri else null // null = failure (0 rows updated)
                }
                withContext(Dispatchers.Main) {
                    if (newUri != null) {
                        onRenameComplete(newUri, newName)
                        // Audio-specific: SAF rename returns a new URI - update ExoPlayer MediaItem
                        // so re-buffering (seek beyond cache) doesn't hit the invalidated old URI.
                        if (newUri != uri) {
                            updateAudioMediaItem(newUri)
                        }
                        Timber.d("StandalonePlayer: rename succeeded → $newUri")
                    } else {
                        Toast.makeText(
                            activity,
                            activity.getString(R.string.rename_failed_generic),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } catch (e: Exception) {
                e.errorUnlessCancellation("StandalonePlayer: rename failed for $uri → $newName")
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        activity,
                        activity.getString(R.string.rename_failed_generic),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private companion object {
        const val PENDING_DELETE_STATE_KEY = "standalone_pending_delete"
        const val KEY_PENDING_FILE_NAME = "file_name"
        const val KEY_PENDING_URI = "uri"
    }
}
