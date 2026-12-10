package com.sza.fastmediasorter.data.transfer

import com.sza.fastmediasorter.data.transfer.strategy.TrashRenameUnavailableException
import timber.log.Timber

/**
 * A storage whose trash is a provider-side move inside the folder that holds the file, rather than the
 * path-concatenated `<parent>/.trash/<ts>` the generic delete loop builds. The delete handler routes a
 * soft delete here when the path's strategy implements it. The move is registered above this seam: a
 * `MutationJournal` entry needs the resource id only the delete's caller owns.
 */
interface TreeTrashOperations {

    /**
     * Moves [path] into the trash snapshot of [timestampMs] beside it. Throws
     * `TrashRenameUnavailableException` when this storage cannot trash the file, so the caller can
     * erase it instead and report the fallback.
     */
    suspend fun moveToTrash(path: String, timestampMs: Long): Result<Unit>
}

internal sealed interface TreeTrashResult {
    data object Trashed : TreeTrashResult
    data object FellBack : TreeTrashResult
    data class Failed(val message: String?) : TreeTrashResult
}

/**
 * One soft delete through [strategy]; a storage that cannot trash the file has it erased by [erase] and
 * reports [TreeTrashResult.FellBack] so the caller can tell the user. Registered above this seam like the
 * local trash move: a `MutationJournal` entry needs the resource id only the delete's caller owns.
 */
internal suspend fun trashInTree(
    strategy: TreeTrashOperations,
    path: String,
    timestampMs: Long,
    erase: suspend (String) -> Result<Unit>,
): TreeTrashResult = try {
    strategy.moveToTrash(path, timestampMs)
        .fold(onSuccess = { TreeTrashResult.Trashed }, onFailure = { TreeTrashResult.Failed(it.message) })
} catch (e: TrashRenameUnavailableException) {
    Timber.i("executeDelete: trash unavailable, deleting permanently - %s", e.reason)
    erase(path).fold(onSuccess = { TreeTrashResult.FellBack }, onFailure = { TreeTrashResult.Failed(it.message) })
}
