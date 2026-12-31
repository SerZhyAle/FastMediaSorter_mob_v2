package com.sza.fastmediasorter.core.util

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/** Whether the provider deleted [uri]; a failure carries the [SecurityException] of an original Android guards. */
internal suspend fun Context.deleteContentUri(uri: Uri): Result<Boolean> = withContext(Dispatchers.IO) {
    try {
        val deleted = if (DocumentsContract.isDocumentUri(this@deleteContentUri, uri)) {
            DocumentsContract.deleteDocument(contentResolver, uri)
        } else {
            contentResolver.delete(uri, null, null) > 0
        }
        Result.success(deleted)
    } catch (e: SecurityException) {
        Timber.i(e, "deleteContentUri: Android guards %s", uri)
        Result.failure(e)
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        // A foreign provider may throw anything; the original then counts as kept.
        e.rethrowIfCancellation()
        Timber.w(e, "deleteContentUri: the provider could not delete %s", uri)
        Result.success(false)
    }
}

internal suspend fun Context.contentUriOpens(uri: Uri): Boolean = withContext(Dispatchers.IO) {
    runCatching { contentResolver.openInputStream(uri)?.use { true } == true }
        .onFailure { Timber.w(it, "contentUriOpens: %s can no longer be opened", uri) }
        .getOrDefault(false)
}
