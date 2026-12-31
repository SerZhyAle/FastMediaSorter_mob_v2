package com.sza.fastmediasorter.core.logging

import java.io.File

/** How one source file reached the archive; the review names every state that is not a whole copy. */
enum class LogEntryState { INCLUDED, TRUNCATED, OMITTED, UNREADABLE }

/**
 * One line of the archive inventory. [sourceBytes] is the size of the file on disk before redaction and
 * truncation, so a shortened or omitted entry still tells the reader how much was there.
 */
data class LogArchiveEntry(
    val name: String,
    val sourceBytes: Long,
    val state: LogEntryState,
)

/** A built archive in the cache together with what went into it, in archive order. */
data class LogArchive(
    val file: File,
    val entries: List<LogArchiveEntry>,
)
