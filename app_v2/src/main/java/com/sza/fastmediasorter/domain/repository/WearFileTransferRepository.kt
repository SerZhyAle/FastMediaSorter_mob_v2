package com.sza.fastmediasorter.domain.repository

import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.WearFileTransferOutcome
import com.sza.fastmediasorter.domain.model.WearFileTransferState
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.util.UUID

/**
 * S1861: owner of every in-flight phone -> watch file transfer.
 *
 * Bound as a `@Singleton` in `SingletonComponent` and driven from an application-level scope, so a
 * transfer survives the screen that started it - a 32 MB send must not die because the user backed
 * out of the picker. It deliberately does not survive process death: no foreground service is
 * started for it (ADR of the tactical plan, phase 1 section 4).
 *
 * Mounted per flavor exactly like [WearableDataLayerRepository] - the real implementation lives in
 * `src/wearGms`, the inert twin in `src/wearStub`, so `src/main` carries no build-variant check.
 */
interface WearFileTransferRepository {

    /** The whole queue as one snapshot; a late subscriber gets the current picture immediately. */
    val transfers: StateFlow<WearFileTransferState>

    /**
     * Queues [sourcePath] for delivery to the paired watch under [displayName] and returns the id
     * the queue entry can later be cancelled by.
     */
    fun enqueue(
        sourcePath: String,
        displayName: String,
        openNow: Boolean = false,
        requestId: String = UUID.randomUUID().toString(),
        mediaType: MediaType? = null
    ): String

    /** Awaits completion of byte transfer for [transferId] and returns its terminal outcome. */
    suspend fun awaitTransfer(transferId: String): WearFileTransferOutcome

    /**
     * Stops the queued or running transfer [transferId].
     *
     * Cancellation is a call and not an unsubscribe: the collector is a screen that comes and goes,
     * while the transfer belongs to the application scope, so dropping the subscription must never be
     * read as "stop sending".
     */
    fun cancel(transferId: String)

    /** Drops finished entries from the queue snapshot once the user has seen their outcome. */
    fun clearFinished()

    /**
     * The opposite direction: writes the watch file addressed by [watchPath] (see
     * [com.sza.fastmediasorter.domain.transfer.WatchFilePath]) into [destination].
     *
     * Not queued like a send: the caller waits for the bytes, and cancelling it cancels the transfer.
     * [onBytes] reports the received and the total byte count, the total being 0 while unknown.
     *
     * @throws com.sza.fastmediasorter.domain.model.WatchFilesException naming why the file did not
     *   arrive; nothing is left at [destination] then.
     */
    suspend fun fetchFromWatch(
        watchPath: String,
        destination: File,
        onBytes: suspend (Long, Long) -> Unit = { _, _ -> }
    )
}
