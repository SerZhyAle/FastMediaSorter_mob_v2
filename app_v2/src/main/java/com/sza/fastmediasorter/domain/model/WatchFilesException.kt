package com.sza.fastmediasorter.domain.model

import androidx.annotation.StringRes
import com.sza.fastmediasorter.R
import java.io.IOException

/**
 * Why the files of the paired watch could not be listed or fetched, with the text that names the cause.
 *
 * [isLinkLost] marks the reasons that hold for every other file as well, so a batch stops asking.
 */
enum class WatchFilesFailure(@StringRes val messageRes: Int, val isLinkLost: Boolean = false) {
    NOT_CONNECTED(R.string.paired_watch_not_connected, isLinkLost = true),

    /** The watch is there and its app stays silent: closed for good, not installed, or too old to know the question. */
    NO_ANSWER(R.string.watch_files_no_answer, isLinkLost = true),
    MEDIA_ACCESS_MISSING(R.string.watch_files_access_missing),
    NOT_FOUND(R.string.watch_files_gone),
    TOO_LARGE(R.string.watch_files_too_large),
    FAILED(R.string.watch_files_failed)
}

/**
 * An [IOException], because to a scan or a copy the watch is one more source that failed to answer.
 *
 * Only a missing watch says "unreachable": the browse screen reads that word as "mark the resource
 * offline", which would be wrong for a connected watch whose app merely has to be opened.
 */
class WatchFilesException(val reason: WatchFilesFailure) : IOException(
    if (reason == WatchFilesFailure.NOT_CONNECTED) "The watch is unreachable" else "Watch files: $reason"
)
