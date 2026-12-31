package com.sza.fastmediasorter.domain.usecase

import android.app.PendingIntent
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.contentUriOpens
import com.sza.fastmediasorter.core.util.deleteContentUri
import com.sza.fastmediasorter.core.util.recoverableSecurityActionIntent
import com.sza.fastmediasorter.util.image.MediaStoreWriteConsent
import com.sza.fastmediasorter.utils.SafHelper
import timber.log.Timber

/**
 * Moves a file another app handed over by content URI: the copy first, then the original. When Android or the
 * provider will not let the original go, the copy is removed, so that nothing has moved. Call on the main
 * thread: [askConsent] opens a system window.
 */
suspend fun FileOperationUseCase.moveContentSource(
    context: Context,
    operation: FileOperation.Move,
    askConsent: suspend (PendingIntent) -> Boolean,
): FileOperationResult {
    val copied = execute(FileOperation.Copy(operation.sources, operation.destination, operation.overwrite))
    if (copied !is FileOperationResult.Success || copied.skippedCount > 0) return copied
    val uri = Uri.parse(SafHelper.normalizeContentUri(operation.sources.single().path))
    // A copy of an original that can no longer be opened may be the only one left, so it stays.
    return if (context.removeOriginal(uri, askConsent)) {
        copied
    } else {
        if (context.contentUriOpens(uri)) discardCopies(copied.copiedFilePaths)
        FileOperationResult.Failure(
            error = "The original could not be deleted",
            errorRes = R.string.move_source_not_deleted,
        )
    }
}

private suspend fun Context.removeOriginal(uri: Uri, askConsent: suspend (PendingIntent) -> Boolean): Boolean {
    val attempt = deleteContentUri(uri)
    val refusal = attempt.exceptionOrNull() as? SecurityException
    return attempt.getOrDefault(false) || askToRemove(uri, refusal, askConsent)
}

private suspend fun Context.askToRemove(
    uri: Uri,
    refusal: SecurityException?,
    askConsent: suspend (PendingIntent) -> Boolean,
): Boolean {
    val isMediaRow = uri.authority == MediaStore.AUTHORITY && uri.lastPathSegment?.toLongOrNull() != null
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && isMediaRow) {
        // Android deletes the row itself on a yes.
        val request = runCatching {
            MediaStoreWriteConsent.removalRequest(contentResolver, listOf(uri), toSystemTrash = false)
        }.onFailure { Timber.w(it, "moveContentSource: Android takes no delete question for %s", uri) }.getOrNull()
        request != null && askConsent(request)
    } else {
        // Android 10 only grants access, so the delete runs again after a yes.
        val grant = refusal?.recoverableSecurityActionIntent()
        grant != null && askConsent(grant) && deleteContentUri(uri).getOrDefault(false)
    }
}
