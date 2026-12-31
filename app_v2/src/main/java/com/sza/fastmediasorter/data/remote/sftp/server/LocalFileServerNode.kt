package com.sza.fastmediasorter.data.remote.sftp.server

import android.os.Build
import androidx.annotation.RequiresApi
import java.io.File
import java.io.IOException
import java.nio.channels.SeekableByteChannel
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.StandardOpenOption

/**
 * Production [SftpServerNode] over a local filesystem directory or file (internal storage, removable SD card,
 * or local P10a custom folder).
 *
 * Every lookup, listing, mutation, and channel open enforces [SftpPathConfinement] against [rootCanonical]
 * (rejecting `..` traversal, prefix collisions, symlink escapes, and app-private/Keystore directories) and
 * narrowest-rule [readOnly] across [readOnlyRules].
 */
@RequiresApi(Build.VERSION_CODES.O)
class LocalFileServerNode private constructor(
    private val file: File,
    private val rootCanonical: File,
    private val confinement: SftpPathConfinement,
    private val mountReadOnly: Boolean,
    private val displayNameOverride: String?,
    private val readOnlyRules: List<SftpPathConfinement.ReadOnlyRule>,
) : SftpServerNode {

    override val name: String get() = displayNameOverride ?: file.name
    override val isDirectory: Boolean get() = file.isDirectory && !confinement.isExcluded(file)
    override val length: Long get() = if (file.isFile) file.length() else 0L
    override val lastModified: Long get() = file.lastModified()
    override val canonicalPath: String? get() = confinement.canonicalOrNull(file)?.path
    override val isSymbolicLink: Boolean get() = isNioSymbolicLink(file) || confinement.isSymbolicLink(file)
    override val readOnly: Boolean get() = effectiveReadOnly(file)
    override val canWrite: Boolean get() = !readOnly && file.canWrite()

    override fun listChildren(): List<SftpServerNode> {
        if (!file.isDirectory) return emptyList()
        val entries = file.listFiles().orEmpty()
        return entries
            .sortedBy(File::getName)
            .mapNotNull { child ->
                try {
                    val resolved = confinement.resolveExistingChild(rootCanonical, file, child.name)
                        ?: return@mapNotNull null
                    childNode(resolved)
                } catch (_: AccessDeniedException) {
                    // Symlinks escaping root or pointing into excluded directories are never listed.
                    null
                }
            }
    }

    override fun findChild(name: String): SftpServerNode? {
        val candidate = File(file, name)
        if (isNioSymbolicLink(candidate) && !candidate.exists()) {
            throw AccessDeniedException(name, null, DANGLING_SYMLINK_REASON)
        }
        val resolved = confinement.resolveExistingChild(rootCanonical, file, name) ?: return null
        return childNode(resolved)
    }

    override fun createDirectory(name: String): SftpServerNode? {
        if (readOnly || !file.isDirectory) return null
        val target = confinement.verifyNewChildTarget(rootCanonical, file, name)
        if (confinement.isReadOnly(target, readOnlyRules)) {
            throw AccessDeniedException(target.path, null, READ_ONLY_REASON)
        }
        return if (target.mkdir()) childNode(target) else null
    }

    override fun createFile(name: String): SftpServerNode? {
        if (readOnly || !file.isDirectory) return null
        val target = confinement.verifyNewChildTarget(rootCanonical, file, name)
        if (confinement.isReadOnly(target, readOnlyRules)) {
            throw AccessDeniedException(target.path, null, READ_ONLY_REASON)
        }
        val created = try {
            target.createNewFile()
        } catch (_: IOException) {
            false
        }
        return if (created) childNode(target) else null
    }

    override fun delete(): Boolean {
        val canonical = if (!readOnly) verifyCurrentConfined() else null
        return canonical != null && canonical != rootCanonical && canonical.delete()
    }

    override fun renameTo(newName: String): SftpServerNode? {
        val canonical = if (!readOnly) verifyCurrentConfined() else null
        val parent = canonical?.takeIf { it != rootCanonical }?.parentFile
        return if (canonical != null && parent != null) {
            val target = confinement.verifyNewChildTarget(rootCanonical, parent, newName)
            if (confinement.isReadOnly(target, readOnlyRules)) {
                throw AccessDeniedException(target.path, null, READ_ONLY_REASON)
            }
            if (canonical.renameTo(target)) childNode(target) else null
        } else {
            null
        }
    }

    override fun moveTo(newParent: SftpServerNode): SftpServerNode? {
        val destination = (newParent as? LocalFileServerNode)?.takeIf { !readOnly && !it.readOnly }
        val canonical = if (destination != null) verifyCurrentConfined() else null
        return if (destination != null && canonical != null && canonical != rootCanonical) {
            val destinationDir = destination.verifyCurrentConfined()
            val target = destination.confinement.verifyNewChildTarget(
                destination.rootCanonical,
                destinationDir,
                canonical.name,
            )
            if (destination.confinement.isReadOnly(target, destination.readOnlyRules)) {
                throw AccessDeniedException(target.path, null, READ_ONLY_REASON)
            }
            if (canonical.renameTo(target)) destination.childNode(target) else null
        } else {
            null
        }
    }

    override fun setLastModified(lastModifiedMillis: Long): Boolean {
        val canonical = verifyCurrentConfined()
        if (effectiveReadOnly(canonical)) {
            throw AccessDeniedException(canonical.path, null, READ_ONLY_REASON)
        }
        return canonical.setLastModified(lastModifiedMillis)
    }

    override fun openChannel(mode: SftpServerNode.ChannelMode): SeekableByteChannel {
        val canonical = verifyCurrentConfined()
        if (mode != SftpServerNode.ChannelMode.READ && effectiveReadOnly(canonical)) {
            throw AccessDeniedException(canonical.path, null, READ_ONLY_REASON)
        }
        val options = when (mode) {
            SftpServerNode.ChannelMode.READ -> setOf(StandardOpenOption.READ)
            SftpServerNode.ChannelMode.WRITE -> setOf(StandardOpenOption.WRITE)
            SftpServerNode.ChannelMode.TRUNCATE ->
                setOf(StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)
            SftpServerNode.ChannelMode.APPEND -> setOf(StandardOpenOption.WRITE, StandardOpenOption.APPEND)
        }
        return Files.newByteChannel(canonical.toPath(), options)
    }

    private fun verifyCurrentConfined(): File {
        val canonical = confinement.canonicalOrNull(file)
            ?: throw AccessDeniedException(file.path, null, UNRESOLVABLE_REASON)
        if (!confinement.isWithin(rootCanonical, canonical) || confinement.isExcluded(canonical)) {
            throw AccessDeniedException(file.path, null, OUTSIDE_ROOT_REASON)
        }
        return canonical
    }

    private fun effectiveReadOnly(target: File): Boolean =
        mountReadOnly || !target.canWrite() || confinement.isReadOnly(target, readOnlyRules)

    private fun childNode(canonicalChild: File): LocalFileServerNode = LocalFileServerNode(
        file = canonicalChild,
        rootCanonical = rootCanonical,
        confinement = confinement,
        mountReadOnly = mountReadOnly,
        displayNameOverride = null,
        readOnlyRules = readOnlyRules,
    )

    companion object {
        private const val READ_ONLY_REASON = "offered entry is read-only"
        private const val OUTSIDE_ROOT_REASON = "path escapes the offered root"
        private const val UNRESOLVABLE_REASON = "path could not be canonicalized"
        private const val DANGLING_SYMLINK_REASON = "unresolved symbolic link refused"

        /**
         * Creates a confined root node for [rootDir], or returns null when [rootDir] does not exist,
         * is not a directory, is unreadable, or is inside an excluded app-private/Keystore path.
         */
        fun createRoot(
            rootDir: File,
            confinement: SftpPathConfinement,
            readOnly: Boolean = false,
            displayName: String? = null,
            readOnlyRules: List<SftpPathConfinement.ReadOnlyRule> = emptyList(),
        ): LocalFileServerNode? {
            val canonical = confinement.canonicalOrNull(rootDir)
            val usable = canonical != null &&
                canonical.isDirectory &&
                canonical.canRead() &&
                !confinement.isExcluded(rootDir) &&
                !confinement.isExcluded(canonical)
            return if (usable) {
                val resolved = requireNotNull(canonical)
                LocalFileServerNode(
                    file = resolved,
                    rootCanonical = resolved,
                    confinement = confinement,
                    mountReadOnly = readOnly,
                    displayNameOverride = displayName?.takeIf(String::isNotBlank),
                    readOnlyRules = readOnlyRules,
                )
            } else {
                null
            }
        }

        private fun isNioSymbolicLink(file: File): Boolean = try {
            Files.isSymbolicLink(file.toPath())
        } catch (_: SecurityException) {
            true
        } catch (_: UnsupportedOperationException) {
            false
        }
    }
}
