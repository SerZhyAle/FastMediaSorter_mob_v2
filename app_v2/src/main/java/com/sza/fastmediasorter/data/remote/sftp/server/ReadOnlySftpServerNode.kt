package com.sza.fastmediasorter.data.remote.sftp.server

import java.nio.channels.SeekableByteChannel
import java.nio.file.AccessDeniedException

/**
 * Wraps any [SftpServerNode] (such as a SAF tree root) to apply a custom P10a display name and/or enforce
 * `readOnly` across the whole subtree.
 */
class ReadOnlySftpServerNode(
    private val delegate: SftpServerNode,
    private val forceReadOnly: Boolean = true,
    private val displayNameOverride: String? = null,
) : SftpServerNode {

    override val name: String get() = displayNameOverride ?: delegate.name
    override val isDirectory: Boolean get() = delegate.isDirectory
    override val length: Long get() = delegate.length
    override val lastModified: Long get() = delegate.lastModified
    override val canonicalPath: String? get() = delegate.canonicalPath
    override val isSymbolicLink: Boolean get() = delegate.isSymbolicLink
    override val readOnly: Boolean get() = forceReadOnly || delegate.readOnly
    override val canWrite: Boolean get() = !readOnly && delegate.canWrite

    override fun listChildren(): List<SftpServerNode> =
        delegate.listChildren().map(::wrapChild)

    override fun findChild(name: String): SftpServerNode? =
        delegate.findChild(name)?.let(::wrapChild)

    override fun createDirectory(name: String): SftpServerNode? =
        if (readOnly) null else delegate.createDirectory(name)?.let(::wrapChild)

    override fun createFile(name: String): SftpServerNode? =
        if (readOnly) null else delegate.createFile(name)?.let(::wrapChild)

    override fun delete(): Boolean =
        if (readOnly) false else delegate.delete()

    override fun renameTo(newName: String): SftpServerNode? =
        if (readOnly) null else delegate.renameTo(newName)?.let(::wrapChild)

    override fun moveTo(newParent: SftpServerNode): SftpServerNode? {
        if (readOnly || newParent.readOnly) return null
        val targetDelegate = (newParent as? ReadOnlySftpServerNode)?.delegate ?: newParent
        return delegate.moveTo(targetDelegate)?.let(::wrapChild)
    }

    override fun setLastModified(lastModifiedMillis: Long): Boolean {
        if (readOnly) {
            throw AccessDeniedException(name, null, READ_ONLY_REASON)
        }
        return delegate.setLastModified(lastModifiedMillis)
    }

    override fun openChannel(mode: SftpServerNode.ChannelMode): SeekableByteChannel {
        if (readOnly && mode != SftpServerNode.ChannelMode.READ) {
            throw AccessDeniedException(name, null, READ_ONLY_REASON)
        }
        return delegate.openChannel(mode)
    }

    private fun wrapChild(child: SftpServerNode): SftpServerNode =
        if (forceReadOnly) ReadOnlySftpServerNode(child, forceReadOnly = true, displayNameOverride = null) else child

    private companion object {
        const val READ_ONLY_REASON = "offered entry is read-only"
    }
}
