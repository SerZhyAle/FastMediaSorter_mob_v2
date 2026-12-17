package com.sza.fastmediasorter.ui.browse.managers

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.usecase.MediaScannerFactory
import com.sza.fastmediasorter.ui.browse.BrowseEvent
import com.sza.fastmediasorter.ui.browse.BrowseState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Cache entry for directory contents with hash-based validation.
 * Hash is computed from file names, sizes, and modification dates.
 */
internal data class DirectoryCacheEntry(
    val files: List<com.sza.fastmediasorter.domain.model.MediaFile>,
    val contentHash: String,
    val timestamp: Long
)

/**
 * Manages subfolder navigation in the Browse screen.
 *
 * Responsibilities:
 * - Maintain path stack (navigateToFolder, navigateBack, navigateUp).
 * - Cache per-directory file listings with hash-based invalidation.
 * - Provide breadcrumb helpers (getCurrentBreadcrumb, getBreadcrumbPath, etc.).
 * - Enable / disable subfolder navigation mode.
 *
 * Extracted from BrowseViewModel (Wave 1 decomposition - IV.1).
 */
class BrowseNavigationManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val stateFlow: StateFlow<BrowseState>,
    private val updateState: ((BrowseState) -> BrowseState) -> Unit,
    private val sendEvent: (BrowseEvent) -> Unit,
    private val setLoading: (Boolean) -> Unit,
    private val mediaScannerFactory: MediaScannerFactory,
    /** Cancels any in-flight file-load job and sets shouldStopScan. */
    private val cancelLoad: () -> Unit,
    /** Triggers a full media-files re-scan (flat / recursive). */
    private val onLoadMediaFiles: () -> Unit,
    /** Triggers a full resource reload. */
    private val onLoadResource: () -> Unit
) {
    // ── Directory cache ───────────────────────────────────────────────────────

    private val directoryCache = ConcurrentHashMap<String, DirectoryCacheEntry>()
    private val directoryLoadLock = Any()
    private var directoryLoadJob: Job? = null
    private val directoryLoadGeneration = AtomicLong(0L)

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Cancel any in-flight directory listing and advance the generation counter so a late
     * scanner result cannot overwrite the active folder's state or clear a newer load's spinner.
     */
    fun cancelDirectoryLoad() {
        val jobToCancel = synchronized(directoryLoadLock) {
            directoryLoadGeneration.incrementAndGet()
            val previous = directoryLoadJob
            directoryLoadJob = null
            previous
        }
        val wasActive = jobToCancel?.isActive == true
        jobToCancel?.cancel()
        if (wasActive) {
            setLoading(false)
        }
    }

    /**
     * Navigate into [folderPath] (string overload - used by resume logic and internal callers).
     */
    fun navigateToFolder(folderPath: String) {
        val currentPath = stateFlow.value.currentPath
        if (currentPath != null && currentPath.trimEnd('/') == folderPath.trimEnd('/')) {
            Timber.d("BrowseNavigationManager.navigateToFolder: already at '$folderPath', reloading")
            cancelLoad()
            launchDirectoryLoad(folderPath)
            return
        }
        val basePath = currentPath ?: stateFlow.value.resource?.path
        Timber.d("BrowseNavigationManager.navigateToFolder: from='$basePath' to='$folderPath'")

        // S0906: best-effort name lookup in the already-loaded listing for this path-only
        // overload (no MediaFile available here) - falls back to the pre-existing path-derived
        // name only when the target isn't in the current listing (rare reattach-after-restart).
        val currentName = stateFlow.value.currentFolderName
        val isTargetRoot = basePath != null && basePath.trimEnd('/') == folderPath.trimEnd('/')
        val resolvedName = if (isTargetRoot) {
            null
        } else {
            stateFlow.value.mediaFiles.firstOrNull { it.path == folderPath }?.name ?: File(folderPath).name
        }

        val newStack = if (isTargetRoot) {
            emptyList()
        } else {
            stateFlow.value.pathStack.toMutableList().apply {
                if (basePath != null) add(basePath)
            }
        }
        val newNameStack = if (isTargetRoot) {
            emptyList()
        } else {
            stateFlow.value.folderNameStack.toMutableList().apply {
                if (currentName != null) add(currentName)
            }
        }

        cancelLoad()
        updateState {
            it.copy(
                currentPath = folderPath,
                pathStack = newStack,
                currentFolderName = resolvedName,
                folderNameStack = newNameStack,
                isSubfolderMode = true,
                mediaFiles = emptyList(),
                totalFileCount = null,
                filteredOutCount = 0,
                typeGatedOutCount = 0,
                selectedFiles = emptySet()
            )
        }
        launchDirectoryLoad(folderPath)
    }

    /**
     * Navigate into [folder] (MediaFile overload - used by UI item click).
     */
    fun navigateToFolder(folder: MediaFile) {
        if (!folder.isDirectory) {
            Timber.w("BrowseNavigationManager.navigateToFolder: not a directory: ${folder.path}")
            return
        }

        if (stateFlow.value.currentPath?.trimEnd('/') == folder.path.trimEnd('/')) {
            Timber.d("BrowseNavigationManager.navigateToFolder: already at '${folder.path}', reloading")
            cancelLoad()
            launchDirectoryLoad(folder.path)
            return
        }

        val currentPath = stateFlow.value.currentPath ?: stateFlow.value.resource?.path
        val newStack = if (currentPath != null) stateFlow.value.pathStack + currentPath else emptyList()
        val currentName = stateFlow.value.currentFolderName
        val newNameStack = if (currentName != null) stateFlow.value.folderNameStack + currentName else emptyList()

        Timber.d("BrowseNavigationManager.navigateToFolder: ${folder.path}, stack=${newStack.size}")

        cancelLoad()
        updateState {
            it.copy(
                currentPath = folder.path,
                pathStack = newStack,
                currentFolderName = folder.name,
                folderNameStack = newNameStack,
                isSubfolderMode = true,
                totalFileCount = null,
                filteredOutCount = 0,
                typeGatedOutCount = 0,
            )
        }
        launchDirectoryLoad(folder.path)
    }

    /**
     * Navigate back to the parent folder.
     * @return `true` if navigation happened; `false` if already at root (activity should finish).
     */
    fun navigateBack(): Boolean {
        val pathStack = stateFlow.value.pathStack
        if (pathStack.isEmpty()) {
            Timber.d("BrowseNavigationManager.navigateBack: at root")
            return false
        }

        cancelLoad()

        val parentPath = pathStack.last()
        val newStack = pathStack.dropLast(1)
        val nameStack = stateFlow.value.folderNameStack
        val parentName = nameStack.lastOrNull()
        val newNameStack = nameStack.dropLast(1)
        val subfolderMode = newStack.isNotEmpty() || isSubfolderModeEnabled()
        Timber.d("BrowseNavigationManager.navigateBack: → '$parentPath', stack=${newStack.size}")

        updateState {
            it.copy(
                currentPath = if (newStack.isEmpty()) null else parentPath,
                pathStack = newStack,
                currentFolderName = if (newStack.isEmpty()) null else parentName,
                folderNameStack = newNameStack,
                isSubfolderMode = subfolderMode,
                mediaFiles = emptyList(),
                totalFileCount = null,
                filteredOutCount = 0,
                typeGatedOutCount = 0,
                selectedFiles = emptySet()
            )
        }
        launchDirectoryLoad(parentPath)
        return true
    }

    /** Returns `true` if the user can navigate upward from the current position. */
    fun canNavigateUp(): Boolean {
        val s = stateFlow.value
        return s.isSubfolderMode &&
            (s.pathStack.isNotEmpty() || (s.currentPath != null && s.currentPath != s.resource?.path))
    }

    /**
     * Navigate up one level.
     * @return `true` if navigation happened.
     */
    fun navigateUp(): Boolean {
        if (!canNavigateUp()) return false

        cancelLoad()

        val stack = stateFlow.value.pathStack
        val newPath = stack.lastOrNull()
        val newStack = if (stack.isNotEmpty()) stack.dropLast(1) else emptyList()
        val nameStack = stateFlow.value.folderNameStack
        val newName = nameStack.lastOrNull()
        val newNameStack = if (nameStack.isNotEmpty()) nameStack.dropLast(1) else emptyList()

        Timber.d("BrowseNavigationManager.navigateUp: → ${newPath ?: "root"}, stack=${newStack.size}")

        val resource = stateFlow.value.resource
        val finalPath = newPath ?: resource?.path
        val isStillInSubfolderMode = stateFlow.value.isSubfolderMode

        updateState {
            it.copy(
                currentPath = finalPath,
                pathStack = newStack,
                // S0906: unlike currentPath (needs a real path to reload), null is the
                // universal "at root" sentinel for the name field - never fall back to
                // resource.name here, or it becomes indistinguishable from an actual
                // one-level-deep folder that happens to share the resource's name.
                currentFolderName = newName,
                folderNameStack = newNameStack,
                isSubfolderMode = isStillInSubfolderMode,
                totalFileCount = null,
                filteredOutCount = 0,
                typeGatedOutCount = 0,
            )
        }
        if (finalPath != null) {
            launchDirectoryLoad(finalPath)
        } else {
            cancelDirectoryLoad()
        }
        return true
    }

    /** Reset subfolder navigation to the resource root and trigger a full recursive scan. */
    fun resetToRoot() {
        if (!stateFlow.value.isSubfolderMode) return
        Timber.d("BrowseNavigationManager.resetToRoot")
        cancelDirectoryLoad()
        updateState {
            it.copy(
                currentPath = null,
                pathStack = emptyList(),
                currentFolderName = null,
                folderNameStack = emptyList(),
                isSubfolderMode = false
            )
        }
        onLoadMediaFiles()
    }

    /**
     * Switch into subfolder-navigation mode - loads the resource root directory listing.
     */
    fun enableSubfolderMode() {
        Timber.d("BrowseNavigationManager.enableSubfolderMode")
        val resourcePath = stateFlow.value.resource?.path ?: return

        cancelLoad()
        updateState {
            it.copy(
                isSubfolderMode = true,
                currentPath = resourcePath,
                pathStack = emptyList(),
                currentFolderName = null,
                folderNameStack = emptyList(),
                mediaFiles = emptyList(),
                totalFileCount = null,
                filteredOutCount = 0,
                typeGatedOutCount = 0,
            )
        }
        launchDirectoryLoad(resourcePath)
    }

    /**
     * Switch out of subfolder-navigation mode - triggers a full recursive scan.
     */
    fun disableSubfolderMode() {
        Timber.d("BrowseNavigationManager.disableSubfolderMode")
        cancelDirectoryLoad()
        updateState {
            it.copy(
                isSubfolderMode = false,
                currentPath = null,
                pathStack = emptyList(),
                currentFolderName = null,
                folderNameStack = emptyList()
            )
        }
        onLoadResource()
    }

    /**
     * Returns `true` when the current resource has both `scanSubdirectories` and `showSubfoldersAsItems` enabled.
     */
    fun isSubfolderModeEnabled(): Boolean {
        val resource = stateFlow.value.resource ?: return false
        return resource.scanSubdirectories && resource.showSubfoldersAsItems
    }

    /**
     * Navigate to a specific breadcrumb depth.
     * @param depth 0 = resource root, 1 = first subfolder, etc.
     * @return `true` if the folder changed; `false` for a no-op. The caller clears the selection
     * only on `true`, so a no-op click never drops the user's checked files.
     */
    fun navigateToDepth(depth: Int): Boolean {
        val s = stateFlow.value
        if (!isBreadcrumbJump(s, depth)) return false

        // S0917: reconstruct the target from the tracked path/name stacks by breadcrumb index
        // instead of string-parsing currentPath against resource.path. Cloud resources use flat
        // id-based paths ("cloud://provider/<id>") where a segment is an opaque id, not a folder
        // name, so startsWith/removePrefix/split never matched and any non-adjacent cloud
        // breadcrumb silently no-op'd. The stacks already hold the real per-level path and name
        // for every resource type (local, network, cloud), so index == depth needs no parsing.
        val fullPaths = s.pathStack + listOfNotNull(s.currentPath)
        val fullNames = s.folderNameStack + listOfNotNull(s.currentFolderName)

        val targetPath = fullPaths[depth]
        val newStack = fullPaths.take(depth)
        val newNameStack = if (depth == 0) emptyList() else fullNames.take(depth - 1)
        val newFolderName = if (depth == 0) null else fullNames.getOrNull(depth - 1)

        Timber.d("BrowseNavigationManager.navigateToDepth: depth=$depth → $targetPath, stack=${newStack.size}")
        cancelLoad()
        updateState {
            it.copy(
                currentPath = targetPath,
                pathStack = newStack,
                currentFolderName = newFolderName,
                folderNameStack = newNameStack,
                isSubfolderMode = true,
                totalFileCount = null,
                filteredOutCount = 0,
                typeGatedOutCount = 0,
            )
        }
        launchDirectoryLoad(targetPath)
        return true
    }

    /**
     * Whether a breadcrumb click at [depth] moves the folder. [navigateToDepth] returns this result,
     * and the ViewModel clears the selection only on `true`.
     */
    private fun isBreadcrumbJump(s: BrowseState, depth: Int): Boolean {
        val levels = s.pathStack.size + 1
        val inSubfolder = s.isSubfolderMode && s.resource != null && s.currentPath != null
        if (inSubfolder && depth !in 0 until levels) {
            Timber.w("BrowseNavigationManager.navigateToDepth: invalid depth $depth (max ${levels - 1})")
        }
        // The last index is the current level: a self-click is not a jump.
        return inSubfolder && depth in 0 until levels - 1
    }

    // ── Breadcrumb helpers ────────────────────────────────────────────────────

    // S0906: all 4 getters below read the real-name stack tracked alongside pathStack/
    // currentPath (see the navigation methods above) instead of re-deriving a name from the
    // path string - a path segment is not a folder name for cloud resources (opaque provider
    // id), so string-parsing currentPath used to leak the id for cloud, while working only
    // by coincidence for local/network hierarchical paths.

    /** Returns the relative path from resource root to current folder (e.g. "Folder/Sub"). */
    fun getCurrentBreadcrumb(): String {
        val s = stateFlow.value
        return (s.folderNameStack + listOfNotNull(s.currentFolderName)).joinToString("/")
    }

    /** Returns the current folder name, or `null` if at root. */
    fun getCurrentFolderName(): String? = stateFlow.value.currentFolderName

    /** Returns a display string like "Resource / Folder1 / Folder2". */
    fun getBreadcrumbPath(): String {
        val s = stateFlow.value
        val resource = s.resource ?: return ""
        return (listOf(resource.name) + s.folderNameStack + listOfNotNull(s.currentFolderName))
            .joinToString(" / ")
    }

    /**
     * Returns breadcrumb as (resourceName, [folder1, folder2, ...]) for interactive breadcrumb UI.
     */
    fun getBreadcrumbParts(): Pair<String, List<String>> {
        val s = stateFlow.value
        val resource = s.resource ?: return Pair("", emptyList())
        return Pair(resource.name, s.folderNameStack + listOfNotNull(s.currentFolderName))
    }

    // ── Directory cache management ────────────────────────────────────────────

    /**
     * Invalidate cache for the current path and its parents.
     * Must be called after any file operation (delete, move, rename).
     */
    fun invalidateDirectoryCache() {
        val currentPath = stateFlow.value.currentPath
        if (currentPath != null) {
            directoryCache.remove(currentPath)
            Timber.d("BrowseNavigationManager: invalidated cache for '$currentPath'")
        }
        stateFlow.value.pathStack.forEach { path -> directoryCache.remove(path) }
        if (directoryCache.isNotEmpty()) {
            Timber.d("BrowseNavigationManager: clearing ${directoryCache.size} remaining cache entries")
            directoryCache.clear()
        }
    }

    /** Clear all directory cache entries (called on ViewModel.onCleared). */
    fun clearDirectoryCache() {
        directoryCache.clear()
    }

    /**
     * Reload current subfolder from cache/disk.
     * S0242 Phase 03: previously invoked by the removed structural-equality cache-sync
     * fast-path in `BrowseStateSyncManager`. Subfolder-mode resume reconciliation is
     * currently NOT covered by `BrowseReconcilerManager` - the journal records mutations
     * against the root resource id and the Reconciler folds them into the visible root
     * list, but the subfolder filter in `BrowseState.currentPath` is applied at view
     * level. If a Phase 04 issue surfaces, this hook becomes the Reconciler's subfolder
     * fallback.
     */
    fun reloadCurrentSubfolder(path: String) {
        cancelLoad()
        launchDirectoryLoad(path)
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    private fun isStaleGeneration(expectedGeneration: Long): Boolean =
        directoryLoadGeneration.get() != expectedGeneration

    private fun launchDirectoryLoad(path: String) {
        val previousJob: Job?
        val generation: Long
        synchronized(directoryLoadLock) {
            generation = directoryLoadGeneration.incrementAndGet()
            previousJob = directoryLoadJob
            directoryLoadJob = null
        }
        previousJob?.cancel()
        val newJob = scope.launch(ioDispatcher) {
            loadDirectoryContents(path, generation)
        }
        val superseded = synchronized(directoryLoadLock) {
            if (directoryLoadGeneration.get() == generation) {
                directoryLoadJob = newJob
                false
            } else {
                true
            }
        }
        if (superseded) {
            newJob.cancel()
        }
    }

    /**
     * Load (or cache-hit) the directory listing for [path] and update state.
     */
    suspend fun loadDirectoryContents(path: String) {
        val (generation, previousJob) = synchronized(directoryLoadLock) {
            val nextGeneration = directoryLoadGeneration.incrementAndGet()
            val previous = directoryLoadJob
            directoryLoadJob = null
            nextGeneration to previous
        }
        previousJob?.cancel()
        loadDirectoryContents(path, generation)
    }

    private suspend fun tryApplyCachedListing(path: String, expectedGeneration: Long): Boolean {
        val cachedEntry = directoryCache[path] ?: return false
        Timber.d("BrowseNavigationManager.loadDirectoryContents: cache found for '$path', validating")
        val currentHash = computeDirectoryHash(path)
        var handled = isStaleGeneration(expectedGeneration)
        if (!handled && currentHash != null && currentHash == cachedEntry.contentHash) {
            Timber.d("BrowseNavigationManager.loadDirectoryContents: cache hit (${cachedEntry.files.size} files)")
            withContext(Dispatchers.Main) {
                if (!isStaleGeneration(expectedGeneration)) {
                    updateState {
                        it.copy(
                            mediaFiles = cachedEntry.files,
                            totalFileCount = cachedEntry.files.size,
                            filteredOutCount = 0,
                            typeGatedOutCount = 0,
                            loadingProgress = 0,
                        )
                    }
                    setLoading(false)
                }
            }
            handled = true
        } else if (!handled) {
            Timber.d("BrowseNavigationManager.loadDirectoryContents: cache invalid - rescanning")
            directoryCache.remove(path)
        }
        return handled
    }

    private suspend fun loadDirectoryContents(path: String, expectedGeneration: Long) {
        val resource = stateFlow.value.resource
        if (resource == null) {
            if (!isStaleGeneration(expectedGeneration)) {
                setLoading(false)
            }
            return
        }
        if (isStaleGeneration(expectedGeneration) || tryApplyCachedListing(path, expectedGeneration)) {
            return
        }
        if (!isStaleGeneration(expectedGeneration)) {
            scanAndApplyDirectoryContents(resource, path, expectedGeneration)
        }
    }

    private suspend fun scanAndApplyDirectoryContents(
        resource: MediaResource,
        path: String,
        expectedGeneration: Long,
    ) {
        setLoading(true)
        updateState { it.copy(loadingProgress = 0) }

        try {
            Timber.d("BrowseNavigationManager.loadDirectoryContents: loading '$path'")
            val scanner = mediaScannerFactory.getScanner(resource.type)
            val supportedTypes = resource.supportedMediaTypes.ifEmpty { MediaType.entries.toSet() }
            val contents = scanner.listDirectoryContents(
                path = path,
                supportedTypes = supportedTypes,
                sizeFilter = null,
                credentialsId = resource.credentialsId,
                showHiddenFiles = resource.showHiddenFiles
            )
            applyScannedContents(resource, path, contents, expectedGeneration)
        } catch (e: CancellationException) {
            // Throttle or cooperative cancellation - propagate cleanly; no error shown to user.
            Timber.d("BrowseNavigationManager.loadDirectoryContents: cancelled for '$path' (${e.message})")
            throw e
        } catch (e: Exception) {
            if (isStaleGeneration(expectedGeneration)) {
                Timber.d("BrowseNavigationManager.loadDirectoryContents: ignoring stale error for '$path'")
            } else {
                Timber.e(e, "BrowseNavigationManager.loadDirectoryContents: error loading '$path'")
                sendEvent(BrowseEvent.ShowError(
                    message = context.getString(R.string.error_folder_load_failed)
                ))
            }
        } finally {
            if (!isStaleGeneration(expectedGeneration)) {
                setLoading(false)
            }
        }
    }

    private suspend fun applyScannedContents(
        resource: MediaResource,
        path: String,
        contents: List<MediaFile>,
        expectedGeneration: Long,
    ) {
        if (isStaleGeneration(expectedGeneration)) {
            Timber.d("BrowseNavigationManager.loadDirectoryContents: discarding stale listing for '$path'")
            return
        }
        val filteredContents = if (resource.scanSubdirectories) contents
        else contents.filter { !it.isDirectory }

        Timber.d(
            "BrowseNavigationManager.loadDirectoryContents: ${contents.size} items -> " +
                "${filteredContents.size} after filter"
        )
        val contentHash = computeContentHash(filteredContents)
        if (isStaleGeneration(expectedGeneration)) {
            Timber.d("BrowseNavigationManager.loadDirectoryContents: discarding stale hashed listing for '$path'")
            return
        }
        directoryCache[path] = DirectoryCacheEntry(
            files = filteredContents,
            contentHash = contentHash,
            timestamp = System.currentTimeMillis()
        )
        withContext(Dispatchers.Main) {
            if (!isStaleGeneration(expectedGeneration)) {
                updateState {
                    it.copy(
                        mediaFiles = filteredContents,
                        totalFileCount = filteredContents.size,
                        filteredOutCount = 0,
                        typeGatedOutCount = 0,
                        loadingProgress = 0,
                    )
                }
            }
        }
        if (!isStaleGeneration(expectedGeneration) && filteredContents.isEmpty()) {
            sendEvent(BrowseEvent.ShowMessage(context.getString(R.string.empty_folder)))
        }
    }

    private suspend fun computeDirectoryHash(path: String): String? {
        return try {
            val resource = stateFlow.value.resource ?: return null
            val scanner = mediaScannerFactory.getScanner(resource.type)
            val supportedTypes = resource.supportedMediaTypes.ifEmpty { MediaType.entries.toSet() }
            val contents = scanner.listDirectoryContents(
                path = path,
                supportedTypes = supportedTypes,
                sizeFilter = null,
                credentialsId = resource.credentialsId,
                showHiddenFiles = resource.showHiddenFiles
            )
            computeContentHash(contents)
        } catch (e: CancellationException) {
            // Throttle or cooperative cancellation - propagate cleanly; do not mark cache invalid.
            throw e
        } catch (e: Exception) {
            Timber.w(e, "BrowseNavigationManager: failed to compute directory hash for '$path'")
            null
        }
    }

    private suspend fun computeContentHash(files: List<MediaFile>): String =
        withContext(Dispatchers.Default) {
            var hash = 0x9E3779B97F4A7C15uL
            files.sortedBy { it.name }.forEach { file ->
                val itemMix = mix64(file.name.hashCode().toLong()) xor
                    mix64(file.size) xor
                    mix64(file.createdDate) xor
                    if (file.isDirectory) 0xD6E8FEB86659FD93uL else 0uL
                hash = java.lang.Long.rotateLeft((hash xor itemMix).toLong(), 11).toULong() *
                    0x9E3779B185EBCA87uL
            }
            hash.toString(16)
        }

    private fun mix64(value: Long): ULong {
        var x = value.toULong() + 0x9E3779B97F4A7C15uL
        x = (x xor (x shr 30)) * 0xBF58476D1CE4E5B9uL
        x = (x xor (x shr 27)) * 0x94D049BB133111EBuL
        return x xor (x shr 31)
    }
}
