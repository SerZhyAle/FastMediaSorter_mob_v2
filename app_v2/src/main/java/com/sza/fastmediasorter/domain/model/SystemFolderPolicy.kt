package com.sza.fastmediasorter.domain.model

import java.util.Locale

/**
 * Identifies Windows system and hidden folders on remote drives so Browse hides them by default
 * and never exposes destructive operations (move, rename, delete) on them.
 */
object SystemFolderPolicy {

    private const val FOUND_PREFIX = "found."
    private const val FOUND_DIGITS_LENGTH = 3

    private val KNOWN_SYSTEM_FOLDER_NAMES = setOf(
        "\$recycle.bin",
        "\$winreagent",
        "\$sysreset",
        "\$getcurrent",
        "\$windows.~bt",
        "\$windows.~ws",
        "system volume information",
        "msdownld.tmp",
        "recycler",
        "recovery",
        "config.msi",
        "msocache",
        "documents and settings",
        "perflogs",
        "programdata",
        "windows.old",
    )

    /** Returns true when [file] is a directory flagged system/hidden or matching a known Windows system name. */
    fun isSystemFolder(file: MediaFile): Boolean =
        file.isDirectory && (
            file.attributes?.let { it.system || it.hidden } == true ||
                isKnownSystemFolderName(file.name)
            )

    /** Returns true when [name] matches a known Windows system folder name or `found.NNN`. */
    fun isKnownSystemFolderName(name: String): Boolean {
        val normalized = name.trim().lowercase(Locale.ROOT)
        val suffix = normalized.removePrefix(FOUND_PREFIX)
        return normalized in KNOWN_SYSTEM_FOLDER_NAMES ||
            (
                normalized.startsWith(FOUND_PREFIX) &&
                    suffix.length == FOUND_DIGITS_LENGTH &&
                    suffix.all { it.isDigit() }
                )
    }
}
