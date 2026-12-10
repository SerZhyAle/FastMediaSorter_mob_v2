package com.sza.fastmediasorter.ui.player.standalone

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.os.bundleOf
import androidx.lifecycle.lifecycleScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.FileOperationType
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferSource
import com.sza.fastmediasorter.ui.player.StandalonePlayerViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Custom-path («..») destination picker behind the standalone hosts' Copy/Move.
 *
 * The system tree picker runs in another task, so Android may kill this process while it is open. The
 * pending operation and the file it was chosen for therefore live in the host's saved state: a recreated
 * host reopens the file from its intent, not the folder neighbour the user had paged to, so reading the
 * current file on return would transfer a different one. The transfer still waits for that reload to
 * settle, because after recreation the result is delivered on start, before the host has built its views.
 *
 * Construct it as a host field initializer - the launcher must be registered before the host is created.
 * [viewModelState] is read only when a tree arrives, so the Hilt ViewModel is not touched before onCreate.
 */
class StandaloneCustomPathPickManager(
    private val activity: ComponentActivity,
    private val viewModelState: () -> Flow<StandalonePlayerViewModel.StandalonePlayerState>,
    private val onTreePicked: (
        operation: FileOperationType,
        source: BrowseFileTransferSource,
        treeUri: String,
        label: String,
    ) -> Unit,
) {
    private var pending: PendingPick? = null
    private var restoreConsumed = false

    private val launcher = activity.registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        val pick = takePending()
        if (uri != null && pick != null) deliver(pick, uri)
    }

    init {
        activity.savedStateRegistry.registerSavedStateProvider(STATE_KEY) {
            pending?.toBundle() ?: Bundle()
        }
    }

    /** [file] is the one the user chose the operation for; a null file leaves nothing to pick a folder for. */
    fun launch(operation: FileOperationType, file: MediaFile?) {
        if (file == null) return
        // A launch after recreation owns the slot; a later lazy restore must not overwrite it.
        restoreConsumed = true
        pending = PendingPick(
            operation,
            BrowseFileTransferSource(file.path, file.name, file.size, file.isDirectory),
        )
        launcher.launch(null)
    }

    private fun takePending(): PendingPick? {
        if (!restoreConsumed && activity.savedStateRegistry.isRestored) {
            restoreConsumed = true
            pending = activity.savedStateRegistry.consumeRestoredStateForKey(STATE_KEY)?.toPendingPick()
        }
        return pending.also { pending = null }
    }

    private fun deliver(pick: PendingPick, uri: Uri) {
        activity.contentResolver.takePersistableUriPermission(
            uri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
        val label = uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')
            ?.takeIf { it.isNotBlank() } ?: activity.getString(R.string.select_folder)
        activity.lifecycleScope.launch {
            // A failed reload settles too: the file to transfer need not be the one the host reopens.
            viewModelState().first { it.mediaFile != null || it.errorMessage != null }
            onTreePicked(pick.operation, pick.source, uri.toString(), label)
        }
    }

    private fun PendingPick.toBundle(): Bundle = bundleOf(
        KEY_OPERATION to operation.name,
        KEY_SOURCE_PATH to source.path,
        KEY_SOURCE_NAME to source.displayName,
        KEY_SOURCE_SIZE to source.size,
        KEY_SOURCE_IS_DIRECTORY to source.isDirectory,
    )

    private fun Bundle.toPendingPick(): PendingPick? {
        val operation = FileOperationType.entries.firstOrNull { it.name == getString(KEY_OPERATION) }
        val path = getString(KEY_SOURCE_PATH)
        val name = getString(KEY_SOURCE_NAME)
        if (operation == null || path == null || name == null) return null
        return PendingPick(
            operation,
            BrowseFileTransferSource(path, name, getLong(KEY_SOURCE_SIZE), getBoolean(KEY_SOURCE_IS_DIRECTORY)),
        )
    }

    private data class PendingPick(val operation: FileOperationType, val source: BrowseFileTransferSource)

    private companion object {
        const val STATE_KEY = "standalone_custom_path_pick"
        const val KEY_OPERATION = "pending_operation"
        const val KEY_SOURCE_PATH = "source_path"
        const val KEY_SOURCE_NAME = "source_name"
        const val KEY_SOURCE_SIZE = "source_size"
        const val KEY_SOURCE_IS_DIRECTORY = "source_is_directory"
    }
}
