package com.sza.fastmediasorter.ui.player.helpers

import kotlin.random.Random

/**
 * Track order and failure bookkeeping for one background music run (MEDIA-VIEWER rules 7.2-7.3).
 * Not thread-safe: [SlideshowMusicSession] mutates it on its own dispatcher only.
 */
class SlideshowMusicRotation<T : Any>(
    private val tracks: List<T>,
    private val keyOf: (T) -> String,
    private val random: Random = Random.Default,
) {
    private val failedKeys = mutableSetOf<String>()

    // The last track handed to the player, not the last one tried: a candidate that failed to load
    // must not make the track that just finished eligible for an immediate repeat.
    private var loadedKey: String? = null

    val size: Int get() = tracks.size

    /**
     * A random playable track other than the loaded one; the loaded one when it is the only playable
     * track left; null when every candidate has failed.
     */
    fun next(): T? {
        val playable = tracks.filterNot { keyOf(it) in failedKeys }
        return playable.filterNot { keyOf(it) == loadedKey }.randomOrNull(random) ?: playable.firstOrNull()
    }

    fun onLoaded(track: T) {
        loadedKey = keyOf(track)
    }

    fun markFailed(track: T) {
        failedKeys.add(keyOf(track))
    }

    fun markLoadedFailed() {
        loadedKey?.let(failedKeys::add)
    }
}
