package com.sza.fastmediasorter.data.remote.sftp.server

import android.content.Context
import android.os.Build
import java.io.File
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException

/**
 * Strict canonical path confinement and narrowest-rule `readOnly` enforcement for the embedded SFTP server
 * (`REMOTE-CONTROL` 0.29 rule 33 P10a/P11).
 *
 * Resolves canonical targets per path segment, rejects `..` traversal, prefix collisions (`/root` vs `/root2`),
 * symlink escapes (including intermediate and dangling symlinks), and app-private / Keystore directories.
 */
class SftpPathConfinement(
    excludedRoots: List<File>,
    private val excludedPathPrefixes: List<String> = DEFAULT_EXCLUDED_PREFIXES,
    private val canonicalize: (File) -> File = { it.canonicalFile },
    private val isSymbolicLinkCheck: (File) -> Boolean = { file -> defaultIsSymbolicLink(file, canonicalize) },
) {

    /** One P10a read-only rule anchored at a canonical filesystem root. */
    data class ReadOnlyRule(val canonicalRoot: File, val readOnly: Boolean)

    sealed interface ConfinedTarget {
        data class Existing(val canonical: File) : ConfinedTarget
        data class Absent(val parentCanonical: File, val name: String) : ConfinedTarget
    }

    private val excludedCanonicalRoots: List<File> = excludedRoots.mapNotNull(::canonicalOrNull).distinct()

    fun canonicalOrNull(file: File): File? = try {
        canonicalize(file)
    } catch (_: IOException) {
        null
    }

    fun isSymbolicLink(file: File): Boolean = try {
        isSymbolicLinkCheck(file)
    } catch (_: IOException) {
        true
    } catch (_: SecurityException) {
        true
    }

    /**
     * Prefix-collision-safe containment check: `/storage/emulated/0` contains `/storage/emulated/0/DCIM`
     * but never `/storage/emulated/02` or `/storage/emulated/0_secret`.
     */
    fun isWithin(rootCanonical: File, targetCanonical: File): Boolean {
        val rootPath = normalizeSeparators(rootCanonical.path)
        val targetPath = normalizeSeparators(targetCanonical.path)
        if (rootPath == File.separator) {
            return targetPath.startsWith(File.separator)
        }
        return targetPath == rootPath || targetPath.startsWith(rootPath + File.separatorChar)
    }

    /**
     * True when [file] (or its canonical target) lies inside any excluded app-private or Keystore directory.
     */
    fun isExcluded(file: File): Boolean {
        val candidates = buildList {
            add(file)
            canonicalOrNull(file)?.let(::add)
        }
        return candidates.any { candidate ->
            excludedCanonicalRoots.any { excluded -> isWithin(excluded, candidate) } ||
                matchesExcludedPrefix(candidate.path)
        }
    }

    /** True when [path] is an absolute filesystem path allowed to be offered as a P10a root. */
    fun isPathAllowedAsOfferedRoot(path: String): Boolean {
        val file = if (path.isNotBlank() && path.indexOf(NUL) < 0) File(path) else null
        val canonical = file?.takeIf(File::isAbsolute)?.let(::canonicalOrNull)
        return file != null && canonical != null && !isExcluded(file) && !isExcluded(canonical)
    }

    /** Rejects empty, `.`, `..`, NUL, and path-separator smuggling in a single segment. */
    fun validateSegment(segment: String, fullPath: String = segment) {
        val invalid = segment.isEmpty() ||
            segment == CURRENT ||
            segment == PARENT ||
            segment.indexOf(NUL) >= 0 ||
            segment.indexOf(POSIX_SEPARATOR) >= 0 ||
            segment.indexOf(WINDOWS_SEPARATOR) >= 0
        if (invalid) {
            throw AccessDeniedException(fullPath, null, REASON_INVALID_SEGMENT)
        }
    }

    /** Verifies that [rootCanonical] itself is not an excluded app-private or Keystore directory. */
    fun verifyRootAllowed(rootCanonical: File, displayPath: String = rootCanonical.path) {
        if (isExcluded(rootCanonical)) {
            throw AccessDeniedException(displayPath, null, REASON_EXCLUDED_DIR)
        }
    }

    /**
     * Resolves one child [segment] under [parentCanonical] confined to [rootCanonical].
     *
     * Returns the canonical target [File] when present and confined, or null when absent and not a symlink.
     * Throws [AccessDeniedException] on invalid segment, symlink escape, dangling symlink, prefix collision,
     * or excluded app-private/Keystore target.
     */
    private fun deny(segment: String, reason: String): Nothing =
        throw AccessDeniedException(segment, null, reason)

    private fun missing(segments: List<String>): Nothing =
        throw NoSuchFileException(segments.joinToString("/"))

    fun resolveExistingChild(rootCanonical: File, parentCanonical: File, segment: String): File? {
        validateSegment(segment)
        verifyRootAllowed(rootCanonical)
        if (!isWithin(rootCanonical, parentCanonical) || isExcluded(parentCanonical)) {
            deny(segment, REASON_OUTSIDE_ROOT)
        }
        val candidate = File(parentCanonical, segment)
        val symlink = isSymbolicLink(candidate)
        return if (!candidate.exists() && !symlink) {
            if (isExcluded(candidate)) deny(segment, REASON_EXCLUDED_DIR)
            null
        } else {
            val resolved = canonicalOrNull(candidate) ?: deny(segment, REASON_UNRESOLVABLE_TARGET)
            when {
                symlink && !resolved.exists() -> deny(segment, REASON_DANGLING_SYMLINK)
                !isWithin(rootCanonical, resolved) -> deny(segment, REASON_SYMLINK_ESCAPE)
                isExcluded(candidate) || isExcluded(resolved) -> deny(segment, REASON_EXCLUDED_DIR)
                else -> resolved
            }
        }
    }

    /**
     * Walks [segments] one by one from [rootCanonical], resolving canonical targets per segment.
     */
    fun resolvePathSegments(
        rootCanonical: File,
        segments: List<String>,
        allowAbsentLeaf: Boolean,
    ): ConfinedTarget {
        verifyRootAllowed(rootCanonical)
        if (segments.isEmpty()) return ConfinedTarget.Existing(rootCanonical)
        var current = rootCanonical
        for (index in 0 until segments.lastIndex) {
            val next = resolveExistingChild(rootCanonical, current, segments[index]) ?: missing(segments)
            if (!next.isDirectory) missing(segments)
            current = next
        }
        val leafName = segments.last()
        val leaf = resolveExistingChild(rootCanonical, current, leafName)
        return when {
            leaf != null -> ConfinedTarget.Existing(leaf)
            allowAbsentLeaf -> {
                verifyNewChildTarget(rootCanonical, current, leafName)
                ConfinedTarget.Absent(current, leafName)
            }
            else -> missing(segments)
        }
    }

    /**
     * Validates creating or moving an entry named [name] under [parentCanonical] inside [rootCanonical].
     * Rejects invalid names, symlink destinations escaping root, and excluded app-private/Keystore paths.
     */
    fun verifyNewChildTarget(rootCanonical: File, parentCanonical: File, name: String): File {
        validateSegment(name)
        verifyRootAllowed(rootCanonical)
        if (!isWithin(rootCanonical, parentCanonical) || isExcluded(parentCanonical)) {
            deny(name, REASON_OUTSIDE_ROOT)
        }
        val target = File(parentCanonical, name)
        if (isSymbolicLink(target)) {
            val resolved = canonicalOrNull(target) ?: deny(name, REASON_DANGLING_SYMLINK)
            if (!isWithin(rootCanonical, resolved) || isExcluded(resolved)) {
                deny(name, REASON_SYMLINK_ESCAPE)
            }
        }
        val canonicalTarget = canonicalOrNull(target) ?: target
        if (!isWithin(rootCanonical, canonicalTarget)) deny(name, REASON_OUTSIDE_ROOT)
        if (isExcluded(target) || isExcluded(canonicalTarget)) deny(name, REASON_EXCLUDED_DIR)
        return canonicalTarget
    }

    /**
     * Narrowest-rule `readOnly`: returns true if ANY rule in [rules] whose canonical root contains
     * [targetCanonical] marks it read-only. This ensures a read-only folder inside a writable storage
     * stays read-only even when traversed via the parent storage mount, and a read-only ancestor cannot
     * be widened by an overlapping child entry.
     */
    fun isReadOnly(targetCanonical: File, rules: List<ReadOnlyRule>): Boolean {
        if (rules.isEmpty()) return false
        val resolved = canonicalOrNull(targetCanonical) ?: targetCanonical
        return rules.any { rule -> rule.readOnly && isWithin(rule.canonicalRoot, resolved) }
    }

    private fun matchesExcludedPrefix(rawPath: String): Boolean {
        val posixPath = rawPath.replace(WINDOWS_SEPARATOR, POSIX_SEPARATOR).trimEnd(POSIX_SEPARATOR)
        return excludedPathPrefixes.any { prefix ->
            val normalizedPrefix = prefix.replace(WINDOWS_SEPARATOR, POSIX_SEPARATOR).trimEnd(POSIX_SEPARATOR)
            posixPath == normalizedPrefix || posixPath.startsWith("$normalizedPrefix$POSIX_SEPARATOR")
        }
    }

    private fun normalizeSeparators(path: String): String {
        val trimmed = path.trimEnd(File.separatorChar)
        return trimmed.ifEmpty { File.separator }
    }

    companion object {
        private const val NUL = '\u0000'
        private const val CURRENT = "."
        private const val PARENT = ".."
        private const val POSIX_SEPARATOR = '/'
        private const val WINDOWS_SEPARATOR = '\\'

        private const val REASON_INVALID_SEGMENT = "invalid path segment"
        private const val REASON_OUTSIDE_ROOT = "path escapes the offered root"
        private const val REASON_SYMLINK_ESCAPE = "symbolic link escapes the offered root"
        private const val REASON_DANGLING_SYMLINK = "unresolved symbolic link refused"
        private const val REASON_UNRESOLVABLE_TARGET = "path target could not be canonicalized"
        private const val REASON_EXCLUDED_DIR = "app-private and keystore directories are never exposed"

        private const val DB_PROBE_NAME = "fastmediasorter_v2.db"
        private const val SHARED_PREFS_DIR = "shared_prefs"

        val DEFAULT_EXCLUDED_PREFIXES: List<String> = listOf(
            "/data/misc/keystore",
            "/data/misc/keychain",
        )

        /**
         * Builds confinement excluding this app's private data directories (`files`, `shared_prefs`,
         * `databases`, `cache`, `no_backup`, `code_cache`) and Android Keystore system paths.
         */
        fun forContext(context: Context): SftpPathConfinement {
            val dataDir = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                context.dataDir
            } else {
                context.filesDir.parentFile
            }
            val excludedDirs = buildList {
                dataDir?.let { dir ->
                    add(dir)
                    add(File(dir, SHARED_PREFS_DIR))
                }
                add(context.filesDir)
                add(context.cacheDir)
                add(context.noBackupFilesDir)
                add(context.codeCacheDir)
                context.getDatabasePath(DB_PROBE_NAME).parentFile?.let(::add)
            }
            val pkg = context.packageName
            val prefixes = DEFAULT_EXCLUDED_PREFIXES + listOf(
                "/data/data/$pkg",
                "/data/user/0/$pkg",
                "/data/user_de/0/$pkg",
            )
            return SftpPathConfinement(
                excludedRoots = excludedDirs,
                excludedPathPrefixes = prefixes,
            )
        }

        private fun defaultIsSymbolicLink(file: File, canonicalize: (File) -> File): Boolean {
            val parent = file.parentFile
            val canonicalParent = parent?.let {
                try {
                    canonicalize(it)
                } catch (_: IOException) {
                    null
                }
            }
            return canonicalParent != null && differsFromCanonicalChild(canonicalParent, file, canonicalize)
        }

        private fun differsFromCanonicalChild(
            canonicalParent: File,
            file: File,
            canonicalize: (File) -> File,
        ): Boolean = try {
            canonicalize(file) != File(canonicalParent, file.name)
        } catch (_: IOException) {
            true
        }
    }
}
