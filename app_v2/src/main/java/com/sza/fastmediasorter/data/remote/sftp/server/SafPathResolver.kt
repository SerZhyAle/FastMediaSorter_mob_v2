package com.sza.fastmediasorter.data.remote.sftp.server

import android.os.Build
import androidx.annotation.RequiresApi
import java.io.File
import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException

/**
 * Maps a virtual SFTP path onto the served roots (SAF trees or local P10a storages) - the server's chroot.
 *
 * The namespace is always the same shape, whatever the number of served roots: `/` is a read-only
 * virtual directory whose entries are the roots, each under its display name (a clash gets a
 * ` (2)`, ` (3)` suffix in order). One shape means a pairing code and a client bookmark stay
 * valid when the user adds a second folder later.
 *
 * Every path the server touches goes through [resolve]. A path that climbs above `/`, escapes its
 * mount root via symlink or prefix collision, or targets an excluded app-private/Keystore directory
 * is refused with [AccessDeniedException].
 */
@RequiresApi(Build.VERSION_CODES.O)
class SafPathResolver(
    roots: List<SftpServerNode>,
    private val confinement: SftpPathConfinement? = null,
    private val readOnlyRules: List<SftpPathConfinement.ReadOnlyRule> = emptyList(),
) {

    data class Mount(val name: String, val node: SftpServerNode)

    sealed interface Target {
        /** `/` itself: lists the mounts, accepts no writes. */
        object VirtualRoot : Target

        data class Existing(val node: SftpServerNode, val isMountRoot: Boolean) : Target

        /** The parent exists and is a directory; [name] is not in it yet. */
        data class Absent(val parent: SftpServerNode, val name: String) : Target
    }

    val mounts: List<Mount> = mountNames(roots.map(SftpServerNode::name)).zip(roots, ::Mount)

    /**
     * Resolves [path] to a [Target]. Throws [AccessDeniedException] for a path escaping the chroot
     * or targeting an excluded directory, and [NoSuchFileException] when an intermediate directory
     * is missing or is a file.
     */
    fun resolve(path: String): Target {
        val segments = normalize(path)
        return if (segments.isEmpty()) {
            Target.VirtualRoot
        } else {
            val mount = mounts.firstOrNull { it.name == segments.first() } ?: failMissing(path)
            val mountCanonical = mount.node.canonicalPath?.let(::File)
            if (confinement != null && mountCanonical != null) {
                confinement.verifyRootAllowed(mountCanonical, path)
            }
            val parent = walkIntermediate(mount, mountCanonical, segments, path)
            resolveLeaf(mount, mountCanonical, parent, segments, path)
        }
    }

    private fun walkIntermediate(
        mount: Mount,
        mountCanonical: File?,
        segments: List<String>,
        path: String,
    ): SftpServerNode {
        var current = mount.node
        for (index in 1 until segments.lastIndex) {
            val segment = segments[index]
            if (segment.indexOf(WINDOWS_SEPARATOR) >= 0) {
                throw AccessDeniedException(path, null, "invalid path separator in segment")
            }
            val next = current.findChild(segment)
                ?.takeIf(SftpServerNode::isDirectory)
                ?: failMissing(path)
            verifyConfinedChild(mountCanonical, next, path)
            current = next
        }
        return current
    }

    private fun failMissing(path: String): Nothing = throw NoSuchFileException(path)

    /** True when [target] cannot be modified under mount settings or narrowest-rule [readOnlyRules]. */
    fun isReadOnly(target: Target): Boolean = when (target) {
        Target.VirtualRoot -> true
        is Target.Existing -> target.isMountRoot || isNodeReadOnly(target.node)
        is Target.Absent -> isNodeReadOnly(target.parent) || isAbsentChildReadOnly(target.parent, target.name)
    }

    /** True when [node] itself is read-only by node state or narrowest-rule [readOnlyRules]. */
    fun isNodeReadOnly(node: SftpServerNode): Boolean {
        val path = node.canonicalPath
        return node.readOnly || !node.canWrite || (path != null && matchesReadOnlyRule(File(path)))
    }

    private fun resolveLeaf(
        mount: Mount,
        mountCanonical: File?,
        parent: SftpServerNode,
        segments: List<String>,
        fullPath: String,
    ): Target {
        if (segments.size == 1) return Target.Existing(mount.node, isMountRoot = true)
        val leafName = segments.last()
        if (leafName.indexOf(WINDOWS_SEPARATOR) >= 0) {
            throw AccessDeniedException(fullPath, null, "invalid path separator in segment")
        }
        val leaf = parent.findChild(leafName)
        return if (leaf != null) {
            verifyConfinedChild(mountCanonical, leaf, fullPath)
            Target.Existing(leaf, isMountRoot = false)
        } else {
            verifyAbsentChild(mountCanonical, parent, leafName, fullPath)
            Target.Absent(parent, leafName)
        }
    }

    private fun verifyConfinedChild(mountCanonical: File?, child: SftpServerNode, fullPath: String) {
        val guard = confinement ?: return
        val childPath = child.canonicalPath ?: return
        val childFile = File(childPath)
        if (mountCanonical != null && !guard.isWithin(mountCanonical, childFile)) {
            throw AccessDeniedException(fullPath, null, "canonical target escapes mount root")
        }
        if (guard.isExcluded(childFile)) {
            throw AccessDeniedException(fullPath, null, "excluded app-private or keystore directory")
        }
    }

    private fun verifyAbsentChild(
        mountCanonical: File?,
        parent: SftpServerNode,
        leafName: String,
        fullPath: String,
    ) {
        val guard = confinement ?: return
        val parentPath = parent.canonicalPath ?: return
        val parentFile = File(parentPath)
        val target = File(parentFile, leafName)
        if (mountCanonical != null && !guard.isWithin(mountCanonical, target)) {
            throw AccessDeniedException(fullPath, null, "target escapes mount root")
        }
        if (guard.isExcluded(target)) {
            throw AccessDeniedException(fullPath, null, "excluded app-private or keystore directory")
        }
    }

    private fun isAbsentChildReadOnly(parent: SftpServerNode, name: String): Boolean {
        val parentPath = parent.canonicalPath ?: return false
        return matchesReadOnlyRule(File(parentPath, name))
    }

    private fun matchesReadOnlyRule(target: File): Boolean {
        if (readOnlyRules.isEmpty()) return false
        val guard = confinement ?: SftpPathConfinement(emptyList())
        return guard.isReadOnly(target, readOnlyRules)
    }

    companion object {
        private const val SEPARATOR = '/'
        private const val WINDOWS_SEPARATOR = '\\'
        private const val CURRENT = "."
        private const val PARENT = ".."

        /**
         * Splits [path] into canonical segments. Empty and `.` segments vanish, `..` removes the
         * previous one, and a `..` with nothing left to remove is an escape. Percent sequences are
         * NOT decoded: SFTP paths are raw strings, so `%2e%2e` is a file literally named that.
         */
        fun normalize(path: String): List<String> {
            if (path.indexOf(NUL) >= 0) throw AccessDeniedException(path, null, "NUL in path")
            val result = ArrayDeque<String>()
            for (segment in path.split(SEPARATOR)) {
                when (segment) {
                    "", CURRENT -> Unit
                    PARENT -> if (result.isEmpty()) {
                        throw AccessDeniedException(path, null, "path escapes the server root")
                    } else {
                        result.removeLast()
                    }
                    else -> result.addLast(segment)
                }
            }
            return result.toList()
        }

        /** Display names for the mounts, unique in pick order; a blank name becomes `folder`. */
        fun mountNames(names: List<String>): List<String> {
            val taken = mutableSetOf<String>()
            return names.map { raw ->
                val base = raw.replace(SEPARATOR, '_').ifBlank { FALLBACK_MOUNT_NAME }
                var candidate = base
                var suffix = FIRST_DUPLICATE_SUFFIX
                while (!taken.add(candidate)) {
                    candidate = "$base ($suffix)"
                    suffix++
                }
                candidate
            }
        }

        private const val NUL = '\u0000'
        private const val FALLBACK_MOUNT_NAME = "folder"
        private const val FIRST_DUPLICATE_SUFFIX = 2
    }
}
