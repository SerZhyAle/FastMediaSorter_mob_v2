package com.sza.fastmediasorter.domain.streams

/** One account of the marks sync with what it is doing now. */
data class StreamMarksRow(
    val key: String,
    val isDrive: Boolean,
    val displayName: String,
    val isEnabled: Boolean,
    val canTakePart: Boolean,
    val isGuest: Boolean,
    val state: StreamMarksAccountSyncState,
) {
    // Rule 29: displayName is an email, login or server address and must not reach a log line.
    override fun toString(): String = "StreamMarksRow(isDrive=$isDrive, isEnabled=$isEnabled, state=$state)"
}
