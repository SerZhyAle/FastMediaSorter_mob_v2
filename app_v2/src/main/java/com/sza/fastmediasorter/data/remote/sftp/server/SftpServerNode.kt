package com.sza.fastmediasorter.data.remote.sftp.server

import java.nio.channels.SeekableByteChannel

/**
 * One file or directory the embedded SFTP server can serve. The server's file system is written
 * against this seam rather than against SAF documents directly, so the whole SFTP stack - path
 * mapping, the NIO provider, MINA's subsystem - runs in a plain JVM test over a real directory.
 */
interface SftpServerNode {
    val name: String
    val isDirectory: Boolean
    val length: Long
    val lastModified: Long
    val canWrite: Boolean

    /** True when P10a or underlying storage denies mutations on this entry. */
    val readOnly: Boolean get() = !canWrite

    /** Canonical filesystem path when backed by local storage; null for opaque SAF documents. */
    val canonicalPath: String? get() = null

    /** True when the underlying filesystem entry is a symbolic link. */
    val isSymbolicLink: Boolean get() = false

    fun listChildren(): List<SftpServerNode>
    fun findChild(name: String): SftpServerNode?
    fun createDirectory(name: String): SftpServerNode?
    fun createFile(name: String): SftpServerNode?
    fun delete(): Boolean

    /** Renames in place; returns the node under its new name, or null when the provider refused. */
    fun renameTo(newName: String): SftpServerNode?

    /** Moves under [newParent] keeping the name; returns the moved node, or null when refused. */
    fun moveTo(newParent: SftpServerNode): SftpServerNode?

    /**
     * Applies [lastModifiedMillis] (epoch ms) to this entry. Returns false when the underlying
     * storage does not support changing timestamps; read-only entries throw AccessDeniedException.
     */
    fun setLastModified(lastModifiedMillis: Long): Boolean = false

    fun openChannel(mode: ChannelMode): SeekableByteChannel

    enum class ChannelMode(val safMode: String) {
        READ("r"),
        WRITE("rw"),
        TRUNCATE("rwt"),
        APPEND("wa"),
    }
}
