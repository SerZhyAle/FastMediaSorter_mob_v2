package com.sza.fastmediasorter.ui.browse.managers

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.cache.MediaFilesCacheManager
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.data.cloud.CloudProvider
import com.sza.fastmediasorter.data.network.ConnectionThrottleManager
import com.sza.fastmediasorter.data.repository.CachedFileListRepository
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.DisplayMode
import com.sza.fastmediasorter.domain.model.FileFilter
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceProfile
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.SortMode
import com.sza.fastmediasorter.domain.model.SyntheticResourceIds
import com.sza.fastmediasorter.domain.usecase.CleanupOrphanedTempFilesUseCase
import com.sza.fastmediasorter.domain.usecase.FavoritesUseCase
import com.sza.fastmediasorter.domain.usecase.ScanFilter
import com.sza.fastmediasorter.domain.usecase.SizeFilter
import com.sza.fastmediasorter.domain.usecase.UpdateResourceUseCase
import com.sza.fastmediasorter.domain.usecase.VerifyCloudAccountAuthUseCase
import com.sza.fastmediasorter.ui.browse.BrowseEvent
import com.sza.fastmediasorter.ui.browse.BrowseState
import com.sza.fastmediasorter.ui.browse.BrowseUnreachableState
import com.sza.fastmediasorter.ui.browse.cache.BrowseCacheManager
import com.sza.fastmediasorter.ui.browse.loading.BrowseLoadingManager
import com.sza.fastmediasorter.ui.browse.normalizeBrowseFolderKey
import com.sza.fastmediasorter.ui.main.ResourceAdapter
import com.sza.fastmediasorter.util.VirtualPathUtils
import dagger.Lazy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

/**
 * Manages the main resource and media-file loading pipeline in the Browse screen.
 *
 * Responsibilities:
 * - Load [MediaResource] from DB, restore state, check DB/TTL cache ([loadResource]).
 * - Scan media files with optional pagination ([loadMediaFiles]).
 * - Delegate standard scan and pagination setup to [BrowseLoadingManager].
 * - Own [loadFilesJob], [loadResourceJob], [stopButtonTimerJob], [shouldStopScan].
 *
 * Extracted from BrowseViewModel (Wave 1 decomposition - IV.1).
 */
// The ViewModel keeps ownership of state, jobs and cross-manager hooks; each one arrives as its own
// callback so this manager never reaches back into the ViewModel.
@Suppress("LongParameterList")
class BrowseResourceLoadManager(
    private val context: Context,
    private val updateResourceUseCase: UpdateResourceUseCase,
    private val cachedFileListRepository: CachedFileListRepository,
    private val verifyCloudAccountAuthUseCase: Lazy<VerifyCloudAccountAuthUseCase>,
    private val favoritesUseCase: FavoritesUseCase,
    private val audioMetadataLoader: com.sza.fastmediasorter.core.util.AudioMetadataLoader,
    private val cleanupOrphanedTempFilesUseCase: CleanupOrphanedTempFilesUseCase,
    private val getResourcesUseCase: com.sza.fastmediasorter.domain.usecase.GetResourcesUseCase,
    private val remoteSourceGate: com.sza.fastmediasorter.core.capability.RemoteSourceAvailabilityGate,
    private val resolveScanFilter: com.sza.fastmediasorter.domain.usecase.ResolveScanFilterUseCase,
    private val mediaScannerFactory: com.sza.fastmediasorter.domain.usecase.MediaScannerFactory,
    private val cacheManager: BrowseCacheManager,
    private val loadingManager: BrowseLoadingManager,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val exceptionHandler: CoroutineContext,
    private val stateFlow: StateFlow<BrowseState>,
    private val updateState: ((BrowseState) -> BrowseState) -> Unit,
    private val sendEvent: (BrowseEvent) -> Unit,
    private val setLoading: (Boolean) -> Unit,
    private val isLoading: () -> Boolean,
    private val getSettings: suspend () -> AppSettings,
    private val resourceId: Long,
    // Suspends until the source's PIN is entered; nothing of the source may be read before it returns.
    private val awaitSourceAccess: suspend (MediaResource) -> Unit,
    private val skipAvailabilityCheck: Boolean,
    private val paginationThreshold: Int,
    // - Job-reference setters (fields owned by BrowseViewModel) -
    private val setLoadFilesJobRef: (Job?) -> Unit,
    private val setLoadResourceJobRef: (Job?) -> Unit,
    private val setStopButtonTimerJobRef: (Job?) -> Unit,
    private val shouldStopScanRef: AtomicBoolean,
    // - Cross-manager callbacks -
    private val loadFavorites: () -> Unit,
    private val onFilesLoadedSaveAndEnrich: suspend (MediaResource, List<MediaFile>) -> Unit,
    private val onHandleLoadingError: (MediaResource, Throwable) -> Unit,
    private val schedulePlayerWarmup: suspend (List<MediaFile>) -> Unit,
    // Every published list passes the session filter read at publish time, so a filter restored
    // before, during or after the load is honoured without a second scan (S4699).
    private val filterForDisplay: (List<MediaFile>) -> List<MediaFile>,
    private val updateResourceMetadata: suspend (MediaResource, Int, Int) -> Unit,
    private val startFileObserver: () -> Unit,
    private val sortFiles: (List<MediaFile>, SortMode, Boolean) -> List<MediaFile>
) {
    private var currentScanJob: Job? = null
    private var tempCleanupJob: Job? = null

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Load (or restore from cache) the resource identified by [resourceId].
     * Calls [loadMediaFiles] internally when a fresh scan is needed.
     */
    fun loadResource(forceRescan: Boolean = false) {
        Timber.d("BrowseResourceLoadManager.loadResource: START - resourceId=$resourceId")
        val job = scope.launch(ioDispatcher + exceptionHandler) {
            setLoading(true)

            if (resourceId == SyntheticResourceIds.FAVORITES) {
                Timber.d("BrowseResourceLoadManager.loadResource: Favorites resource")
                val favoritesResource = MediaResource(
                    id = SyntheticResourceIds.FAVORITES,
                    name = context.getString(R.string.favorites),
                    path = "virtual://favorites",
                    type = ResourceType.LOCAL,
                    isAvailable = true,
                    fileCount = 0,
                    isWritable = false
                )
                updateState {
                    it.copy(
                        resource = favoritesResource,
                        sortMode = SortMode.DATE_DESC,
                        displayMode = DisplayMode.LIST,
                        isCloudResource = false,
                        filter = null
                    )
                }
                loadFavorites()
                return@launch
            }

            val resource = getResourcesUseCase.getById(resourceId)
            if (resource == null) {
                Timber.e("BrowseResourceLoadManager.loadResource: resource not found for id=$resourceId")
                sendEvent(BrowseEvent.ShowError(context.getString(R.string.resource_not_found)))
                setLoading(false)
                return@launch
            }

            // S0391: a disabled source is inert - turn back before any scan/auth/Glide load even if
            // this resource was reached outside the (already-filtered) main list (widget, deep link).
            if (!remoteSourceGate.isEnabled(resource)) {
                Timber.w("BrowseResourceLoadManager.loadResource: source disabled - not loading ${resource.name}")
                sendEvent(BrowseEvent.ShowError(context.getString(R.string.error_resource_unavailable, resource.name)))
                setLoading(false)
                return@launch
            }

            awaitSourceAccess(resource)

            // Configure ConnectionThrottleManager thread count for this resource
            if (resource.recommendedThreads != null) {
                val key = when {
                    resource.path.startsWith("smb://") -> resource.path.substringBefore("/", resource.path)
                    resource.path.startsWith("ftp://") -> "ftp://" + resource.path.substringAfter("://").substringBefore("/")
                    resource.path.startsWith("sftp://") -> "sftp://" + resource.path.substringAfter("://").substringBefore("/")
                    else -> resource.path
                }
                ConnectionThrottleManager.setRecommendedThreads(key, resource.recommendedThreads)
                val logTarget = if (resource.exchangeAccount != null) "exchange:${resource.id}" else key
                Timber.d(
                    "BrowseResourceLoadManager: configured throttle for %s x %s",
                    logTarget,
                    resource.recommendedThreads,
                )
            }

            Timber.d("BrowseResourceLoadManager.loadResource: '${resource.name}' type=${resource.type} fileCount=${resource.fileCount}")
            Timber.i("║ supportedMediaTypes: ${resource.supportedMediaTypes.map { it.name }}")

            val isNetworkResource = resource.type in setOf(ResourceType.SMB, ResourceType.SFTP, ResourceType.FTP)
            val looksEmptyAndReadOnly = !isNetworkResource && resource.fileCount == 0 && !resource.isWritable
            val watchNotConnected = resource.type == ResourceType.WEAR_WATCH && !resource.isAvailable
            if (!skipAvailabilityCheck && (looksEmptyAndReadOnly || watchNotConnected)) {
                Timber.w("BrowseResourceLoadManager.loadResource: unavailable resource")
                val errorMessage = if (resource.type == ResourceType.WEAR_WATCH) {
                    context.getString(R.string.paired_watch_not_connected)
                } else {
                    context.getString(R.string.error_resource_unavailable, resource.name)
                }
                val safePath = if (resource.exchangeAccount != null || !resource.exchangeDeviceName.isNullOrBlank()) {
                    ResourceAdapter.displayPath(resource)
                } else {
                    resource.path
                }
                sendEvent(BrowseEvent.ShowError(
                    message = errorMessage,
                    details = "Resource ID: ${resource.id}\nType: ${resource.type}\nPath: $safePath"
                ))
                setLoading(false)
                return@launch
            }

            val isCloudResource = resource.type == ResourceType.CLOUD
            val restoredFilter = if (!resource.allFiles && resource.supportedMediaTypes.size < 7) {
                FileFilter(mediaTypes = resource.supportedMediaTypes)
            } else null

            Timber.d("BrowseResourceLoadManager.loadResource: restoredFilter=${restoredFilter != null}, sortMode=${resource.sortMode}")

            val initialSubfolderMode = resource.scanSubdirectories && resource.showSubfoldersAsItems
            val effectiveDisplayMode = if (resource.isAudioOnly()) DisplayMode.LIST else resource.displayMode
            val effectiveResource = if (resource.displayMode != effectiveDisplayMode) resource.copy(displayMode = effectiveDisplayMode) else resource

            val effectiveSortMode = if (resource.sortMode == SortMode.NAME_ASC) {
                when (resource.profile) {
                    ResourceProfile.AUDIO_LIBRARY -> SortMode.ARTIST_ASC
                    ResourceProfile.PHOTO_STORAGE -> SortMode.DATE_TAKEN_DESC
                    else -> resource.sortMode
                }
            } else resource.sortMode

            updateState {
                it.copy(
                    resource = effectiveResource,
                    sortMode = effectiveSortMode,
                    displayMode = effectiveDisplayMode,
                    isCloudResource = isCloudResource,
                    // A saved filter restored before this point must survive the resource defaults.
                    filter = it.filter ?: restoredFilter,
                    isSubfolderMode = initialSubfolderMode,
                    currentPath = null,
                    pathStack = emptyList(),
                    currentFolderName = null,
                    folderNameStack = emptyList(),
                    filteredOutCount = 0,
                    typeGatedOutCount = 0,
                )
            }

            if (effectiveResource != resource) updateResourceUseCase(effectiveResource)

            // Try DB-cached file list (rememberFileList mode)
            if (resource.rememberFileList && !forceRescan && !initialSubfolderMode) {
                try {
                    val dbCache = cachedFileListRepository.getCachedFiles(resource.id)
                    if (!dbCache.isNullOrEmpty()) {
                        val filtered = if (!resource.allFiles && resource.supportedMediaTypes.isNotEmpty()) {
                            dbCache.filter { it.isDirectory || resource.supportedMediaTypes.contains(it.type) }
                        } else dbCache
                        audioMetadataLoader.warmMemoryCacheForResource(resource.id)
                        MediaFilesCacheManager.setCachedList(resource.id, filtered)
                        updateState {
                            it.copy(
                                mediaFiles = filterForDisplay(filtered),
                                mediaFilesPath = normalizeBrowseFolderKey(it.currentPath ?: effectiveResource.path),
                                totalFileCount = filtered.size,
                                unreachableState = cachedUnreachableState(resource),
                            )
                        }
                        schedulePlayerWarmup(filtered)
                        setLoading(false)
                        updateResourceMetadata(resource, filtered.size, -1)
                        onFilesLoadedSaveAndEnrich(resource, filtered)
                        Timber.i("BrowseResourceLoadManager.loadResource: loaded ${filtered.size} from DB cache")
                        return@launch
                    }
                } catch (e: Exception) {
                    e.errorUnlessCancellation("BrowseResourceLoadManager.loadResource: DB cache load failed")
                }
            }

            // Cloud: verify authentication before starting any scan work
            if (!checkCloudAuthBeforeScan(resource)) {
                setLoading(false)
                return@launch
            }

            // TTL-based RAM cache check
            when (val cacheResult = cacheManager.checkCache(
                filter = restoredFilter ?: FileFilter(),
                lastBrowseDate = resource.lastBrowseDate,
                folderChangedSinceBrowse = isFolderChangedSinceBrowse(resource)
            )) {
                is BrowseCacheManager.CacheCheckResult.UseCache -> {
                    if (cacheResult.files.isNotEmpty()) {
                        // Virtual resources hold real file paths whose parent never equals virtual://...
                        var filteredFiles = if (
                            resource.scanSubdirectories || VirtualPathUtils.isVirtualPath(resource.path)
                        ) {
                            cacheResult.files
                        } else {
                            val rootPath = resource.path.trimEnd('/')
                            cacheResult.files.filter { file ->
                                if (file.isDirectory) return@filter false
                                file.path.trimEnd('/').substringBeforeLast('/', "").trimEnd('/') == rootPath
                            }
                        }
                        if (!resource.allFiles && resource.supportedMediaTypes.isNotEmpty()) {
                            filteredFiles = filteredFiles.filter {
                                it.isDirectory || resource.supportedMediaTypes.contains(it.type)
                            }
                        }
                        val reconciledFiles = try {
                            val paths = filteredFiles.filter { !it.isDirectory }.map { it.path }
                            if (paths.isEmpty()) filteredFiles
                            else {
                                val favMap = favoritesUseCase.getFavoritesForPaths(paths)
                                filteredFiles.map {
                                    if (it.isDirectory) it else it.copy(isFavorite = favMap[it.path] == true)
                                }
                            }
                        } catch (e: Exception) {
                            Timber.e(e, "BrowseResourceLoadManager.loadResource: favorites reconcile failed")
                            filteredFiles
                        }
                        audioMetadataLoader.warmMemoryCacheForResource(resource.id)
                        val visibleFiles = filterForDisplay(reconciledFiles)
                        updateState {
                            it.copy(
                                mediaFiles = visibleFiles,
                                mediaFilesPath = normalizeBrowseFolderKey(it.currentPath ?: resource.path),
                                totalFileCount = reconciledFiles.size,
                                unreachableState = cachedUnreachableState(resource),
                            )
                        }
                        schedulePlayerWarmup(reconciledFiles)
                        setLoading(false)
                        updateResourceMetadata(resource, reconciledFiles.size, -1)
                        onFilesLoadedSaveAndEnrich(resource, reconciledFiles)
                        if (resource.type == ResourceType.LOCAL) {
                            reportFilterSuppressedFiles(
                                resource,
                                resolveScanFilter(resource, getSettings()),
                                reconciledFiles.count { !it.isDirectory }
                            )
                        }
                        Timber.d("BrowseResourceLoadManager.loadResource: cache hit - ${reconciledFiles.size} files")
                        return@launch
                    }
                }
                is BrowseCacheManager.CacheCheckResult.Rescan ->
                    Timber.d("BrowseResourceLoadManager.loadResource: cache rejected - ${cacheResult.reason}")
            }

            Timber.d("BrowseResourceLoadManager.loadResource: starting fresh scan")
            loadMediaFiles()
        }
        setLoadResourceJobRef(job)
    }

    /**
     * Scan the current resource's media files.
     * Cancels any in-flight scan, starts a new [loadFilesJob].
     */
    fun loadMediaFiles() {
        val resource = stateFlow.value.resource ?: return
        val showStopImmediately = resource.type == ResourceType.SMB ||
            resource.type == ResourceType.SFTP ||
            resource.type == ResourceType.FTP

        if (resource.id == -100L) { loadFavorites(); return }

        Timber.d("BrowseResourceLoadManager.loadMediaFiles: '${resource.name}' (id=${resource.id})")

        // Cancel any previous scan before starting a new one
        if (currentScanJob?.isActive == true) {
            currentScanJob?.cancel()
        }
        shouldStopScanRef.set(false)
        // Clear any prior totalFileCount so the header shows Counting.. rather than a stale
        // count from a previous scan or subfolder mode while the new scan is in flight.
        updateState {
            it.copy(
                loadingProgress = 0,
                totalFileCount = null,
                isScanCancellable = showStopImmediately,
            )
        }

        // S1301: a while(true) progress ticker used to be launched here as a sibling of filesJob. Its
        // body only wrote a captured local (leftover from removed progress logging), and cancelling
        // the scan - STOP, onStop, or a superseding navigation - never cancelled it, so every
        // cancelled scan orphaned a 2 s ticker on viewModelScope until the screen died.
        val filesJob = scope.launch(ioDispatcher + exceptionHandler) {
            setLoading(true)
            shouldStopScanRef.set(false)

            launchTempCleanup(resource)

            // Network scans can sit on large remote trees before the first visible batch arrives.
            // Expose STOP immediately there; keep the delayed button for local/cloud scans.
            val stopTimerJob = if (showStopImmediately) {
                setStopButtonTimerJobRef(null)
                Timber.d("BrowseResourceLoadManager: network scan, showing STOP button immediately")
                null
            } else launch {
                delay(5_000L)
                if (isLoading()) {
                    updateState { it.copy(isScanCancellable = true) }
                    Timber.d("BrowseResourceLoadManager: scan >5s, showing STOP button")
                }
            }
            setStopButtonTimerJobRef(stopTimerJob)

            val settings = getSettings()
            // S1584: resolved in one place so the main-screen card counter cannot promise files this
            // scan will drop. Keeping a second copy of the derivation here is what let the two drift.
            val scanFilter = resolveScanFilter(resource, settings)
            val sizeFilter = scanFilter.sizeFilter
            val effectiveMediaTypes = scanFilter.mediaTypes
            val resourceForScan = if (effectiveMediaTypes != resource.supportedMediaTypes) {
                resource.copy(supportedMediaTypes = effectiveMediaTypes)
            } else {
                resource
            }

            // Do not re-seed state.totalFileCount from resource.fileCount before the scan emits:
            // after toggling options such as showSubfoldersAsItems, resource.fileCount still holds
            // the pre-edit count and would render a stale header figure while Loading.. is shown.

            // S2195: this catch only ever sees exceptions from finalizeLoadedFiles' post-scan work
            // (sort/favorites/cache/save-enrich) - real scan failures (timeout, connection loss, auth)
            // are already caught non-throwing inside BrowseLoadingManager's flow .catch and routed to
            // handleLoadingError. A blind retry of deterministic post-processing protects against
            // nothing; route through the same classified error path the scan-failure case already uses.
            try {
                val scannedUnfilteredFileCount = loadMediaFilesStandard(resource, resourceForScan, sizeFilter)
                reportFilterSuppressedFiles(resource, scanFilter, scannedUnfilteredFileCount)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "BrowseResourceLoadManager.loadMediaFiles: error")
                onHandleLoadingError(resource, e)
            } finally {
                stopTimerJob?.cancel()
            }
        }
        currentScanJob = filesJob
        setLoadFilesJobRef(filesJob)
    }

    /** Cancel [loadFilesJob] and set [shouldStopScan] (used by navigation manager). */
    fun cancelLoad(loadFilesJob: Job?) {
        loadFilesJob?.cancel()
        currentScanJob?.cancel()
        currentScanJob = null
        tempCleanupJob?.cancel()
        tempCleanupJob = null
        shouldStopScanRef.set(true)
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    /**
     * Only the root folder's mtime is read: a change inside a sub-folder of a recursive resource does
     * not move it. Remote types return null from the scanner and keep the cache as before.
     */
    private suspend fun isFolderChangedSinceBrowse(resource: MediaResource): Boolean {
        val lastBrowse = resource.lastBrowseDate
        if (resource.type != ResourceType.LOCAL || lastBrowse == null) return false
        val modified = try {
            mediaScannerFactory.getScanner(resource.type).folderLastModified(resource.path)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "BrowseResourceLoadManager: folder mtime probe failed")
            null
        }
        return modified != null && modified > lastBrowse
    }

    /**
     * The cleanup runs beside the scan, never in front of it: on a dead network host its listing waits
     * out a full connect timeout, and the loading state and the STOP button must not queue behind that.
     * A scan that listed an orphan before it was deleted shows it as media (`normalizeName` strips
     * `.temp_copy`), so a cleanup that removed something restarts the scan once; the second cleanup
     * finds nothing, which ends the chain.
     */
    private fun launchTempCleanup(resource: MediaResource) {
        tempCleanupJob?.cancel()
        tempCleanupJob = scope.launch(ioDispatcher + exceptionHandler) {
            val removed = try {
                cleanupOrphanedTempFilesUseCase(resource.path).fold(
                    onSuccess = { n ->
                        if (n > 0) Timber.i("BrowseResourceLoadManager: cleaned $n orphaned temp file(s)")
                        n
                    },
                    onFailure = { e ->
                        Timber.w(e, "BrowseResourceLoadManager: temp cleanup failed (non-critical)")
                        0
                    }
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "BrowseResourceLoadManager: temp cleanup exception (non-critical)")
                0
            }
            if (removed > 0 && !shouldStopScanRef.get() && stateFlow.value.resource?.id == resource.id) {
                loadMediaFiles()
            }
        }
    }

    /**
     * An empty list means one of two different things, and the empty state used to assert the wrong
     * one - "we checked twice" reads as a promise the folder really holds nothing, so the user does
     * not look again. S1584: re-count with the size ceilings lifted, so a folder emptied by the size
     * filter can be told apart from a folder that is genuinely empty, and say which one happened.
     */
    internal suspend fun reportFilterSuppressedFiles(
        resource: MediaResource,
        scanFilter: ScanFilter,
        unfilteredFileCount: Int
    ) {
        // A scan the user stopped also ends with an empty list, and blaming the size filter for it
        // would be a second false explanation on top of the one this ticket removes.
        if (shouldStopScanRef.get()) {
            clearSuppressedCounts()
            return
        }
        val currentState = stateFlow.value
        val inSubfolderMode = currentState.isSubfolderMode
        val effectivePath = if (inSubfolderMode) currentState.currentPath ?: resource.path else resource.path
        val effectiveScanSubdirectories = if (inSubfolderMode) false else resource.scanSubdirectories
        val showHiddenFiles = getSettings().showHiddenFiles || resource.showHiddenFiles
        val unbounded = resolveScanFilter.withoutSizeBounds(scanFilter)
        val hasSizeBounds = unbounded.sizeFilter != scanFilter.sizeFilter
        if (unfilteredFileCount > 0) {
            val sizeSuppressed = if (
                hasSizeBounds &&
                resource.type == ResourceType.LOCAL &&
                !inSubfolderMode
            ) {
                val unboundedCount = probeSuppressedCount(
                    resource,
                    unbounded,
                    effectivePath,
                    effectiveScanSubdirectories,
                    showHiddenFiles,
                    "size-filter-partial",
                )
                (unboundedCount - unfilteredFileCount).coerceAtLeast(0)
            } else {
                0
            }
            if (stateFlow.value.filteredOutCount != sizeSuppressed || stateFlow.value.typeGatedOutCount != 0) {
                updateState { it.copy(filteredOutCount = sizeSuppressed, typeGatedOutCount = 0) }
            }
            return
        }
        val sizeSuppressed = if (!hasSizeBounds) {
            0
        } else {
            probeSuppressedCount(
                resource,
                unbounded,
                effectivePath,
                effectiveScanSubdirectories,
                showHiddenFiles,
                "size-filter",
            )
        }
        // S1696: a globally switched-off media type is the second way this list can be empty while
        // the folder is not. Probed only when the size filter did not already explain the emptiness -
        // two explanations at once help nobody, and the size one is the narrower claim.
        val ungated = resolveScanFilter.withoutGlobalTypeGate(resource, scanFilter)
        val typeSuppressed = if (sizeSuppressed > 0 || ungated.mediaTypes == scanFilter.mediaTypes) {
            0
        } else {
            probeSuppressedCount(
                resource,
                ungated,
                effectivePath,
                effectiveScanSubdirectories,
                showHiddenFiles,
                "type-gate",
            )
        }
        updateState { it.copy(filteredOutCount = sizeSuppressed, typeGatedOutCount = typeSuppressed) }
    }

    private fun clearSuppressedCounts() {
        if (stateFlow.value.filteredOutCount != 0 || stateFlow.value.typeGatedOutCount != 0) {
            updateState { it.copy(filteredOutCount = 0, typeGatedOutCount = 0) }
        }
    }

    /**
     * Counts what a widened filter would have returned, so the empty state can name the filter that
     * emptied it. The probe is an explanation: failing to explain must not turn an empty list into
     * an error, so a failure falls back to the plain empty state.
     */
    @Suppress("LongParameterList")
    private suspend fun probeSuppressedCount(
        resource: MediaResource,
        widened: ScanFilter,
        effectivePath: String,
        scanSubdirectories: Boolean,
        showHiddenFiles: Boolean,
        probeName: String
    ): Int = try {
        mediaScannerFactory.getScanner(resource.type).getFileCount(
            path = effectivePath,
            supportedTypes = widened.mediaTypes,
            sizeFilter = widened.sizeFilter,
            credentialsId = resource.credentialsId,
            scanSubdirectories = scanSubdirectories,
            showHiddenFiles = showHiddenFiles,
        )
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.w(e, "BrowseResourceLoadManager: $probeName probe failed")
        0
    }

    /**
     * Early auth guard - runs before any scan scaffolding is allocated.
     * Returns true if scan may proceed; false if an auth event was emitted and scan must be aborted.
     */
    private suspend fun checkCloudAuthBeforeScan(resource: MediaResource): Boolean {
        val provider = resource.cloudProvider
        return when {
            resource.type != ResourceType.CLOUD -> true
            provider == null -> {
                sendEvent(BrowseEvent.ShowError(context.getString(R.string.error_cloud_provider_not_configured)))
                false
            }
            else -> checkAccountAuth(resource, provider)
        }
    }

    /** FMSAND-5674: the resource's own account, never whichever account of the provider is live. */
    private suspend fun checkAccountAuth(resource: MediaResource, provider: CloudProvider): Boolean {
        val allowed = verifyCloudAccountAuthUseCase.get().invoke(resource, provider)
        if (!allowed) {
            Timber.w("BrowseResourceLoadManager: $provider account has no session - emitting auth required")
            sendEvent(BrowseEvent.ShowCloudAuthenticationRequired(provider))
        }
        return allowed
    }

    private suspend fun loadMediaFilesStandard(
        originalResource: MediaResource,
        resourceForScan: MediaResource,
        sizeFilter: SizeFilter
    ): Int {
        val settings = getSettings()
        val showHiddenFiles = settings.showHiddenFiles || originalResource.showHiddenFiles
        var scannedUnfilteredFileCount = 0

        val callbacks = object : BrowseLoadingManager.LoadingCallbacks {
            override suspend fun updateLoadingProgress(progress: Int) {
                updateState { it.copy(loadingProgress = progress) }
            }

            override suspend fun updateState(
                mediaFiles: List<MediaFile>,
                loadingProgress: Int,
                totalFileCount: Int,
                isScanCancellable: Boolean
            ) {
                scannedUnfilteredFileCount = mediaFiles.count { !it.isDirectory }
                this@BrowseResourceLoadManager.updateState {
                    it.copy(
                        mediaFiles = filterForDisplay(mediaFiles),
                        mediaFilesPath = normalizeBrowseFolderKey(it.currentPath ?: originalResource.path),
                        loadingProgress = loadingProgress,
                        totalFileCount = totalFileCount,
                        isScanCancellable = isScanCancellable,
                        unreachableState = null,
                    )
                }
                schedulePlayerWarmup(mediaFiles)
            }

            override fun setLoading(loading: Boolean) = this@BrowseResourceLoadManager.setLoading(loading)

            override suspend fun handleLoadingError(resource: MediaResource, error: Throwable) =
                onHandleLoadingError(originalResource, error)

            // Only a completed scan reaches this callback (the cached-list paths call the function
            // directly), so the source answered and any earlier "unavailable" mark is stale.
            // Persist against originalResource so scan-time media types (allFiles expansion or
            // global/flavor gates) never overwrite supportedMediaTypes in Room.
            override suspend fun updateResourceMetadata(resource: MediaResource, fileCount: Int, subfolderCount: Int) {
                this@BrowseResourceLoadManager.updateState { it.copy(unreachableState = null) }
                this@BrowseResourceLoadManager.updateResourceMetadata(
                    originalResource.copy(isAvailable = true),
                    fileCount,
                    subfolderCount
                )
            }

            override suspend fun onFilesLoaded(resource: MediaResource, files: List<MediaFile>) =
                onFilesLoadedSaveAndEnrich(originalResource, files)

            override fun startFileObserver() = this@BrowseResourceLoadManager.startFileObserver()

            override fun sortFiles(files: List<MediaFile>, sortMode: SortMode, forceSort: Boolean): List<MediaFile> =
                this@BrowseResourceLoadManager.sortFiles(files, sortMode, forceSort)
        }

        val currentState = stateFlow.value
        loadingManager.loadFilesStandard(
            BrowseLoadingManager.StandardScanRequest(
                resource = resourceForScan,
                sortMode = currentState.sortMode,
                sizeFilter = sizeFilter,
                shouldStopScan = shouldStopScanRef,
                showHiddenFiles = showHiddenFiles,
                currentPath = currentState.currentPath,
                isSubfolderMode = currentState.isSubfolderMode,
            ),
            callbacks = callbacks
        )
        return scannedUnfilteredFileCount
    }

    /**
     * When reopening a cached list for a network resource already marked unavailable, start in the
     * collapsed stale-list strip so the user knows the list is from a prior visit without flashing
     * a full red alert before they ask to refresh.
     */
    private fun cachedUnreachableState(resource: MediaResource): BrowseUnreachableState? {
        val isNetwork = resource.type in setOf(ResourceType.SMB, ResourceType.SFTP, ResourceType.FTP)
        if (!isNetwork || resource.isAvailable) return null
        val messageRes = when {
            resource.isPcCompanionOrigin -> R.string.error_companion_unreachable
            resource.isCompanionOrigin -> R.string.error_shared_device_unreachable
            else -> R.string.connection_failed
        }
        return BrowseUnreachableState(
            message = context.getString(messageRes),
            isPcCompanion = resource.isPcCompanionOrigin,
            alertDismissed = true,
        )
    }
}
