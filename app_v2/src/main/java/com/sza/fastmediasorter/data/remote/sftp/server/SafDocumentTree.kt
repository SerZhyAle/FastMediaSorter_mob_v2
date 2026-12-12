package com.sza.fastmediasorter.data.remote.sftp.server

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.annotation.RequiresApi
import com.sza.fastmediasorter.core.util.warnUnlessCancellation
import java.io.FileNotFoundException
import java.nio.channels.FileChannel
import java.util.concurrent.atomic.AtomicBoolean

/** Everything the server reports about one document, as one provider row stated it. */
internal data class SafDocumentRow(
    val documentId: String,
    val name: String,
    val isDirectory: Boolean,
    val length: Long,
    val lastModified: Long,
    val canWrite: Boolean,
)

/**
 * One picked SAF tree, addressed by document id. [rootUri] is the tree's own document uri.
 *
 * A folder costs ONE provider query whatever its size, because the children cursor already carries every
 * attribute of every row. `DocumentFile` asks for each attribute of each child in a query of its own,
 * which listed 300 files in 22 seconds - longer than SFTP clients wait for a folder.
 */
@RequiresApi(Build.VERSION_CODES.O)
internal class SafDocumentTree(
    private val context: Context,
    private val rootUri: Uri,
    private val listings: SafListingCache = SafListingCache(),
) {
    private val resolver: ContentResolver = context.contentResolver

    val rootId: String = DocumentsContract.getDocumentId(rootUri)

    /** The tree's own row: it is in no folder's listing, so it is asked for separately. */
    fun root(): SafDocumentRow = listings.recall(rootUri)?.firstOrNull()
        ?: describe(rootId) { listings.refresh(rootUri) { query(rootUri) } }

    /**
     * Always a fresh query - a client that lists a folder asks what is in it now. Throws when the provider
     * cannot answer: an empty list would let a delete take a folder with content for an empty one.
     */
    fun children(folderId: String): List<SafDocumentRow> {
        val source = childrenUri(folderId)
        return listings.refresh(source) { query(source) }
    }

    /** A recent listing may only confirm a name; one it lacks can have appeared since, so a miss asks again. */
    fun child(folderId: String, name: String): SafDocumentRow? =
        listings.recall(childrenUri(folderId))?.firstOrNull { it.name == name }
            ?: children(folderId).firstOrNull { it.name == name }

    fun create(folderId: String, mimeType: String, name: String): SafDocumentRow? {
        val created = refusedAsNull("create") {
            DocumentsContract.createDocument(resolver, documentUri(folderId), mimeType, name)
        }
        listings.forget(childrenUri(folderId))
        return created?.let(::describeNew)
    }

    fun delete(documentId: String): Boolean {
        val deleted = refusedAsNull("delete") { DocumentsContract.deleteDocument(resolver, documentUri(documentId)) }
        listings.clear()
        return deleted == true
    }

    fun rename(documentId: String, newName: String): SafDocumentRow? {
        val renamed = refusedAsNull("rename") {
            DocumentsContract.renameDocument(resolver, documentUri(documentId), newName)
        }
        listings.clear()
        return renamed?.let(::describeNew)
    }

    /** Moves into [targetFolderId] of [target], which may be another picked tree; the row is read from there. */
    fun move(documentId: String, folderId: String, target: SafDocumentTree, targetFolderId: String): SafDocumentRow? {
        val moved = refusedAsNull("move") {
            DocumentsContract.moveDocument(
                resolver,
                documentUri(documentId),
                documentUri(folderId),
                target.documentUri(targetFolderId),
            )
        }
        listings.clear()
        target.listings.clear()
        return moved?.let(target::describeNew)
    }

    fun openForRead(documentId: String): FileChannel =
        ParcelFileDescriptor.AutoCloseInputStream(descriptor(documentId, SftpServerNode.ChannelMode.READ)).channel

    fun openForWrite(documentId: String, folderId: String, mode: SftpServerNode.ChannelMode): FileChannel {
        val listing = childrenUri(folderId)
        listings.writeStarted(listing)
        var opened = false
        try {
            val stream = WriteStream(descriptor(documentId, mode)) { listings.writeEnded(listing) }
            opened = true
            return stream.channel
        } finally {
            if (!opened) listings.writeEnded(listing)
        }
    }

    private fun descriptor(documentId: String, mode: SftpServerNode.ChannelMode): ParcelFileDescriptor {
        val uri = documentUri(documentId)
        return resolver.openFileDescriptor(uri, mode.safMode) ?: throw FileNotFoundException("No descriptor for $uri")
    }

    private fun documentUri(documentId: String): Uri = DocumentsContract.buildDocumentUriUsingTree(rootUri, documentId)

    private fun childrenUri(folderId: String): Uri =
        DocumentsContract.buildChildDocumentsUriUsingTree(rootUri, folderId)

    /** The provider answers with a uri of the tree the call started in, so only its document id is taken. */
    private fun describeNew(uri: Uri): SafDocumentRow {
        val documentId = DocumentsContract.getDocumentId(uri)
        return describe(documentId) { query(documentUri(documentId)) }
    }

    /** A document nobody can read - a withdrawn grant included - is neither a directory nor writable. */
    private fun describe(documentId: String, rows: () -> List<SafDocumentRow>): SafDocumentRow =
        refusedAsNull("describe") { rows().firstOrNull() }
            ?: SafDocumentRow(documentId, "", isDirectory = false, length = 0L, lastModified = 0L, canWrite = false)

    private fun query(source: Uri): List<SafDocumentRow> {
        // A tree grant is a prefix grant, so one check on the root speaks for every row below it.
        val writeGranted = context.checkCallingOrSelfUriPermission(
            rootUri,
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        ) == PackageManager.PERMISSION_GRANTED
        val cursor = resolver.query(source, PROJECTION, null, null, null)
            ?: throw FileNotFoundException("The storage provider did not answer for $source")
        return cursor.use {
            val reader = RowReader(it, writeGranted)
            buildList { while (it.moveToNext()) add(reader.read()) }
        }
    }

    /** Providers refuse by throwing whatever they like; for a change to the tree a refusal is an answer. */
    private fun <T> refusedAsNull(action: String, block: () -> T?): T? = runCatching(block).getOrElse { cause ->
        cause.warnUnlessCancellation("SafDocumentTree: the storage provider refused to %s", action)
        null
    }

    /** Columns are found by name: a provider may leave one out, which is an unknown value, not a failure. */
    private class RowReader(private val cursor: Cursor, private val writeGranted: Boolean) {
        private val id = cursor.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
        private val name = cursor.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
        private val mimeType = cursor.getColumnIndex(Document.COLUMN_MIME_TYPE)
        private val size = cursor.getColumnIndex(Document.COLUMN_SIZE)
        private val lastModified = cursor.getColumnIndex(Document.COLUMN_LAST_MODIFIED)
        private val flags = cursor.getColumnIndex(Document.COLUMN_FLAGS)

        fun read(): SafDocumentRow {
            val type = text(mimeType)
            return SafDocumentRow(
                documentId = text(id),
                name = text(name),
                isDirectory = type == Document.MIME_TYPE_DIR,
                length = number(size),
                lastModified = number(lastModified),
                canWrite = writeGranted && type.isNotEmpty() && number(flags).toInt() and WRITABLE_FLAGS != 0,
            )
        }

        private fun text(column: Int): String = if (column < 0) "" else cursor.getString(column).orEmpty()

        private fun number(column: Int): Long =
            if (column < 0 || cursor.isNull(column)) 0L else cursor.getLong(column)
    }

    /**
     * Reports its own close, which closing the channel triggers. The channel itself is handed out
     * unwrapped: MINA forces a finished upload to storage only when it sees a real [FileChannel].
     */
    private class WriteStream(
        descriptor: ParcelFileDescriptor,
        private val onClosed: () -> Unit,
    ) : ParcelFileDescriptor.AutoCloseOutputStream(descriptor) {

        private val reported = AtomicBoolean()

        override fun close() {
            try {
                super.close()
            } finally {
                if (reported.compareAndSet(false, true)) onClosed()
            }
        }
    }

    private companion object {
        val PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS,
        )

        const val WRITABLE_FLAGS =
            Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_DIR_SUPPORTS_CREATE
    }
}
