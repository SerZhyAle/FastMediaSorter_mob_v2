package com.sza.fastmediasorter.ui.player.helpers

import android.app.Activity
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.storage.RestrictedTreeTargetPolicy
import com.sza.fastmediasorter.core.util.UriPathResolver
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.core.util.warnUnlessCancellation
import com.sza.fastmediasorter.domain.model.FileOperationType
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferSource
import com.sza.fastmediasorter.ui.dialog.FileOperationDestinationDialog
import com.sza.fastmediasorter.ui.player.FileOperationsHandler
import com.sza.fastmediasorter.utils.SafHelper
import com.sza.fastmediasorter.utils.getEnumByName
import com.sza.fastmediasorter.utils.putEnumName
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

/**
 * Handles folder-picker requests from player Copy/Move panels.
 * Stores the pending operation, launches OpenDocumentTree, resolves the returned SAF URI
 * to a real File path via UriPathResolver, and delegates to FileOperationsHandler.
 *
 * Modelled after BrowseFolderPickerHandler - same URI resolution and persistence flow.
 */
class PlayerFolderPickerHandler(
    private val activity: Activity,
    private val coroutineScope: CoroutineScope,
    private val settingsRepository: SettingsRepository,
    private val fileOperationsHandler: FileOperationsHandler,
    private val restrictedTreeTargetPolicy: RestrictedTreeTargetPolicy,
    private val ioDispatcher: CoroutineDispatcher,
    private val onLaunchPicker: (Uri?) -> Unit
) {
    data class PendingOp(
        val operationType: FileOperationType,
        val source: BrowseFileTransferSource,
        val sourceCredentialsId: String?
    )

    var pendingOp: PendingOp? = null

    /**
     * The picker result may arrive in a recreated host (process death or "Don't keep activities");
     * without the saved operation [onFolderPicked] would drop the user's Copy/Move silently.
     */
    fun saveState(outState: Bundle) {
        val op = pendingOp
        outState.putEnumName(KEY_PENDING_OP_TYPE, op?.operationType)
        outState.putString(KEY_PENDING_SOURCE_PATH, op?.source?.path)
        outState.putString(KEY_PENDING_SOURCE_NAME, op?.source?.displayName)
        outState.putLong(KEY_PENDING_SOURCE_SIZE, op?.source?.size ?: 0L)
        outState.putBoolean(KEY_PENDING_SOURCE_IS_DIRECTORY, op?.source?.isDirectory == true)
        if (op?.sourceCredentialsId != null) {
            outState.putString(KEY_PENDING_OP_CREDENTIALS, op.sourceCredentialsId)
        } else {
            outState.remove(KEY_PENDING_OP_CREDENTIALS)
        }
    }

    fun restoreState(savedInstanceState: Bundle?) {
        val type = savedInstanceState.getEnumByName<FileOperationType>(KEY_PENDING_OP_TYPE) ?: return
        val path = savedInstanceState?.getString(KEY_PENDING_SOURCE_PATH) ?: return
        val source = BrowseFileTransferSource(
            path = path,
            displayName = savedInstanceState.getString(KEY_PENDING_SOURCE_NAME).orEmpty(),
            size = savedInstanceState.getLong(KEY_PENDING_SOURCE_SIZE),
            isDirectory = savedInstanceState.getBoolean(KEY_PENDING_SOURCE_IS_DIRECTORY),
        )
        pendingOp = PendingOp(type, source, savedInstanceState.getString(KEY_PENDING_OP_CREDENTIALS))
        Timber.i("PlayerFolderPickerHandler: restored pending $type across host recreation")
    }

    fun requestFolderPick(
        operationType: FileOperationType,
        source: BrowseFileTransferSource,
        sourceCredentialsId: String?,
    ) {
        coroutineScope.launch {
            val settings = try {
                settingsRepository.getSettings().first()
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                com.sza.fastmediasorter.domain.model.AppSettings()
            }
            pendingOp = PendingOp(operationType, source, sourceCredentialsId)
            val initialUri = settings.lastSelectedLocalFolder?.let {
                try { Uri.parse(it) } catch (e: Exception) { null }
            }
            try {
                onLaunchPicker(initialUri)
            } catch (e: Exception) {
                e.errorUnlessCancellation("PlayerFolderPickerHandler: failed to launch folder picker")
                Toast.makeText(activity, activity.getString(R.string.error_unknown), Toast.LENGTH_SHORT).show()
                pendingOp = null
            }
        }
    }

    fun onFolderPicked(uri: Uri?) {
        if (uri == null) {
            Timber.d("PlayerFolderPickerHandler: user cancelled folder picker")
            return
        }
        Timber.i("PlayerFolderPickerHandler: selected uri=$uri")
        try {
            activity.contentResolver.takePersistableUriPermission(
                uri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (e: SecurityException) {
            Timber.w(e, "PlayerFolderPickerHandler: takePersistableUriPermission failed (non-fatal)")
        }

        coroutineScope.launch {
            // The result callback arrives on the main thread; path resolution walks the SAF tree
            // and stats the filesystem, so it runs on the IO pool before the operation starts.
            val resolved = withContext(ioDispatcher) { resolveWritableDestination(uri) }
            if (resolved == null) {
                Timber.w("PlayerFolderPickerHandler: uri=$uri is not writable as path or SAF tree")
                Toast.makeText(
                    activity,
                    activity.getString(R.string.error_folder_not_writable),
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }
            val (destinationPath, destinationName) = resolved

            val op = pendingOp ?: return@launch
            pendingOp = null

            val executePickedOp: () -> Unit = {
                coroutineScope.launch {
                    try {
                        settingsRepository.updateSettings { it.copy(lastSelectedLocalFolder = uri.toString()) }
                    } catch (e: Exception) {
                        e.warnUnlessCancellation("PlayerFolderPickerHandler: failed to save last local folder")
                    }
                }
                when (op.operationType) {
                    FileOperationType.COPY -> fileOperationsHandler.performCopyToPath(destinationPath, op.source)
                    FileOperationType.MOVE -> fileOperationsHandler.performMoveToPath(destinationPath, op.source)
                    else -> Timber.w("PlayerFolderPickerHandler: unsupported operation type ${op.operationType}")
                }
            }

            if (op.operationType == FileOperationType.MOVE) {
                val settings = try {
                    settingsRepository.getSettings().first()
                } catch (e: Exception) {
                    e.rethrowIfCancellation()
                    com.sza.fastmediasorter.domain.model.AppSettings()
                }
                if (settings.enableSafeMode && settings.confirmMove) {
                    FileOperationDestinationDialog.showMoveConfirmationDialog(
                        context = activity,
                        itemCount = 1,
                        destinationName = destinationName,
                        onConfirm = executePickedOp,
                    )
                    return@launch
                }
            }
            executePickedOp()
        }
    }

    private fun resolveWritableDestination(uri: Uri): Pair<String, String>? {
        val normalizedUri = SafHelper.normalizeContentUri(uri.toString())
        val resolvedPath = UriPathResolver.getPath(activity, uri)
        val writableResolvedPath = resolvedPath?.takeIf { path ->
            File(path).let { it.exists() && it.canWrite() }
        }
        val treeAllowedByPolicy = !SafHelper.isRestrictedTreeUri(normalizedUri) ||
            restrictedTreeTargetPolicy.allowsRestrictedTreeTargets()
        val treeRoot = if (treeAllowedByPolicy) SafHelper.getTreeRoot(activity, normalizedUri) else null
        return when {
            writableResolvedPath != null ->
                writableResolvedPath to File(writableResolvedPath).name.ifBlank { writableResolvedPath }
            treeRoot != null ->
                normalizedUri to (treeRoot.name ?: normalizedUri.substringAfterLast('/'))
            else -> null
        }
    }

    private companion object {
        const val KEY_PENDING_OP_TYPE = "player_folder_picker_pending_op_type"
        const val KEY_PENDING_OP_CREDENTIALS = "player_folder_picker_pending_op_credentials"
        const val KEY_PENDING_SOURCE_PATH = "player_folder_picker_pending_source_path"
        const val KEY_PENDING_SOURCE_NAME = "player_folder_picker_pending_source_name"
        const val KEY_PENDING_SOURCE_SIZE = "player_folder_picker_pending_source_size"
        const val KEY_PENDING_SOURCE_IS_DIRECTORY = "player_folder_picker_pending_source_is_directory"
    }
}
