package com.sza.fastmediasorter.data.remote.sftp.server

import android.os.Build
import android.provider.DocumentsContract
import androidx.annotation.RequiresApi
import java.io.FileNotFoundException
import java.nio.channels.SeekableByteChannel

/**
 * [SftpServerNode] over one document of a [SafDocumentTree]. A node taken from a listing answers every
 * attribute from [listedRow], without a query; the tree itself, which has neither a row nor a
 * [folderId], reads its own.
 *
 * Channels come from `openFileDescriptor`, not from `openInputStream`: for the local storage provider
 * the descriptor is a real file, so the resulting [java.nio.channels.FileChannel] seeks both ways and
 * SFTP clients that read or resume at an offset work. A provider that hands back a pipe instead makes
 * a seek fail with an I/O error, which the client reports as a failed transfer.
 */
@RequiresApi(Build.VERSION_CODES.O)
internal class SafTreeServerNode(
    private val tree: SafDocumentTree,
    private val folderId: String? = null,
    private val listedRow: SafDocumentRow? = null,
) : SftpServerNode {

    private val documentId: String = listedRow?.documentId ?: tree.rootId
    private val row: SafDocumentRow get() = listedRow ?: tree.root()

    override val name: String get() = row.name
    override val isDirectory: Boolean get() = row.isDirectory
    override val length: Long get() = row.length
    override val lastModified: Long get() = row.lastModified
    override val canWrite: Boolean get() = row.canWrite

    override fun listChildren(): List<SftpServerNode> = tree.children(documentId).map(::childOf)

    override fun findChild(name: String): SftpServerNode? = tree.child(documentId, name)?.let(::childOf)

    override fun createDirectory(name: String): SftpServerNode? =
        tree.create(documentId, DocumentsContract.Document.MIME_TYPE_DIR, name)?.let(::childOf)

    // octet-stream carries no extension mapping, so the provider keeps the client's file name verbatim.
    override fun createFile(name: String): SftpServerNode? =
        tree.create(documentId, BINARY_MIME_TYPE, name)?.let(::childOf)

    override fun delete(): Boolean = tree.delete(documentId)

    override fun renameTo(newName: String): SftpServerNode? =
        tree.rename(documentId, newName)?.let { SafTreeServerNode(tree, folderId, it) }

    override fun moveTo(newParent: SftpServerNode): SftpServerNode? {
        val target = newParent as? SafTreeServerNode
        if (folderId == null || target == null) return null
        return tree.move(documentId, folderId, target.tree, target.documentId)?.let(target::childOf)
    }

    override fun openChannel(mode: SftpServerNode.ChannelMode): SeekableByteChannel = when {
        mode == SftpServerNode.ChannelMode.READ -> tree.openForRead(documentId)
        folderId != null -> tree.openForWrite(documentId, folderId, mode)
        else -> throw FileNotFoundException("A shared folder has no content of its own")
    }

    private fun childOf(child: SafDocumentRow): SafTreeServerNode = SafTreeServerNode(tree, documentId, child)

    private companion object {
        const val BINARY_MIME_TYPE = "application/octet-stream"
    }
}
