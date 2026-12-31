package com.sza.fastmediasorter.data.transfer.local

import java.io.OutputStream

/**
 * Open, write-once sink to a local destination.
 *
 * **Lifecycle contract** - caller must invoke **exactly one** of [commit] or
 * [abort] after writing finishes (success or failure). The sink closes
 * [outputStream] internally during `commit`/`abort` - the caller does not
 * close it directly.
 *
 * **Atomicity** - external observers (MediaStore, gallery, media player)
 * must not see the destination until [commit] succeeds. For MediaStore-backed
 * sinks this is realized via `IS_PENDING = 1` on insert and `IS_PENDING = 0`
 * on commit. For raw filesystem sinks atomicity is the caller's concern
 * (typically wrapped in [com.sza.fastmediasorter.data.transfer.AtomicFileOperationStrategy]).
 *
 * See strategic spec S0231 §5.1 (writer/sink pair) and ADR-2.
 */
interface LocalSink {

    /** Stream the caller writes bytes into. Closed by the sink. */
    val outputStream: OutputStream

    /**
     * Publish the sink. Closes [outputStream], makes the destination visible
     * to external observers, and returns the final user-visible path/URI.
     * When the close or the publish fails, the sink cleans up as [abort] does
     * and returns the failure; a partial file is never reported as saved.
     */
    suspend fun commit(): Result<String>

    /**
     * Publishes the sink and best-effort applies [lastModifiedMs] (epoch ms) where storage allows.
     * Invokes [onDateNotPreserved] if the timestamp could not be kept; never fails a committed write.
     */
    suspend fun commitWithTimestamp(
        lastModifiedMs: Long?,
        onDateNotPreserved: (() -> Unit)? = null,
    ): Result<String> = commit()

    /**
     * Discard the sink. Best-effort cleanup: closes [outputStream] (swallowing
     * exceptions), removes any partial filesystem entry, and deletes any
     * pending MediaStore record.
     */
    suspend fun abort()
}
