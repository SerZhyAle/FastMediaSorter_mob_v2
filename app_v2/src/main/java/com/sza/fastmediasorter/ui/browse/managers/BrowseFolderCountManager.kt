package com.sza.fastmediasorter.ui.browse.managers

import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.usecase.MediaScannerFactory
import com.sza.fastmediasorter.ui.browse.BrowseState
import com.sza.fastmediasorter.ui.browse.normalizeBrowseFolderKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Lazily counts immediate children for visible uncounted directories on the Browse screen.
 * Off-screen and superseded requests are cancelled so remote drives open immediately and stay responsive.
 */
class BrowseFolderCountManager(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val stateFlow: StateFlow<BrowseState>,
    private val mediaScannerFactory: MediaScannerFactory,
    private val callbacks: Callbacks,
    private val maxConcurrency: Int = DEFAULT_MAX_CONCURRENCY,
) {
    interface Callbacks {
        fun updateState(transform: (BrowseState) -> BrowseState)
        fun onCountResolved(parentPath: String, folderPath: String, count: Int)
        fun showHiddenFiles(): Boolean
    }

    private val lock = Any()
    private val generation = AtomicLong(0L)
    private var activeParentPath: String? = null
    private val inFlightJobs = HashMap<String, Job>()
    private val attemptedPaths = HashSet<String>()
    private val resolvedCounts = ConcurrentHashMap<String, Int>()
    private val semaphore = Semaphore(maxConcurrency.coerceAtLeast(1))

    fun requestVisibleCounts(firstVisible: Int, lastVisible: Int) {
        val state = stateFlow.value
        val resource = state.resource
        val files = state.mediaFiles
        val parentPath = state.mediaFilesPath
            ?: resource?.let { normalizeBrowseFolderKey(state.currentPath ?: it.path) }
        val inRange = files.isNotEmpty() && firstVisible >= 0 && lastVisible >= firstVisible
        if (resource != null && parentPath != null && inRange) {
            requestVisibleCountsForScope(resource, parentPath, files, firstVisible, lastVisible)
        }
    }

    private fun requestVisibleCountsForScope(
        resource: MediaResource,
        parentPath: String,
        files: List<MediaFile>,
        firstVisible: Int,
        lastVisible: Int
    ) {
        val safeFirst = firstVisible.coerceIn(0, files.lastIndex)
        val safeLast = lastVisible.coerceIn(safeFirst, files.lastIndex)
        val visibleFolders = (safeFirst..safeLast).map { files[it] }.filter { it.isDirectory }
        val visiblePaths = visibleFolders.map { it.path }.toSet()

        val (expectedGeneration, toCancel) = syncActiveScope(parentPath, visiblePaths)
        toCancel.forEach { it.cancel() }

        val uncounted = visibleFolders.filter { it.childCount == null }
        if (uncounted.isEmpty()) return

        val (cachedHits, pending) = partitionCached(uncounted)
        if (cachedHits.isNotEmpty()) {
            applyCachedHits(parentPath, expectedGeneration, cachedHits)
        }
        for (folder in pending) {
            scheduleCountJob(resource, parentPath, folder, expectedGeneration)
        }
    }

    fun cancelAll() {
        val toCancel = synchronized(lock) {
            generation.incrementAndGet()
            activeParentPath = null
            attemptedPaths.clear()
            val snapshot = inFlightJobs.values.toList()
            inFlightJobs.clear()
            snapshot
        }
        toCancel.forEach { it.cancel() }
    }

    fun clearCache() {
        cancelAll()
        resolvedCounts.clear()
    }

    private fun syncActiveScope(parentPath: String, visiblePaths: Set<String>): Pair<Long, List<Job>> =
        synchronized(lock) {
            val toCancel = mutableListOf<Job>()
            if (activeParentPath != parentPath) {
                generation.incrementAndGet()
                toCancel.addAll(inFlightJobs.values)
                inFlightJobs.clear()
                attemptedPaths.clear()
                activeParentPath = parentPath
            } else {
                val iterator = inFlightJobs.entries.iterator()
                while (iterator.hasNext()) {
                    val entry = iterator.next()
                    if (entry.key !in visiblePaths) {
                        toCancel.add(entry.value)
                        iterator.remove()
                    }
                }
            }
            generation.get() to toCancel
        }

    private fun partitionCached(folders: List<MediaFile>): Pair<Map<String, Int>, List<MediaFile>> {
        val hits = HashMap<String, Int>()
        val pending = ArrayList<MediaFile>()
        for (folder in folders) {
            val key = normalizeBrowseFolderKey(folder.path) ?: folder.path
            val known = resolvedCounts[key]
            if (known != null) {
                hits[folder.path] = known
            } else {
                pending.add(folder)
            }
        }
        return hits to pending
    }

    private fun applyCachedHits(
        parentPath: String,
        expectedGeneration: Long,
        hits: Map<String, Int>
    ) {
        if (generation.get() != expectedGeneration) return
        hits.forEach { (path, count) -> callbacks.onCountResolved(parentPath, path, count) }
        callbacks.updateState { current ->
            if (generation.get() != expectedGeneration || current.mediaFilesPath != parentPath) {
                current
            } else {
                val updated = current.mediaFiles.map { item ->
                    val count = hits[item.path]
                    if (item.isDirectory && count != null && item.childCount != count) {
                        item.copy(childCount = count)
                    } else {
                        item
                    }
                }
                if (updated == current.mediaFiles) current else current.copy(mediaFiles = updated)
            }
        }
    }

    private fun scheduleCountJob(
        resource: MediaResource,
        parentPath: String,
        folder: MediaFile,
        expectedGeneration: Long
    ) {
        val shouldStart = synchronized(lock) {
            if (generation.get() != expectedGeneration) {
                false
            } else if (folder.path in inFlightJobs || folder.path in attemptedPaths) {
                false
            } else {
                attemptedPaths.add(folder.path)
                true
            }
        }
        if (!shouldStart) return

        var launchedJob: Job? = null
        val job = scope.launch(ioDispatcher) {
            try {
                semaphore.withPermit {
                    if (generation.get() != expectedGeneration) return@withPermit
                    val count = fetchFolderCount(resource, folder.path)
                    if (count != null && generation.get() == expectedGeneration) {
                        val key = normalizeBrowseFolderKey(folder.path) ?: folder.path
                        resolvedCounts[key] = count
                        callbacks.onCountResolved(parentPath, folder.path, count)
                        applyResolvedCount(parentPath, folder.path, count, expectedGeneration)
                    }
                }
            } finally {
                synchronized(lock) {
                    if (launchedJob != null && inFlightJobs[folder.path] === launchedJob) {
                        inFlightJobs.remove(folder.path)
                    }
                }
            }
        }
        launchedJob = job
        val superseded = synchronized(lock) {
            if (generation.get() == expectedGeneration && job.isActive) {
                inFlightJobs[folder.path] = job
                false
            } else {
                job.isActive
            }
        }
        if (superseded) {
            job.cancel()
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun fetchFolderCount(resource: MediaResource, folderPath: String): Int? = try {
        val scanner = mediaScannerFactory.getScanner(resource.type)
        scanner.countDirectoryChildren(
            path = folderPath,
            credentialsId = resource.credentialsId,
            showHiddenFiles = callbacks.showHiddenFiles() || resource.showHiddenFiles
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.w(e, "BrowseFolderCountManager: failed to count '%s'", folderPath)
        null
    }

    private suspend fun applyResolvedCount(
        parentPath: String,
        folderPath: String,
        count: Int,
        expectedGeneration: Long
    ) {
        withContext(Dispatchers.Main) {
            if (generation.get() != expectedGeneration) return@withContext
            callbacks.updateState { current ->
                if (generation.get() != expectedGeneration || current.mediaFilesPath != parentPath) {
                    current
                } else {
                    val idx = current.mediaFiles.indexOfFirst { it.isDirectory && it.path == folderPath }
                    if (idx < 0 || current.mediaFiles[idx].childCount == count) {
                        current
                    } else {
                        val updated = current.mediaFiles.toMutableList()
                        updated[idx] = updated[idx].copy(childCount = count)
                        current.copy(mediaFiles = updated)
                    }
                }
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENCY = 3
    }
}
