package com.sza.fastmediasorter.data.transfer

import android.content.Context
import android.os.Build
import com.sza.fastmediasorter.data.transfer.strategy.TrashRenameUnavailableException
import com.sza.fastmediasorter.domain.usecase.FileOperationUseCase.BatchDeletePermissionRequiredException
import com.sza.fastmediasorter.util.image.MediaStoreWriteConsent
import timber.log.Timber
import java.io.IOException

/** Where a deleted file ended up. */
internal enum class Removal { OUR_TRASH, SYSTEM_TRASH, FOR_GOOD }

/**
 * Keeps a soft delete from turning into a permanent one where this app's `.trash` cannot take a file: another
 * app's media goes to Android's trash after one question, the app's own without one, and a file neither
 * trash takes stays where it is.
 */
internal class SystemTrashDelete(private val context: Context) {

    // A move to the trash cannot take another app's file along, and asking only when its turn comes would
    // leave the own files already moved behind a "no". All of them are asked for before anything moves, and
    // into Android's trash: a delete request would erase them for good.
    fun requireConsent(paths: List<String>) {
        val uris = MediaStoreWriteConsent.findForeignMediaUris(context, paths)
        if (uris.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            throw BatchDeletePermissionRequiredException(
                MediaStoreWriteConsent.removalRequest(context.contentResolver, uris, toSystemTrash = true),
                uris,
                toSystemTrash = true,
            )
        }
    }

    /** [intoOurTrash] is null when there is no `.trash` snapshot to move into. */
    suspend fun remove(
        filePath: String,
        softDelete: Boolean,
        intoOurTrash: (suspend () -> Result<Unit>)?,
        forGood: suspend () -> Result<Unit>,
    ): Pair<Removal, Result<Unit>> {
        if (intoOurTrash != null) {
            try {
                return Removal.OUR_TRASH to intoOurTrash()
            } catch (e: TrashRenameUnavailableException) {
                Timber.i(e, "executeDelete: .trash cannot take %s", filePath.substringAfterLast('/'))
            }
        }
        return if (softDelete && MediaStoreWriteConsent.usesSystemTrash(filePath)) {
            Removal.SYSTEM_TRASH to moveToSystemTrash(filePath)
        } else {
            Removal.FOR_GOOD to forGood()
        }
    }

    private fun moveToSystemTrash(filePath: String): Result<Unit> =
        if (MediaStoreWriteConsent.moveToSystemTrash(context, filePath)) {
            Result.success(Unit)
        } else {
            Result.failure(IOException("Android's trash does not take this file, so it was not deleted"))
        }
}
