package com.sza.fastmediasorter.wear.service.helpers

import com.sza.fastmediasorter.wear.domain.model.WearMediaFile
import com.sza.fastmediasorter.wear.domain.playback.NetworkAudioCopy
import com.sza.fastmediasorter.wear.domain.repository.PlaybackSetManager
import com.sza.fastmediasorter.wear.domain.repository.SelectedMedia
import com.sza.fastmediasorter.wear.ui.player.helpers.NetworkAudioTrackManager
import com.sza.fastmediasorter.wear.ui.player.helpers.nextNetworkAudioPrefetchSelection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * FMSAND-5579: opens tracks chosen from the playback set while [WearPlaybackService] runs without a screen.
 *
 * A local file or direct stream plays straight from its uri; a network file (SMB, FTP, SFTP) cannot, because no
 * watch Media3 data source reads those schemes directly. It goes through the same growing-copy and prefetch path
 * as the audio screen, keeping the service in a ring-less waiting state until the first bytes arrive so an idle
 * player in between does not end the background session. Main thread only.
 */
class WearBackgroundTrackManager(
    private val scope: CoroutineScope,
    private val playbackSetManager: PlaybackSetManager,
    private val networkTrack: NetworkAudioTrackManager,
    private val host: Host
) {

    interface Host {
        fun onStartWaiting(file: WearMediaFile, sourceId: String)
        fun onPlayDirect(file: WearMediaFile)
        fun onPlayNetworkCopy(file: WearMediaFile, copy: NetworkAudioCopy, sourceId: String)
        fun onLoadFailed(file: WearMediaFile, error: Throwable)
    }

    var networkSourceId: String? = null
        private set

    var isWaitingForNetworkTrack: Boolean = false
        private set

    val copiedBytes: Long
        get() = networkTrack.copiedBytes

    private var loadJob: Job? = null
    private var prefetchJob: Job? = null

    /**
     * Adopts the handed-off copy (if any), remembers the set's [sourceId], and prefetches the successor once the
     * current copy finishes writing.
     */
    fun onHandedOffItem(
        mediaUri: String,
        sourceId: String?,
        currentFile: WearMediaFile?
    ): NetworkAudioCopy? {
        cancelPending()
        networkSourceId = sourceId
        val copy = networkTrack.adopt(mediaUri)
        if (copy != null && sourceId != null && currentFile != null) {
            schedulePrefetch(copy, selectionOf(currentFile, sourceId))
        }
        return copy
    }

    /** Plays [file] directly for local/stream sets, or through a growing copy when [networkSourceId] is set. */
    fun playFile(file: WearMediaFile) {
        cancelPending()
        val sourceId = networkSourceId
        if (sourceId == null) {
            networkTrack.close()
            host.onPlayDirect(file)
            return
        }
        isWaitingForNetworkTrack = true
        host.onStartWaiting(file, sourceId)
        val selected = selectionOf(file, sourceId)
        loadJob = scope.launch {
            val opened = networkTrack.open(selected)
            // Rapid NEXT/PREVIOUS cancels the older load; a copy that started anyway must not reach the player.
            currentCoroutineContext().ensureActive()
            isWaitingForNetworkTrack = false
            opened.fold(
                onSuccess = { copy ->
                    host.onPlayNetworkCopy(file, copy, sourceId)
                    schedulePrefetch(copy, selected)
                },
                onFailure = { error ->
                    host.onLoadFailed(file, error)
                }
            )
        }
    }

    /** Drops the held copy only if the player moved onto an item outside our active copy while not waiting. */
    fun onPlayerItemChanged(itemUri: String?) {
        if (!isWaitingForNetworkTrack && itemUri != null && !networkTrack.ownsUri(itemUri)) {
            prefetchJob?.cancel()
            prefetchJob = null
            networkTrack.closeCurrent()
        }
    }

    fun cancelPending() {
        loadJob?.cancel()
        loadJob = null
        prefetchJob?.cancel()
        prefetchJob = null
        isWaitingForNetworkTrack = false
    }

    fun release() {
        cancelPending()
        networkSourceId = null
        networkTrack.close()
    }

    private fun schedulePrefetch(copy: NetworkAudioCopy, current: SelectedMedia) {
        prefetchJob?.cancel()
        prefetchJob = scope.launch {
            if (copy.content.awaitEnd() && !isWaitingForNetworkTrack && networkTrack.ownsUri(copy.mediaUri)) {
                nextNetworkAudioPrefetchSelection(current, playbackSetManager)?.let(networkTrack::prefetch)
            }
        }
    }

    private fun selectionOf(file: WearMediaFile, sourceId: String): SelectedMedia = SelectedMedia(
        file = file,
        isNetworkSource = true,
        streamUri = file.uri.toString(),
        sourceId = sourceId
    )
}
