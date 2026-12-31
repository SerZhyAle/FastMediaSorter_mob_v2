package com.sza.fastmediasorter.wear.ui.player.helpers

import com.sza.fastmediasorter.wear.domain.playback.NetworkAudioCopy
import com.sza.fastmediasorter.wear.domain.playback.NetworkAudioCopyManager
import com.sza.fastmediasorter.wear.domain.repository.PlaybackSetManager
import com.sza.fastmediasorter.wear.domain.repository.SelectedMedia
import com.sza.fastmediasorter.wear.domain.usecase.DownloadNetworkFileUseCase
import java.io.IOException

/**
 * FMSAND-4490: the network tracks one player screen holds - the one it plays and the one fetched ahead.
 *
 * It is the screen's side of the holder contract of [NetworkAudioCopyManager]: whatever is taken here is given back
 * by the next [open], [closeCurrent] or [close], so the view model never counts holders itself. Main thread only.
 */
class NetworkAudioTrackManager(private val copies: NetworkAudioCopyManager) {

    private val ahead = AudioPrefetchManager(start = copies::start, release = copies::release)

    private var current: NetworkAudioCopy? = null

    val isOpen: Boolean
        get() = current != null

    /** The active network copy held by this manager, or null when none is open. */
    val currentCopy: NetworkAudioCopy?
        get() = current

    /** Bytes of the open track that arrived so far, 0 without one. */
    val copiedBytes: Long
        get() = current?.content?.copiedBytes ?: 0L

    /**
     * Lets the previous track go and answers as soon as [selected] can be read from its start.
     *
     * A copy fetched ahead is taken when it is sound. One that broke is not an answer: the wearer asked for this track
     * now, so it is fetched again instead of being reported as the failure of a request that was never made (S4471).
     */
    suspend fun open(selected: SelectedMedia): Result<NetworkAudioCopy> {
        closeCurrent()
        val prefetched = ahead.take(selected)
        // What is still held ahead belongs to another file, and two copies must not share the Bluetooth proxy.
        ahead.cancel()
        val sound = prefetched?.takeIf { startsSound(it) }
        return if (sound != null) Result.success(sound) else openFresh(selected)
    }

    private suspend fun startsSound(prefetched: NetworkAudioCopy): Boolean {
        // Held before the wait, so a page turn that cancels it still finds the copy here to let go.
        current = prefetched
        return prefetched.content.awaitStart() && prefetched.content.failure == null
    }

    private suspend fun openFresh(selected: SelectedMedia): Result<NetworkAudioCopy> {
        closeCurrent()
        val fresh = copies.start(selected)
        current = fresh
        if (fresh.content.awaitStart()) return Result.success(fresh)
        val failure = fresh.content.failure ?: IOException("The copy ended before its first byte")
        closeCurrent()
        return Result.failure(failure)
    }

    /** Fetches the track that follows the open one. */
    fun prefetch(next: SelectedMedia) = ahead.prefetch(next)

    /** True when the copy currently held by this manager matches [mediaUri]. */
    fun ownsUri(mediaUri: String?): Boolean = mediaUri != null && current?.mediaUri == mediaUri

    /** Takes back the copy the background service plays at [mediaUri]; null when that is not a copy. */
    fun adopt(mediaUri: String): NetworkAudioCopy? {
        if (current?.mediaUri != mediaUri) {
            ahead.cancel()
            closeCurrent()
            current = copies.claim(mediaUri)
        }
        return current
    }

    /**
     * Leaves the open track to the background service; this screen stays a holder until it lets go itself.
     * Any prefetched successor is dropped because the service takes over prefetching for the set, so two copies
     * of the same next track never race over the Bluetooth proxy.
     */
    fun handOver() {
        ahead.cancel()
        current?.let(copies::handOver)
    }

    /** Releases an unclaimed hand-over hold when the screen withdrew its offered player before the service started. */
    fun cancelHandOver() {
        current?.let(copies::cancelHandOver)
    }

    fun closeCurrent() {
        current?.let(copies::release)
        current = null
    }

    fun close() {
        ahead.cancel()
        closeCurrent()
    }
}

/**
 * S4471, FMSAND-5579: the selection to fetch ahead, built from [playbackSetManager] so the screen and the
 * background service agree on order, shuffle peek and cache cap. Loop repeats the open track and a set of one
 * has no successor. A file in use is never evicted, so the cap holds only while the pair fits it: a next file
 * that does not fit beside the playing one - or one of unknown size - is left to the normal download.
 */
internal fun nextNetworkAudioPrefetchSelection(
    current: SelectedMedia,
    playbackSetManager: PlaybackSetManager,
    isLooping: Boolean = false
): SelectedMedia? {
    val next = playbackSetManager.peekNext()?.takeIf { it.id != current.file.id && it.size > 0 }
    val fitsBeside = next != null &&
        current.file.size + next.size <= DownloadNetworkFileUseCase.Kind.AUDIO.capBytes
    val wanted = fitsBeside && !isLooping
    return next?.takeIf { wanted }?.let { current.copy(file = it, streamUri = it.uri.toString()) }
}
