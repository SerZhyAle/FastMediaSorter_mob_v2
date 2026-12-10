package com.sza.fastmediasorter.data.transfer

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import timber.log.Timber
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/*
 * Destination streams whose close() succeeds only once the bytes reached storage.
 *
 * A full volume (a vfat SD card behind FUSE) accepts write() into the page cache and reports ENOSPC
 * only on the delayed flush, so a clean close of a plain stream does not prove the bytes landed: a
 * copy reported success and a move deleted its source while the destination stayed empty.
 *
 * A failed sync is thrown by every later close() too, because a transfer client may close the stream
 * itself and swallow the first error. Both classes stay FileOutputStream subclasses because a retried
 * SFTP download can rewind only those.
 */

/** A [FileOutputStream] over [file] that syncs before it closes. */
internal class SyncedFileOutputStream(file: File) : FileOutputStream(file) {
    private var closeStarted = false
    private var syncFailure: IOException? = null

    override fun close() {
        // The flag is set first: closing a stream whose channel was opened re-enters close().
        if (!closeStarted) {
            closeStarted = true
            syncFailure = syncThenRelease(getFD()) { super.close() }
        }
        syncFailure?.let { throw it }
    }
}

/** The [SyncedFileOutputStream] counterpart for a descriptor handed out by a content provider. */
internal class SyncedDescriptorOutputStream(descriptor: ParcelFileDescriptor) :
    ParcelFileDescriptor.AutoCloseOutputStream(descriptor) {
    private var closeStarted = false
    private var syncFailure: IOException? = null

    override fun close() {
        if (!closeStarted) {
            closeStarted = true
            syncFailure = syncThenRelease(getFD()) { super.close() }
        }
        syncFailure?.let { throw it }
    }
}

/**
 * Writes this file through a [SyncedFileOutputStream] and removes it when [block] or the closing sync
 * fails, so a truncated file never passes for a finished one. A failed open leaves the file as it was.
 */
internal inline fun <T> File.writeSynced(block: (OutputStream) -> T): T {
    val output = SyncedFileOutputStream(this)
    var written = false
    try {
        val result = output.use { block(it) }
        written = true
        return result
    } finally {
        if (!written && !delete()) Timber.w("writeSynced: could not delete the partial file %s", path)
    }
}

/**
 * `openOutputStream` with a synced close. Pass "wt" as [mode] when the document may already hold
 * data: plain "w" leaves the tail of a longer previous document behind on some providers.
 */
internal fun ContentResolver.openSyncedOutputStream(uri: Uri, mode: String): OutputStream? =
    openFileDescriptor(uri, mode)?.let { SyncedDescriptorOutputStream(it) }

/**
 * Fills a MediaStore row the caller has just inserted, and deletes the row when the stream cannot be
 * opened, [block] throws or the closing sync fails, so an empty entry never stays behind.
 */
internal inline fun ContentResolver.fillInsertedRow(uri: Uri, block: (OutputStream) -> Unit) {
    var written = false
    try {
        openSyncedOutputStream(uri, "w")?.use(block) ?: throw IOException("Failed to open $uri")
        written = true
    } finally {
        if (!written) delete(uri, null, null)
    }
}

/** Releases the stream whatever the sync says, and returns the sync failure for the caller to throw. */
private fun syncThenRelease(descriptor: FileDescriptor, release: () -> Unit): IOException? {
    var failure: IOException? = null
    try {
        if (descriptor.valid()) failure = syncFailureOf(descriptor)
    } finally {
        release()
    }
    return failure
}

// Pipes and sockets handed out by remote document providers cannot be synced and are skipped.
private fun syncFailureOf(descriptor: FileDescriptor): IOException? = try {
    Os.fsync(descriptor)
    null
} catch (e: ErrnoException) {
    if (e.errno == OsConstants.EINVAL || e.errno == OsConstants.EROFS) {
        Timber.w("syncFailureOf: descriptor cannot be synced, errno=${e.errno}")
        null
    } else {
        IOException("Failed to write to storage: ${e.message}", e)
    }
}
