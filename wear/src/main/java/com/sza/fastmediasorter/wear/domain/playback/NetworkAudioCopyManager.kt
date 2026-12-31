package com.sza.fastmediasorter.wear.domain.playback

import android.content.Context
import com.sza.fastmediasorter.wear.di.ApplicationScope
import com.sza.fastmediasorter.wear.domain.repository.SelectedMedia
import com.sza.fastmediasorter.wear.domain.usecase.DownloadNetworkFileUseCase
import com.sza.fastmediasorter.wear.util.GrowingFile
import com.sza.fastmediasorter.wear.util.MediaCacheEvictor
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** FMSAND-4490: one network track on its way into the cache, playable from its first bytes on. */
class NetworkAudioCopy internal constructor(val content: GrowingFile) {

    /** What a player item is addressed by, and what the screen and the background service know the copy by. */
    val mediaUri: String = "file://${content.file.absolutePath}"
}

/**
 * FMSAND-4490: starts the copies of network tracks and keeps each one for as long as somebody plays it.
 *
 * The screen, the prefetch and [com.sza.fastmediasorter.wear.service.WearPlaybackService] all play the same file, and
 * the service goes on after the screen is gone. So a copy belongs to its holders and not to a screen: every [start] and
 * [claim] is paid back with one [release], and the last one stops the copy, closes its session and deletes the file.
 *
 * Every copy has a file name of its own and nothing looks a copy up by name, so a broken or abandoned one can never
 * be taken for a whole track, and two copies of one track never write over each other.
 */
@Singleton
class NetworkAudioCopyManager @Inject constructor(
    private val downloadNetworkFile: DownloadNetworkFileUseCase,
    @ApplicationContext private val context: Context,
    @ApplicationScope private val scope: CoroutineScope
) {

    private class Entry(val copy: NetworkAudioCopy, val job: Job) {
        var holders = 1
    }

    private val lock = Any()
    private val entries = mutableMapOf<String, Entry>()
    private var lastNumber = 0
    private var handedOver: NetworkAudioCopy? = null

    /** Starts copying [selected]; the caller is its first holder. */
    fun start(selected: SelectedMedia): NetworkAudioCopy = synchronized(lock) {
        val directory = File(context.cacheDir, DownloadNetworkFileUseCase.Kind.AUDIO.cacheDirName)
        // The extension stays: it is the first hint the player has about the container it is about to read.
        val extension = EXTENSION.find(selected.file.name)?.value.orEmpty()
        val copy = NetworkAudioCopy(GrowingFile(File(directory, "$FILE_PREFIX${++lastNumber}$extension")))
        MediaCacheEvictor.pin(copy.content.file)
        val job = scope.launch {
            directory.mkdirs()
            deleteLeftovers(directory)
            downloadNetworkFile.copyInto(selected, copy.content)
        }
        // Reached by every way a copy can end, a cancel before its first line included, so no reader waits for nothing.
        job.invokeOnCompletion { copy.content.fail(IOException("The copy was cancelled")) }
        entries[copy.mediaUri] = Entry(copy, job)
        copy
    }

    /** One more holder of the copy behind [mediaUri]; null when there is none, as for a local file or a stream. */
    fun claim(mediaUri: String): NetworkAudioCopy? = synchronized(lock) {
        val entry = entries[mediaUri]
        if (entry != null && entry.copy === handedOver) {
            // The hand-over held the place only until somebody came for the copy.
            handedOver = null
        } else if (entry != null) {
            entry.holders++
        }
        entry?.copy
    }

    /**
     * Keeps [copy] alive until the next [claim] of it. The service starts some time after the screen asked for it, and
     * a screen destroyed in between would otherwise take the sound with it.
     */
    fun handOver(copy: NetworkAudioCopy) {
        synchronized(lock) {
            val entry = entries[copy.mediaUri]
            if (entry != null && copy !== handedOver) {
                handedOver?.let(::release)
                entry.holders++
                handedOver = copy
            }
        }
    }

    /**
     * FMSAND-6161: releases an unclaimed hand-over when the screen took its offered player back before the service
     * started, or when a new screen cleared an unconsumed offer. Pass [copy] to cancel only that specific hand-over.
     */
    fun cancelHandOver(copy: NetworkAudioCopy? = null) {
        synchronized(lock) {
            val waiting = handedOver ?: return
            if (copy == null || waiting === copy) {
                handedOver = null
                release(waiting)
            }
        }
    }

    /** Lets one holder go; the last one ends the copy. */
    fun release(copy: NetworkAudioCopy) {
        synchronized(lock) {
            val entry = entries[copy.mediaUri]
            if (entry != null && --entry.holders == 0) {
                entries.remove(copy.mediaUri)
                discard(entry)
            }
        }
    }

    /** The order matters: a file deleted before its copy stopped would be written again by that copy. */
    private fun discard(entry: Entry) {
        val file = entry.copy.content.file
        scope.launch {
            entry.job.cancelAndJoin()
            if (file.exists() && !file.delete()) {
                Timber.w("Failed to delete the released copy ${file.name}")
            }
            MediaCacheEvictor.unpin(file)
        }
    }

    /** Copies left by a process that died with its holders; a copy of this process is pinned for its whole life. */
    private fun deleteLeftovers(directory: File) {
        directory.listFiles().orEmpty()
            .filter { it.name.startsWith(FILE_PREFIX) && !MediaCacheEvictor.isPinned(it) }
            .forEach { file ->
                if (!file.delete()) Timber.w("Failed to delete the leftover copy ${file.name}")
            }
    }

    private companion object {
        const val FILE_PREFIX = "play-"
        val EXTENSION = Regex("""\.[A-Za-z0-9]{1,8}$""")
    }
}
