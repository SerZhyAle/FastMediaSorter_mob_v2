package com.sza.fastmediasorter.data.transfer.local

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import com.sza.fastmediasorter.core.storage.SyncedFileOutputStream
import com.sza.fastmediasorter.core.storage.openSyncedOutputStream
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.transfer.FileExistsException
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import javax.inject.Inject
import kotlin.math.abs

/**
 * Production implementation of [LocalDestinationWriter].
 *
 * - **Public collections** → MediaStore insert with `IS_PENDING = 1`, returns
 *   a sink whose `commit()` flips `IS_PENDING = 0`; respects the `overwrite`
 *   flag via a pre-insert query.
 * - **Non-public destinations** → direct `FileOutputStream`. EACCES on open is
 *   surfaced as [LocalDestinationPermissionDeniedException].
 *
 * Atomicity for public collections is provided by the pending flag; external
 * observers do not see the file until the sink is committed. For non-public
 * paths atomicity is the caller's concern (see [com.sza.fastmediasorter.data.transfer.AtomicFileOperationStrategy]).
 */
class MediaStoreLocalDestinationWriter @Inject constructor(
    @ApplicationContext private val context: Context
) : LocalDestinationWriter {

    override suspend fun open(
        destination: LocalDestinationCategory,
        overwrite: Boolean
    ): Result<LocalSink> = withContext(Dispatchers.IO) {
        when (destination) {
            is LocalDestinationCategory.PublicCollection -> {
                // S0280: scoped-storage MediaStore API (RELATIVE_PATH + IS_PENDING)
                // was introduced in Android Q (API 29). On pre-Q the legacy MediaProvider
                // rejects those columns with "no such column: relative_path" on query
                // and "no path was provided when inserting new file" on insert. Public
                // directories are directly writable on API < 29 with the legacy
                // WRITE_EXTERNAL_STORAGE permission, so we route through FileOutputStream.
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    openLegacyPublicCollectionSink(destination, overwrite)
                } else {
                    openMediaStoreSink(destination, overwrite)
                }
            }
            is LocalDestinationCategory.NonPublic -> openFileSystemSink(destination, overwrite)
        }
    }

    // --------------------------------------------------------------------- Legacy (pre-Q) public collections

    /**
     * On API < 29 a `PublicCollection` destination is reachable as a plain filesystem
     * path: `${primary external storage}/${relativePath}${displayName}`. We reconstruct
     * the absolute path and reuse [openFileSystemSink] - the legacy storage permission
     * model permits direct writes here, and we sidestep the MediaProvider entirely.
     */
    private fun openLegacyPublicCollectionSink(
        destination: LocalDestinationCategory.PublicCollection,
        overwrite: Boolean
    ): Result<LocalSink> {
        val externalRoot = runCatching { Environment.getExternalStorageDirectory() }.getOrNull()
        if (externalRoot == null) {
            Timber.w("MediaStoreLocalDestinationWriter: external storage dir unavailable on pre-Q for ${destination.displayName}")
            return Result.failure(IOException("External storage directory unavailable"))
        }
        val relative = destination.relativePath.trim('/')
        val absolutePath = if (relative.isEmpty()) {
            File(externalRoot, destination.displayName).absolutePath
        } else {
            File(File(externalRoot, relative), destination.displayName).absolutePath
        }
        Timber.d("MediaStoreLocalDestinationWriter: pre-Q legacy write absolute=$absolutePath collection=${destination.collection}")
        val nonPublic = LocalDestinationCategory.NonPublic(
            absolutePath = absolutePath,
            displayName = destination.displayName,
            mimeType = destination.mimeType
        )
        return openFileSystemSink(nonPublic, overwrite)
    }

    // --------------------------------------------------------------------- MediaStore

    private fun openMediaStoreSink(
        destination: LocalDestinationCategory.PublicCollection,
        overwrite: Boolean
    ): Result<LocalSink> {
        val collectionUri = collectionUriFor(destination.collection)

        // Step 1 - check for existing record.
        val existingUri = findExistingItem(collectionUri, destination.displayName, destination.relativePath)
        if (existingUri != null) {
            if (!overwrite) {
                Timber.w("MediaStoreLocalDestinationWriter: exists & overwrite=false displayName=${destination.displayName} relativePath=${destination.relativePath}")
                return Result.failure(
                    FileExistsException(destination.displayName, existingUri.toString(), isMove = false)
                )
            }
            val deletedRows = context.contentResolver.delete(existingUri, null, null)
            Timber.d("MediaStoreLocalDestinationWriter: deleted existing record uri=$existingUri rows=$deletedRows")
        }

        // Step 2 - insert pending record.
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, destination.displayName)
            put(MediaStore.MediaColumns.RELATIVE_PATH, destination.relativePath)
            put(MediaStore.MediaColumns.MIME_TYPE, destination.mimeType)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        var insertedUri = context.contentResolver.insert(collectionUri, values)

        // Step 3 - fallback to Files collection if media-typed insert rejected (MIME mismatch).
        if (insertedUri == null && destination.collection != LocalDestinationCategory.PublicCollection.Kind.FILES) {
            val filesUri = MediaStore.Files.getContentUri("external")
            Timber.w("MediaStoreLocalDestinationWriter: insert rejected for ${destination.collection}, retrying on Files collection")
            insertedUri = context.contentResolver.insert(filesUri, values)
        }

        if (insertedUri == null) {
            Timber.e("MediaStoreLocalDestinationWriter: insert returned null for ${destination.displayName}")
            return Result.failure(IOException("MediaStore.insert returned null for ${destination.displayName}"))
        }

        if (!overwrite && !keptRequestedName(insertedUri, destination.displayName)) {
            context.contentResolver.delete(insertedUri, null, null)
            return Result.failure(
                FileExistsException(destination.displayName, insertedUri.toString(), isMove = false)
            )
        }

        // Step 4 - open output stream.
        val outputStream = try {
            context.contentResolver.openSyncedOutputStream(insertedUri, "w")
        } catch (e: Exception) {
            Timber.e(e, "MediaStoreLocalDestinationWriter: openOutputStream failed uri=$insertedUri")
            context.contentResolver.delete(insertedUri, null, null)
            return Result.failure(IOException("openOutputStream failed for $insertedUri", e))
        }

        if (outputStream == null) {
            context.contentResolver.delete(insertedUri, null, null)
            return Result.failure(IOException("openOutputStream returned null for $insertedUri"))
        }

        return Result.success(MediaStoreSink(context, insertedUri, outputStream))
    }

    /**
     * MediaProvider makes an inserted name unique on its own (`name (1).ext`) when a file of that name is
     * already on disk, one this app cannot see included. A caller that forbade overwriting chose its name
     * on purpose (CAPTURE-OUTPUT rule 6), so a renamed row is a collision, not a success. MediaProvider
     * also appends a MIME-matching extension (`foo.heic` -> `foo.heic.jpg`) when the requested extension
     * differs from the MIME type; that prefix match is not a collision and must not trigger retry loops.
     * A row whose name cannot be read back is accepted: failing every write on such a provider would lose
     * the capture.
     */
    private fun keptRequestedName(itemUri: Uri, displayName: String): Boolean {
        val storedName = runCatching { queryDisplayName(itemUri) }
            .onFailure { Timber.w(it, "MediaStoreLocalDestinationWriter: name read-back failed for %s", itemUri) }
            .getOrNull()
        return storedName == null ||
            storedName == displayName ||
            storedName.startsWith("$displayName.")
    }

    // The row is still IS_PENDING = 1 here, and a plain query filters pending rows out.
    private fun queryDisplayName(itemUri: Uri): String? {
        val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)
        val cursor = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                val args = Bundle().apply {
                    putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                }
                context.contentResolver.query(itemUri, projection, args, null)
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                @Suppress("DEPRECATION")
                val pendingUri = MediaStore.setIncludePending(itemUri)
                context.contentResolver.query(pendingUri, projection, null, null, null)
            }
            else -> null
        }
        return cursor?.use { if (it.moveToFirst()) it.getString(0) else null }
    }

    private fun collectionUriFor(kind: LocalDestinationCategory.PublicCollection.Kind): Uri = when (kind) {
        LocalDestinationCategory.PublicCollection.Kind.AUDIO -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        LocalDestinationCategory.PublicCollection.Kind.VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        LocalDestinationCategory.PublicCollection.Kind.IMAGES -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        LocalDestinationCategory.PublicCollection.Kind.DOWNLOADS ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.Downloads.EXTERNAL_CONTENT_URI
            } else {
                MediaStore.Files.getContentUri("external")
            }
        LocalDestinationCategory.PublicCollection.Kind.FILES -> MediaStore.Files.getContentUri("external")
    }

    private fun findExistingItem(collectionUri: Uri, displayName: String, relativePath: String): Uri? {
        // S0280: RELATIVE_PATH column is API 29+. Avoid querying it on pre-Q where the
        // legacy MediaProvider crashes with "no such column: relative_path". `open()`
        // already short-circuits PublicCollection on pre-Q, so this is a defensive guard.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return null
        }
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?"
        val args = arrayOf(displayName, relativePath)
        return try {
            context.contentResolver.query(collectionUri, projection, selection, args, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
                    Uri.withAppendedPath(collectionUri, id.toString())
                } else {
                    null
                }
            }
        } catch (e: Exception) {
            Timber.w(e, "MediaStoreLocalDestinationWriter: existence query failed; treating as not-exists")
            null
        }
    }

    // --------------------------------------------------------------------- Filesystem

    private fun openFileSystemSink(
        destination: LocalDestinationCategory.NonPublic,
        overwrite: Boolean
    ): Result<LocalSink> {
        val file = File(destination.absolutePath)
        file.parentFile?.mkdirs()

        if (overwrite && file.exists() && !file.delete()) {
            Timber.w("MediaStoreLocalDestinationWriter: failed to delete existing file ${destination.absolutePath}")
        }

        val outputStream = try {
            // createNewFile is the claim: an exists() check before the stream opens lets two writers both
            // pass it, and the later FileOutputStream truncates the file the earlier one is writing.
            if (!overwrite && !claimNewFile(file)) {
                return Result.failure(
                    FileExistsException(destination.displayName, destination.absolutePath, isMove = false)
                )
            }
            SyncedFileOutputStream(file)
        } catch (e: FileNotFoundException) {
            // EACCES from scoped storage typically surfaces as FileNotFoundException.
            Timber.e(e, "MediaStoreLocalDestinationWriter: cannot open ${destination.absolutePath} (EACCES likely)")
            return Result.failure(LocalDestinationPermissionDeniedException(destination.absolutePath, e))
        } catch (e: SecurityException) {
            Timber.e(e, "MediaStoreLocalDestinationWriter: SecurityException on ${destination.absolutePath}")
            return Result.failure(LocalDestinationPermissionDeniedException(destination.absolutePath, e))
        } catch (e: IOException) {
            Timber.e(e, "MediaStoreLocalDestinationWriter: IOException on ${destination.absolutePath}")
            return Result.failure(e)
        }

        return Result.success(FileSystemSink(file, outputStream))
    }

    // createNewFile throws IOException where FileOutputStream throws FileNotFoundException for the same
    // refusal (EACCES, a missing parent); one type keeps both on the permission-denied path above.
    private fun claimNewFile(file: File): Boolean = try {
        file.createNewFile()
    } catch (e: IOException) {
        throw FileNotFoundException("${file.absolutePath}: ${e.message}").apply { initCause(e) }
    }

    // --------------------------------------------------------------------- Sink impls

    private class MediaStoreSink(
        private val context: Context,
        private val itemUri: Uri,
        override val outputStream: OutputStream
    ) : LocalSink {
        override suspend fun commit(): Result<String> = withContext(Dispatchers.IO + NonCancellable) {
            val publish = runCatching {
                outputStream.flush()
                outputStream.close()
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                context.contentResolver.update(itemUri, values, null, null)
            }.onFailure { it.rethrowIfCancellation() }
            val updated = publish.getOrDefault(0)
            if (updated > 0) {
                Timber.d("MediaStoreSink.commit: published $itemUri")
                Result.success(itemUri.toString())
            } else {
                // A failed close loses bytes, and a row the update did not reach stays pending: either way
                // the file is incomplete, so it is removed instead of being reported as saved.
                val cause = publish.exceptionOrNull()
                Timber.e(cause, "MediaStoreSink.commit: not published %s rows=%d", itemUri, updated)
                abort()
                Result.failure(cause ?: IOException("MediaStore did not publish $itemUri"))
            }
        }

        override suspend fun commitWithTimestamp(
            lastModifiedMs: Long?,
            onDateNotPreserved: (() -> Unit)?,
        ): Result<String> {
            val result = commit()
            if (result.isSuccess && lastModifiedMs != null && lastModifiedMs > 0L) {
                val kept = withContext(Dispatchers.IO) {
                    applyMediaStoreTimestamp(context, itemUri, lastModifiedMs)
                }
                if (!kept) {
                    Timber.w("MediaStoreSink: Android storage did not preserve modified time for %s", itemUri)
                    onDateNotPreserved?.invoke()
                }
            }
            return result
        }

        override suspend fun abort() {
            withContext(Dispatchers.IO + NonCancellable) {
                runCatching { outputStream.close() }
                val deletedRows = runCatching { context.contentResolver.delete(itemUri, null, null) }.getOrDefault(0)
                Timber.d("MediaStoreSink.abort: deleted pending uri=$itemUri rows=$deletedRows")
            }
        }
    }

    private class FileSystemSink(
        private val file: File,
        override val outputStream: OutputStream
    ) : LocalSink {
        override suspend fun commit(): Result<String> = withContext(Dispatchers.IO + NonCancellable) {
            val closed = runCatching {
                outputStream.flush()
                outputStream.close()
            }
            closed.fold(
                onSuccess = {
                    Timber.d("FileSystemSink.commit: ${file.absolutePath}")
                    Result.success(file.absolutePath)
                },
                onFailure = { e ->
                    // A failed flush or close leaves fewer bytes on disk than were written.
                    Timber.e(e, "FileSystemSink.commit: failed for ${file.absolutePath}")
                    abort()
                    Result.failure(e)
                },
            )
        }

        override suspend fun commitWithTimestamp(
            lastModifiedMs: Long?,
            onDateNotPreserved: (() -> Unit)?,
        ): Result<String> {
            val result = commit()
            if (result.isSuccess && lastModifiedMs != null && lastModifiedMs > 0L) {
                val kept = withContext(Dispatchers.IO) {
                    runCatching { file.setLastModified(lastModifiedMs) }.getOrDefault(false) &&
                        abs(file.lastModified() - lastModifiedMs) <= DATE_TOLERANCE_MS
                }
                if (!kept) {
                    Timber.w("FileSystemSink: storage did not preserve modified time for %s", file.absolutePath)
                    onDateNotPreserved?.invoke()
                }
            }
            return result
        }

        override suspend fun abort() {
            withContext(Dispatchers.IO + NonCancellable) {
                runCatching { outputStream.close() }
                if (file.exists() && !file.delete()) {
                    Timber.w("FileSystemSink.abort: failed to delete ${file.absolutePath}")
                }
            }
        }
    }

    private companion object {
        const val DATE_TOLERANCE_MS = 2_000L
        const val MILLIS_PER_SECOND = 1_000L

        fun applyMediaStoreTimestamp(context: Context, itemUri: Uri, lastModifiedMs: Long): Boolean {
            val dataPath = runCatching {
                context.contentResolver.query(
                    itemUri,
                    arrayOf(MediaStore.MediaColumns.DATA),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
                }
            }.getOrNull()

            if (!dataPath.isNullOrBlank()) {
                val file = File(dataPath)
                if (file.exists()) {
                    runCatching { file.setLastModified(lastModifiedMs) }
                }
            }

            runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DATE_MODIFIED, lastModifiedMs / MILLIS_PER_SECOND)
                }
                context.contentResolver.update(itemUri, values, null, null)
            }

            if (!dataPath.isNullOrBlank()) {
                val fileMod = File(dataPath).lastModified()
                if (fileMod > 0L && abs(fileMod - lastModifiedMs) <= DATE_TOLERANCE_MS) {
                    return true
                }
            }

            val storedDateSec = runCatching {
                context.contentResolver.query(
                    itemUri,
                    arrayOf(MediaStore.MediaColumns.DATE_MODIFIED),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
                }
            }.getOrNull()
            return storedDateSec != null &&
                abs(storedDateSec * MILLIS_PER_SECOND - lastModifiedMs) <= DATE_TOLERANCE_MS
        }
    }
}

