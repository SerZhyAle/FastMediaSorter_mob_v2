package com.sza.fastmediasorter.util.image

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.sza.fastmediasorter.data.transfer.SafSiblingFolder
import com.sza.fastmediasorter.domain.transfer.SiblingFolder
import com.sza.fastmediasorter.util.ContentUriOverwriter
import com.sza.fastmediasorter.utils.SafDocumentParent
import com.sza.fastmediasorter.utils.SafHelper
import java.io.File
import java.io.IOException

/**
 * S5334: moves an image between a document-tree file (`content://` of a folder added through the system
 * picker) and the plain cache files the image editors work on. A document URI is never a path, so every
 * editor reads a staged copy and this class writes the result back.
 */
class SafImageDocumentTransport(private val context: Context) {

    /** The provider's file name; the URI tail is an encoded document id, not a name. */
    fun displayName(documentPath: String): String =
        SafHelper.getDisplayName(context, documentPath)
            ?: Uri.decode(documentPath).substringAfterLast('/').ifEmpty { FALLBACK_NAME }

    /** Copies the document into [target]; a failed copy leaves no partial file behind. */
    fun stage(documentPath: String, target: File) {
        val input = context.contentResolver.openInputStream(SafHelper.parseUri(documentPath))
            ?: throw IOException("Cannot read $documentPath")
        try {
            input.use { source -> target.outputStream().use { source.copyTo(it) } }
        } catch (e: IOException) {
            // The caller never receives the file on failure, so nothing else would delete it.
            target.delete()
            throw e
        }
    }

    /** Replaces the document's bytes with [edited]; the old bytes come back when the write fails. */
    fun overwrite(documentPath: String, edited: File) {
        ContentUriOverwriter.overwrite(
            context.contentResolver,
            SafHelper.parseUri(documentPath),
            edited.readBytes(),
            File(context.filesDir, BACKUP_DIR),
        )
    }

    /**
     * Writes [file] as a new document called [name] (suffixed when taken) in the folder of [documentPath],
     * or in [rootTreePath] when the provider cannot name that folder.
     * @return the URI of the document that was created.
     */
    suspend fun placeBeside(documentPath: String, file: File, name: String, rootTreePath: String? = null): String {
        val folderUri = SafDocumentParent.of(context, SafHelper.parseUri(documentPath))
            ?: rootTreePath?.let { folderDocumentOf(SafHelper.parseUri(it)) }
            ?: throw IOException("The folder of $documentPath is unknown")
        val folder = SafSiblingFolder(context.contentResolver, folderUri)
        return folder.write(file, freeName(folder, name))
    }

    /** A tree URI names its root folder; a tree-based document URI already names the folder itself. */
    private fun folderDocumentOf(uri: Uri): Uri? {
        val segments = uri.pathSegments.size
        return when {
            !SafDocumentParent.isTreeBased(uri) || segments < TREE_SEGMENTS -> null
            segments >= DOCUMENT_SEGMENTS -> uri
            else -> DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
        }
    }

    private suspend fun freeName(folder: SiblingFolder, name: String): String {
        val stem = name.substringBeforeLast('.', name)
        val tail = name.removePrefix(stem)
        var candidate = name
        var ordinal = 1
        while (folder.contains(candidate)) {
            candidate = "$stem-$ordinal$tail"
            ordinal++
        }
        return candidate
    }

    private companion object {
        const val FALLBACK_NAME = "image"
        const val BACKUP_DIR = "image_edit_backup"

        /** `tree/<treeId>`. */
        const val TREE_SEGMENTS = 2

        /** `tree/<treeId>/document/<documentId>`. */
        const val DOCUMENT_SEGMENTS = 4
    }
}
