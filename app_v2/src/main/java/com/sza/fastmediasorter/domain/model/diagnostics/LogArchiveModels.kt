package com.sza.fastmediasorter.domain.model.diagnostics

import android.net.Uri
import com.sza.fastmediasorter.core.logging.LogArchive

/** Outcome of packing the log set for the pre-send review; an empty set and a failed build stay apart. */
sealed interface LogArchiveBuildResult {
    /**
     * [uri] is the content:// address another app reads the archive through; null sends text only.
     * [archiveBytes] is measured on IO while building so UI code never stats the archive file on Main.
     */
    data class Built(
        val archive: LogArchive,
        val uri: Uri?,
        val archiveBytes: Long = 0L,
    ) : LogArchiveBuildResult
    data object NoLogs : LogArchiveBuildResult
    data object Failed : LogArchiveBuildResult
}

/** The text of one archive entry; [partial] says only its end is shown. */
data class LogEntryPreview(val text: String, val partial: Boolean)
