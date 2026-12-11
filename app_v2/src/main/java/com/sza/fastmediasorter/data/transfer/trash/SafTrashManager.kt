package com.sza.fastmediasorter.data.transfer.trash

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.sza.fastmediasorter.data.model.TrashMetadata
import com.sza.fastmediasorter.data.transfer.strategy.TrashRenameUnavailableException
import com.sza.fastmediasorter.utils.SafDocumentParent
import com.sza.fastmediasorter.utils.SafHelper
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.FileNotFoundException
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Soft delete inside a document tree (S5317): the document is moved by its provider into
 * `<parent>/.trash/<timestampMs>/` - the layout [TrashFolderContract] defines for local folders - so no
 * byte is copied and a multi-gigabyte video costs one provider call. Every move is recorded in
 * [SafTrashJournal], which restore and cleanup read because a moved document cannot name its old parent.
 *
 * A document the provider cannot move, or whose parent it cannot name, raises
 * [TrashRenameUnavailableException]; the delete handler then erases it and reports the fallback.
 *
 * The trash move is registered above this seam, like the local one: a MutationJournal entry is keyed
 * by a resource id, which only the delete's caller owns. Cleanup and the restore bookkeeping dispose of
 * the trash this class created and need no entry.
 */
@Singleton
class SafTrashManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val journal: SafTrashJournal,
) {

    sealed interface RestoreResult {
        data class Restored(val restoredPath: String) : RestoreResult
        data object NotFound : RestoreResult
        data object TargetOccupied : RestoreResult
        data object Failed : RestoreResult
    }

    private data class Child(val uri: Uri, val name: String, val isDirectory: Boolean)

    private val resolver: ContentResolver get() = context.contentResolver

    suspend fun moveToTrash(documentPath: String, timestampMs: Long): Result<Unit> = withContext(Dispatchers.IO) {
        val document = SafHelper.parseUri(documentPath)
        val parent = requireTrashable(documentPath, document)
        providerCall(Result.failure(IOException("Provider refused the trash move for $documentPath"))) {
            val container = findOrCreateDirectory(parent, TrashFolderContract.CONTAINER_NAME)
            val snapshotName = timestampMs.toString()
            val existingSnapshot = findChild(container, snapshotName)?.uri
            val snapshot = existingSnapshot ?: createDirectory(container, snapshotName)
            if (existingSnapshot == null) writeMetadata(snapshot, parent, document, timestampMs)
            val moved = DocumentsContract.moveDocument(resolver, document, parent, snapshot)
                ?: throw IOException("moveDocument returned no document for $documentPath")
            journal.add(
                SafTrashJournal.Entry(
                    originalUri = document.toString(),
                    parentUri = parent.toString(),
                    trashedUri = moved.toString(),
                    containerUri = container.toString(),
                    snapshotUri = snapshot.toString(),
                    timestampMs = timestampMs,
                )
            )
            Result.success(Unit)
        }
    }

    suspend fun restore(originalPath: String, operationTimestampMs: Long): RestoreResult =
        withContext(Dispatchers.IO) {
            val entry = journal.findNewest(SafHelper.parseUri(originalPath).toString(), operationTimestampMs)
                ?: return@withContext RestoreResult.NotFound
            providerCall<RestoreResult>(RestoreResult.Failed) { restoreEntry(entry) }
        }

    /**
     * Deletes trash snapshots older than [maxAgeMs] (all of them for `0`) in every recorded container,
     * restricted to the tree of [rootPath] when it is given. Returns the number of snapshots deleted.
     */
    suspend fun cleanup(rootPath: String?, maxAgeMs: Long): Int = withContext(Dispatchers.IO) {
        val rootTree = rootPath?.let { treeKey(SafHelper.parseUri(it)) }
        val now = System.currentTimeMillis()
        journal.containers()
            .filter { rootTree == null || treeKey(Uri.parse(it)) == rootTree }
            .sumOf { cleanContainer(Uri.parse(it), now, maxAgeMs) }
    }

    private fun requireTrashable(documentPath: String, document: Uri): Uri {
        val reason = when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.N -> "document move needs API 24"
            !supportsMove(document) -> "the provider cannot move this document"
            else -> null
        }
        val parent = reason?.let { null } ?: SafDocumentParent.of(context, document)
        return parent ?: throw TrashRenameUnavailableException(
            documentPath,
            reason ?: "the provider cannot name the document's folder",
        )
    }

    private fun restoreEntry(entry: SafTrashJournal.Entry): RestoreResult {
        val trashed = Uri.parse(entry.trashedUri)
        val parent = Uri.parse(entry.parentUri)
        val snapshot = Uri.parse(entry.snapshotUri)
        val name = displayName(trashed)
        // moveDocument would fail or, on some providers, rename around a clash; a file that took the
        // name after the delete is never touched.
        val restored = when {
            name == null -> null
            findChild(parent, name) != null -> null
            else -> DocumentsContract.moveDocument(resolver, trashed, snapshot, parent)
        }
        if (restored != null) {
            journal.remove(entry)
            deleteIfOnlyMetadataLeft(snapshot)
            deleteIfEmpty(Uri.parse(entry.containerUri))
        }
        return when {
            name == null -> RestoreResult.NotFound
            restored != null -> RestoreResult.Restored(restored.toString())
            findChild(parent, name) != null -> RestoreResult.TargetOccupied
            else -> RestoreResult.Failed
        }
    }

    private fun cleanContainer(container: Uri, now: Long, maxAgeMs: Long): Int {
        val children = try {
            listChildren(container)
        } catch (e: FileNotFoundException) {
            Timber.i("SafTrashManager: trash container already gone (%s)", e.javaClass.simpleName)
            null
        } catch (e: SecurityException) {
            Timber.w(e, "SafTrashManager: tree permission lost, trash container can no longer be cleaned")
            null
        }
        if (children == null) {
            journal.removeContainer(container.toString())
            return 0
        }
        val expired = children.filter { it.isDirectory && isExpired(it.name, now, maxAgeMs) }
        val deleted = expired.count { snapshot ->
            providerCall(false) { DocumentsContract.deleteDocument(resolver, snapshot.uri) }
                .also { if (it) journal.removeSnapshot(snapshot.uri.toString()) }
        }
        if (children.size == deleted) deleteIfEmpty(container)
        return deleted
    }

    private fun isExpired(snapshotName: String, now: Long, maxAgeMs: Long): Boolean {
        val timestamp = TrashFolderContract.parseSnapshotTimestamp(snapshotName)
        return maxAgeMs == 0L || (timestamp != null && now - timestamp > maxAgeMs)
    }

    private fun supportsMove(document: Uri): Boolean = providerCall(false) {
        resolver.query(document, arrayOf(Document.COLUMN_FLAGS), null, null, null)?.use { cursor ->
            cursor.moveToFirst() && cursor.getInt(0) and Document.FLAG_SUPPORTS_MOVE != 0
        } ?: false
    }

    private fun displayName(document: Uri): String? = providerCall(null) {
        resolver.query(document, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }

    private fun findOrCreateDirectory(parent: Uri, name: String): Uri =
        findChild(parent, name)?.takeIf { it.isDirectory }?.uri ?: createDirectory(parent, name)

    private fun createDirectory(parent: Uri, name: String): Uri =
        DocumentsContract.createDocument(resolver, parent, Document.MIME_TYPE_DIR, name)
            ?: throw IOException("Provider did not create directory $name")

    private fun findChild(parent: Uri, name: String): Child? = listChildren(parent).firstOrNull { it.name == name }

    private fun listChildren(parent: Uri): List<Child> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            parent,
            DocumentsContract.getDocumentId(parent),
        )
        val projection = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
        )
        val cursor = resolver.query(childrenUri, projection, null, null, null)
            ?: throw FileNotFoundException("No children cursor for $parent")
        return cursor.use {
            buildList {
                while (it.moveToNext()) {
                    val uri = DocumentsContract.buildDocumentUriUsingTree(parent, it.getString(0))
                    add(Child(uri, it.getString(1).orEmpty(), it.getString(2) == Document.MIME_TYPE_DIR))
                }
            }
        }
    }

    // Best effort: nothing reads the file, it only keeps the on-disk layout equal to the local trash.
    private fun writeMetadata(snapshot: Uri, parent: Uri, document: Uri, timestampMs: Long) {
        val written = providerCall(false) {
            val file = DocumentsContract.createDocument(resolver, snapshot, METADATA_MIME, METADATA_NAME)
                ?: return@providerCall false
            val metadata = TrashMetadata(
                originalPath = parent.toString(),
                resourceId = 0,
                resourceType = "saf",
                deletedFiles = listOfNotNull(displayName(document)),
                deletionTimestamp = timestampMs,
            )
            resolver.openOutputStream(file)?.use { it.write(metadata.toJson().toByteArray()) } != null
        }
        if (!written) Timber.w("SafTrashManager: trash metadata not written for snapshot %s", snapshot)
    }

    private fun deleteIfOnlyMetadataLeft(snapshot: Uri) {
        val left = providerCall<List<Child>?>(null) { listChildren(snapshot) } ?: return
        if (left.all { it.name == METADATA_NAME }) {
            providerCall(false) { DocumentsContract.deleteDocument(resolver, snapshot) }
        }
    }

    private fun deleteIfEmpty(container: Uri) {
        val left = providerCall<List<Child>?>(null) { listChildren(container) } ?: return
        if (left.isEmpty() && providerCall(false) { DocumentsContract.deleteDocument(resolver, container) }) {
            journal.removeContainer(container.toString())
        }
    }

    private fun treeKey(uri: Uri): String? =
        providerCall(null) { "${uri.authority}/${DocumentsContract.getTreeDocumentId(uri)}" }

    // Every provider failure mode documented for DocumentsContract: a revoked grant, a vanished
    // document, an address the provider rejects, an operation it does not implement.
    private inline fun <T> providerCall(fallback: T, block: () -> T): T = try {
        block()
    } catch (e: FileNotFoundException) {
        Timber.w(e, "SafTrashManager: document not found")
        fallback
    } catch (e: IOException) {
        Timber.w(e, "SafTrashManager: provider I/O failed")
        fallback
    } catch (e: SecurityException) {
        Timber.w(e, "SafTrashManager: provider refused access")
        fallback
    } catch (e: IllegalArgumentException) {
        Timber.w(e, "SafTrashManager: provider rejected the address")
        fallback
    } catch (e: UnsupportedOperationException) {
        Timber.w(e, "SafTrashManager: provider does not support the operation")
        fallback
    }

    private companion object {
        const val METADATA_NAME = "metadata.json"
        const val METADATA_MIME = "application/json"
    }
}
