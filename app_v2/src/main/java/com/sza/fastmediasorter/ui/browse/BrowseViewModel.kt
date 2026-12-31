package com.sza.fastmediasorter.ui.browse

import android.content.Context
import androidx.core.content.edit
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.debug.MemoryEnduranceTracker
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.security.SourcePinProofs
import com.sza.fastmediasorter.core.security.SourcePinSession
import com.sza.fastmediasorter.core.ui.BaseViewModel
import com.sza.fastmediasorter.core.ui.UiState
import com.sza.fastmediasorter.data.network.ConnectionThrottleManager
import com.sza.fastmediasorter.data.network.exceptions.BrowseFriendlyErrorResolver
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.FileFilter
import com.sza.fastmediasorter.domain.model.FolderUnavailableException
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.SortMode
import com.sza.fastmediasorter.domain.model.UndoOperation
import com.sza.fastmediasorter.domain.usecase.PrepareInlineAudioUseCase.InlineAudioException
import com.sza.fastmediasorter.domain.usecase.discardCopies
import com.sza.fastmediasorter.ui.browse.managers.BrowseFolderCountManager
import com.sza.fastmediasorter.ui.browse.managers.BrowseNavigationManager
import com.sza.fastmediasorter.ui.browse.managers.BrowseResourceLoadManager
import com.sza.fastmediasorter.ui.browse.undo.BrowseUndoManager
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import javax.inject.Inject

enum class PlaybackStatus { IDLE, PLAYING, PAUSED }

data class InlinePlayerState(
    val playingPath: String? = null,
    val status: PlaybackStatus = PlaybackStatus.IDLE,
    val downloadingPath: String? = null,
    val downloadProgressPercent: Int = 0
)

@HiltViewModel
class BrowseViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val remoteAccess: BrowseRemoteAccessDependencies,
    private val cleanupUseCases: BrowseCleanupUseCases,
    private val contentDiscovery: BrowseContentDiscoveryDependencies,
    private val persistedState: BrowsePersistedStateDependencies,
    // Public - external reads keep reaching fileOperationUseCase via this holder (S1350).
    val contentAuthoringUseCases: BrowseContentAuthoringUseCases,
    private val fileMutation: BrowseFileMutationDependencies,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    savedStateHandle: SavedStateHandle
) : BaseViewModel<BrowseState, BrowseEvent>() {

    companion object {
        // Large-folder threshold: above this count the browse path force-sorts + prefers the cache.
        private const val PAGINATION_THRESHOLD = 500

        // S3765: the limited-reach watermark lives in the app's default prefs file - the same file
        // and key BrowseStateUiUpdater read before the I/O moved into this view model.
        private const val PREF_REACH_NOTICE_SHOWN = "reach_limited_notice_shown"
    }

    // Read untyped: a typed get<Long> checkcasts before any fallback runs, so an extra delivered
    // as String by an external intent crashed here instead of reaching the toLongOrNull branch.
    private val resourceId: Long = when (val raw = savedStateHandle.get<Any?>("resourceId")) {
        is Long -> raw
        is String -> raw.toLongOrNull() ?: 0L
        else -> 0L
    }

    /** The PIN gate of the source this screen shows. */
    val sourcePinSession = SourcePinSession(resourceId, savedStateHandle.get<String>(SourcePinProofs.EXTRA_PROOF))

    // S0028: per-window resume state isolation
    private val windowId: String = savedStateHandle.get<String>("extra_window_id")
        ?: com.sza.fastmediasorter.domain.repository.ResumeStateRepository.WINDOW_ID_MAIN
    private val windowIdProvider: () -> String = { windowId }

    // S0730: single shared settings StateFlow for every Browse observer. Previously each observer
    // collected settingsRepository.getSettings() independently, so the cold flow rebuilt the
    // ~150-field AppSettings (with a glidePrefs side-effect write) once per observer on every
    // settings write. Sharing collapses that to a single upstream collection; flowOn(Default) keeps
    // the rebuild off Main; Eagerly so .value is current for synchronous reads.
    val settings: StateFlow<AppSettings> = fileMutation.settingsRepository.getSettings()
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())

    val fileListUiState: StateFlow<UiState<BrowseState>> =
        createUiState { currentState -> currentState.mediaFiles.isEmpty() }

    private val skipAvailabilityCheck: Boolean = savedStateHandle.get<Boolean>("skipAvailabilityCheck") ?: false
    
    // Resume extras (from MainActivity resume logic)
    private val resumeInitialFolderPath: String? = savedStateHandle.get<String>("initialFolderPath")
    private val resumeInitialFilePath: String? = savedStateHandle.get<String>("initialFilePath")
    private val resumeIsPlaying: Boolean? = savedStateHandle.get<Boolean>("resumeIsPlaying")
    
    // Selection management
    private val selectionManager =
        com.sza.fastmediasorter.ui.browse.selection.BrowseSelectionManager(savedStateHandle)

    // Undo management
    private val undoManager: BrowseUndoManager = BrowseUndoManager(
        context = context,
        statsSink = persistedState.statsSink,
        fileOperationUseCase = contentAuthoringUseCases.fileOperationUseCase,
        callbacks = object : com.sza.fastmediasorter.ui.browse.undo.BrowseUndoManager.UndoCallbacks {
            override suspend fun addFilesToList(files: List<MediaFile>) {
                addFiles(files)
            }
            override suspend fun reloadFileList() {
                loadResource()
            }
            override fun createMediaFileFromFile(file: java.io.File): MediaFile {
                return this@BrowseViewModel.createMediaFileFromFile(file)
            }
            override fun showMessage(message: String) {
                sendEvent(BrowseEvent.ShowMessage(message))
            }
            override fun showUndoToast(operationType: String) {
                sendEvent(BrowseEvent.ShowUndoToast(operationType, undoManager.undoState.value.lastOperation))
            }
            override fun showError(message: String, details: String?, exception: Throwable?) {
                sendEvent(BrowseEvent.ShowError(message, details, exception))
            }
            override suspend fun renameViaFileOperation(currentPath: String, originalName: String): Boolean {
                // Preserve smb://, sftp://, ftp://, cloud:// schemes: java.io.File collapses "//" to "/".
                val file = object : java.io.File(currentPath) {
                    override fun getPath(): String = currentPath
                    override fun getAbsolutePath(): String = currentPath
                }
                val operation = com.sza.fastmediasorter.domain.usecase.FileOperation.Rename(file, originalName)
                val result = contentAuthoringUseCases.fileOperationUseCase.execute(operation)
                return result is com.sza.fastmediasorter.domain.usecase.FileOperationResult.Success
            }
            override suspend fun enqueueDirectoryUndoTransfer(
                treePaths: List<String>,
                destinationParent: String,
            ): Boolean = directoryUndoTransfer?.invoke(treePaths, destinationParent) ?: false

            override suspend fun deleteDirectoryTrees(treePaths: List<String>): Int =
                kotlinx.coroutines.withContext(ioDispatcher) {
                    cleanupUseCases.deleteDirectoriesUseCase.deletePaths(treePaths).getOrDefault(0)
                }

            override suspend fun confirmDestructiveUndo(treeCount: Int): Boolean {
                val decision = kotlinx.coroutines.CompletableDeferred<Boolean>()
                // A confirmation still on screen is superseded rather than left to hang - only one
                // undo can be in flight, so the older prompt can no longer be answered meaningfully.
                pendingUndoFolderCopyDecision?.complete(false)
                pendingUndoFolderCopyDecision = decision
                sendEvent(BrowseEvent.ShowUndoFolderCopyConfirm(treeCount))
                return decision.await()
            }
        }
    )

    /**
     * S1326: completed by the Activity when the copy-undo confirmation is answered or dismissed.
     * Left uncompleted it would park the undo coroutine forever, so every exit path answers it -
     * including Activity destruction via [onDirectoryUndoHostDestroyed].
     */
    private var pendingUndoFolderCopyDecision: kotlinx.coroutines.CompletableDeferred<Boolean>? = null

    fun onUndoFolderCopyDecision(confirmed: Boolean) {
        pendingUndoFolderCopyDecision?.complete(confirmed)
        pendingUndoFolderCopyDecision = null
    }

    /**
     * S1326: set by BrowseManagerInitializer once the Activity-scoped BrowseFileOperationsManager exists.
     * Held as a function rather than a manager reference - that manager owns an Activity Context and a
     * LifecycleOwner, and a ViewModel field pointing at either outlives the Activity as a leak.
     * Unset means the Activity is gone, which reads as "cannot enqueue" rather than as a crash.
     */
    var directoryUndoTransfer: (suspend (List<String>, String) -> Boolean)? = null

    /** Drops the Activity-bound hook and answers any confirmation still awaiting an on-screen dialog. */
    fun onDirectoryUndoHostDestroyed() {
        directoryUndoTransfer = null
        onUndoFolderCopyDecision(confirmed = false)
    }
    
    // File list management
    private val fileListManager = com.sza.fastmediasorter.ui.browse.filelist.BrowseFileListManager(resourceId)
    
    private val metadataManager = com.sza.fastmediasorter.ui.browse.metadata.BrowseMetadataManager(
        updateResourceUseCase = contentAuthoringUseCases.updateResourceUseCase,
        ioDispatcher = ioDispatcher
    )
    
    private val loadingManager = com.sza.fastmediasorter.ui.browse.loading.BrowseLoadingManager(
        getMediaFilesUseCase = contentDiscovery.getMediaFilesUseCase,
        favoritesUseCase = persistedState.favoritesUseCase,
        resourceId = resourceId,
        viewModelScope = viewModelScope,
        ioDispatcher = ioDispatcher,
        paginationThreshold = PAGINATION_THRESHOLD
    )
    
    private val cacheManager = com.sza.fastmediasorter.ui.browse.cache.BrowseCacheManager(
        resourceId = resourceId,
        paginationThreshold = PAGINATION_THRESHOLD
    )
    
    // Subfolder navigation management (delegated to BrowseNavigationManager)
    private val navigationManager: BrowseNavigationManager = BrowseNavigationManager(
        context = context,
        scope = viewModelScope,
        ioDispatcher = ioDispatcher,
        stateFlow = state,
        updateState = { update -> updateState(update) },
        sendEvent = { event -> sendEvent(event) },
        setLoading = { isLoading -> setLoading(isLoading) },
        mediaScannerFactory = contentDiscovery.mediaScannerFactory,
        cancelLoad = { resourceLoadManager.cancelLoad(loadFilesJob) },
        onLoadMediaFiles = { resourceLoadManager.loadMediaFiles() },
        onLoadResource = { resourceLoadManager.loadResource() }
    ).also { manager ->
        manager.sizeFilterFor = { contentDiscovery.resolveScanFilterUseCase(it, getSettings()).sizeFilter }
    }

    private val folderCountManager: BrowseFolderCountManager = BrowseFolderCountManager(
        scope = viewModelScope,
        ioDispatcher = ioDispatcher,
        stateFlow = state,
        mediaScannerFactory = contentDiscovery.mediaScannerFactory,
        callbacks = object : BrowseFolderCountManager.Callbacks {
            override fun updateState(transform: (BrowseState) -> BrowseState) {
                this@BrowseViewModel.updateState(transform)
            }
            override fun onCountResolved(parentPath: String, folderPath: String, count: Int) {
                navigationManager.updateCachedFolderChildCount(parentPath, folderPath, count)
            }
            override fun showHiddenFiles(): Boolean = settings.value.showHiddenFiles
        }
    )

    // File observer management (delegated to BrowseFileObserverManager)
    private val fileObserverManager = com.sza.fastmediasorter.ui.browse.managers.BrowseFileObserverManager(
        scope = viewModelScope,
        stateFlow = state,
        updateState = { update -> updateState(update) },
        onRemoveFiles = { paths -> removeFiles(paths) },
        onReloadFiles = { reloadFiles() },
        onSortFiles = { files, sortMode -> sortFiles(files, sortMode, forceSort = true) },
        // S0242 Phase 05 - Route delete / move events through MutationJournal so the
        // Reconciler picks them up on next onResume (single source-mutation reader).
        resourceId = resourceId,
        mutationJournal = fileMutation.mutationJournal,
        pathNormalizer = fileMutation.pathNormalizer
    )

    // Job for current file loading operation (to cancel on reload)
    private var loadFilesJob: Job? = null
    
    // Job for loadResource() - ensures only one loadResource runs at a time
    private var loadResourceJob: Job? = null
    
    // Job for reloadFiles() - ensures only one reload runs at a time
    private var reloadFilesJob: Job? = null
    
    // Graceful stop flag: when true, scanner should stop and return partial results
    private val shouldStopScan = java.util.concurrent.atomic.AtomicBoolean(false)
    
    // Job for delayed STOP button visibility (10 seconds after scan start)
    private var stopButtonTimerJob: Job? = null

    // --- Loading aux: error formatting, audio enrichment, ExoPlayer warmup ---
    private val auxManager = com.sza.fastmediasorter.ui.browse.managers.BrowseLoadingAuxManager(
        context = context,
        updateResourceUseCase = contentAuthoringUseCases.updateResourceUseCase,
        cachedMediaMetadataExtractor = contentDiscovery.cachedMediaMetadataExtractor,
        cachedFileListRepository = contentDiscovery.cachedFileListRepository,
        scope = viewModelScope,
        ioDispatcher = ioDispatcher,
        exceptionHandler = exceptionHandler,
        stateFlow = state,
        updateState = { update -> updateState(update) },
        sendEvent = { event -> sendEvent(event) },
        setLoading = { isLoading -> setLoading(isLoading) },
        getSettings = { getSettings() },
        resourceId = resourceId,
        onHandleError = { e -> handleError(e) },
        getDeadCompanionRecoveryChannels = remoteAccess.getDeadCompanionRecoveryChannelsUseCase
    )

    // --- Inline Audio Player (delegated to BrowseInlineAudioManager) ---
    private val audioManager = com.sza.fastmediasorter.ui.browse.managers.BrowseInlineAudioManager(
        context = context,
        prepareInlineAudioUseCase = remoteAccess.prepareInlineAudioUseCase,
        saveResumeStateUseCase = persistedState.saveResumeStateUseCase,
        windowIdProvider = windowIdProvider,
        scope = viewModelScope,
        stateFlow = state,
        onNavigateToFolder = { path -> enterFolder(path) },
        onPlaybackError = ::handleInlineAudioError,
        ioDispatcher = ioDispatcher,
    )
    val inlinePlayerState: StateFlow<InlinePlayerState> = audioManager.inlinePlayerState

    private fun handleInlineAudioError(throwable: Throwable) {
        when {
            BrowseFriendlyErrorResolver.isLocalNetworkPermissionDenied(throwable) ->
                sendEvent(BrowseEvent.ShowLocalNetworkPermissionRequired)
            BrowseFriendlyErrorResolver.isPinRefused(throwable) -> {
                val resource = state.value.resource
                if (resource != null) {
                    sendEvent(BrowseEvent.RequestResourcePin(resource.id, resource.name))
                } else {
                    sendEvent(BrowseEvent.ShowError(BrowseFriendlyErrorResolver.message(context, throwable)))
                }
            }
            throwable is InlineAudioException.MissingCredentials ->
                sendEvent(
                    BrowseEvent.ShowError(
                        message = context.getString(R.string.player_credentials_missing),
                        exception = throwable,
                    )
                )
            throwable is InlineAudioException.InvalidPath ||
                throwable is InlineAudioException.UnsupportedScheme ||
                throwable is InlineAudioException.UnsupportedFormat ||
                throwable is InlineAudioException.PlaybackFailed ->
                sendEvent(
                    BrowseEvent.ShowError(
                        message = context.getString(R.string.error_playback_failed),
                        exception = throwable,
                    )
                )
            throwable is java.io.FileNotFoundException ->
                sendEvent(
                    BrowseEvent.ShowError(
                        message = context.getString(R.string.error_file_not_found),
                        exception = throwable,
                    )
                )
            else -> {
                val message = BrowseFriendlyErrorResolver.peerUnreachableMessage(context, throwable)
                    ?: BrowseFriendlyErrorResolver.message(context, throwable)
                sendEvent(BrowseEvent.ShowError(message = message, exception = throwable))
            }
        }
    }

    // --- Archive / Extraction (delegated to BrowseArchiveManager) ---
    private val archiveManager = com.sza.fastmediasorter.ui.browse.managers.BrowseArchiveManager(
        context = context,
        archiveFilesUseCase = contentAuthoringUseCases.archiveFilesUseCase,
        extractArchiveUseCase = contentAuthoringUseCases.extractArchiveUseCase,
        createDirectoryUseCase = contentAuthoringUseCases.createDirectoryUseCase,
        scope = viewModelScope,
        ioDispatcher = ioDispatcher,
        stateFlow = state,
        updateState = { update -> updateState(update) },
        sendEvent = { event -> sendEvent(event) },
        clearSelection = { clearSelection() },
        reloadFiles = { clearList -> reloadFiles(clearList) }
    ).apply {
        clearUndoOperation = { this@BrowseViewModel.clearUndoOperation() }
    }

    // --- Delete (delegated to BrowseDeleteManager) ---
    private val deleteManager = com.sza.fastmediasorter.ui.browse.managers.BrowseDeleteManager(
        context = context,
        settingsRepository = fileMutation.settingsRepository,
        deleteByFileSizeUseCase = cleanupUseCases.deleteByFileSizeUseCase,
        browseTransferCoordinator = cleanupUseCases.browseTransferCoordinator,
        scope = viewModelScope,
        ioDispatcher = ioDispatcher,
        stateFlow = state,
        sendEvent = { event -> sendEvent(event) },
        setLoading = { isLoading -> setLoading(isLoading) },
        clearSelection = { clearSelection() },
        removeFiles = { paths -> removeFiles(paths) },
        reloadFiles = { reloadFiles() },
        loadResource = { loadResource() },
        refreshResourceCounts = { id -> cleanupUseCases.refreshResourceFileCountsUseCase(listOf(id)) },
        clearUndoOperation = { clearUndoOperation() },
        discardCopies = { copies -> contentAuthoringUseCases.fileOperationUseCase.discardCopies(copies) },
    )

    // --- Directory operations (delegated to BrowseDirectoryOpsManager) ---
    private val directoryOpsManager = com.sza.fastmediasorter.ui.browse.managers.BrowseDirectoryOpsManager(
        context = context,
        createDirectoryUseCase = contentAuthoringUseCases.createDirectoryUseCase,
        unifiedFileOperationHandler = fileMutation.unifiedFileOperationHandler,
        scope = viewModelScope,
        ioDispatcher = ioDispatcher,
        stateFlow = state,
        sendEvent = { event -> sendEvent(event) },
        // Clear RAM/DB caches and stay in the active subfolder after creating or renaming a folder.
        reloadResource = { reloadFiles() },
        clearUndoOperation = { clearUndoOperation() }
    )

    // --- Text note creation (delegated to BrowseTextNoteCreateManager) ---
    // notifyCreatedForOpen lambda is replaced by BrowseManagerInitializer via setOpenNoteCallback().
    private var openNoteCallback: ((String) -> Unit)? = null
    internal fun setOpenNoteCallback(cb: (String) -> Unit) { openNoteCallback = cb }
    private var openDrawingCallback: ((String) -> Unit)? = null
    internal fun setOpenDrawingCallback(cb: (String) -> Unit) { openDrawingCallback = cb }

    /** S0189: open a freshly created text note in the editor with edit mode pre-activated. */
    internal fun openTextNoteInEditor(path: String) {
        fileOpenManager.openTextNoteInEditor(path, resourceId)
    }

    /** S0191: open a freshly created blank drawing in PlayerActivity with draw mode pre-activated. */
    internal fun openDrawingInEditor(path: String) {
        fileOpenManager.openDrawingInEditor(path, resourceId)
    }

    private val textNoteCreateManager = com.sza.fastmediasorter.ui.browse.managers.BrowseTextNoteCreateManager(
        context = context,
        createTextNoteUseCase = contentAuthoringUseCases.createTextNoteUseCase,
        scope = viewModelScope,
        ioDispatcher = ioDispatcher,
        stateFlow = state,
        sendEvent = { event -> sendEvent(event) },
        reloadResource = { loadResource() },
        notifyCreatedForOpen = { path -> openNoteCallback?.invoke(path) },
        clearUndoOperation = { clearUndoOperation() }
    )

    private val drawingCreateManager = com.sza.fastmediasorter.ui.browse.managers.BrowseDrawingCreateManager(
        context = context,
        createDrawingUseCase = contentAuthoringUseCases.createDrawingUseCase,
        scope = viewModelScope,
        ioDispatcher = ioDispatcher,
        stateFlow = state,
        sendEvent = { event -> sendEvent(event) },
        notifyCreatedForOpen = { path -> openDrawingCallback?.invoke(path) },
        clearUndoOperation = { clearUndoOperation() }
    )

    // --- Favorites / settings-changed reload (delegated to BrowseStateSyncManager) ---
    // S0242 Phase 03 - structural-equality cache-sync fast-path removed from the
    // manager; cache→visible reconciliation is now owned by BrowseReconcilerManager.
    // This manager keeps only favorites loading + resource-settings-changed reload.
    private val stateSyncManager = com.sza.fastmediasorter.ui.browse.managers.BrowseStateSyncManager(
        useCases = com.sza.fastmediasorter.ui.browse.managers.BrowseStateSyncUseCases(
            favoritesUseCase = persistedState.favoritesUseCase,
            materializeFavoritesUseCase = persistedState.materializeFavoritesUseCase,
            getResourcesUseCase = contentDiscovery.getResourcesUseCase
        ),
        resourceId = resourceId,
        scope = viewModelScope,
        ioDispatcher = ioDispatcher,
        stateFlow = state,
        updateState = { update -> updateState(update) },
        setLoading = { isLoading -> setLoading(isLoading) },
        scheduleWarmupIfEligible = { files -> auxManager.schedulePlayerWarmupIfEligible(files) },
        reloadFiles = { clearList -> reloadFiles(clearList) }
    )

    // --- Refresh/reload flow (delegated to BrowseRefreshManager) ---
    private val refreshManager = com.sza.fastmediasorter.ui.browse.managers.BrowseRefreshManager(
        syncMediaStoreUseCase = contentDiscovery.syncMediaStoreUseCase,
        smbOperationsUseCase = remoteAccess.smbOperationsUseCase,
        cachedFileListRepository = contentDiscovery.cachedFileListRepository,
        mutationJournal = fileMutation.mutationJournal,
        resourceId = resourceId,
        scope = viewModelScope,
        ioDispatcher = ioDispatcher,
        stateFlow = state,
        updateState = { update -> updateState(update) },
        setLastEmittedMediaFilesNull = { lastEmittedMediaFiles = null },
        setIgnoringFileChanges = { ignoring -> fileObserverManager.setIgnoringFileChanges(ignoring) },
        loadResource = { forceRescan -> loadResource(forceRescan) }
    )

    // --- Sort / Filter (delegated to BrowseSortFilterManager) ---
    private val sortFilterManager = com.sza.fastmediasorter.ui.browse.managers.BrowseSortFilterManager(
        updateResourceUseCase = contentAuthoringUseCases.updateResourceUseCase,
        getResourcesUseCase = contentDiscovery.getResourcesUseCase,
        scope = viewModelScope,
        ioDispatcher = ioDispatcher,
        stateFlow = state,
        updateState = { update -> updateState(update) },
        setLoading = { isLoading -> setLoading(isLoading) },
        isLoading = { loading.value },
        loadMediaFiles = { loadMediaFiles() },
        fileListManager = fileListManager,
        resourceId = resourceId,
        paginationThreshold = PAGINATION_THRESHOLD
    )

    // --- File Open (delegated to BrowseFileOpenManager) ---
    private val fileOpenManager = com.sza.fastmediasorter.ui.browse.managers.BrowseFileOpenManager(
        context = context,
        updateResourceUseCase = contentAuthoringUseCases.updateResourceUseCase,
        mediaScannerFactory = contentDiscovery.mediaScannerFactory,
        cachedFileListRepository = contentDiscovery.cachedFileListRepository,
        scope = viewModelScope,
        ioDispatcher = ioDispatcher,
        stateFlow = state,
        updateState = { update -> updateState(update) },
        sendEvent = { event -> sendEvent(event) },
        setLoading = { isLoading -> setLoading(isLoading) },
        inlineStop = { inlineStop() },
        sortFiles = { files, mode, forceSort -> sortFiles(files, mode, forceSort) },
        resourceId = resourceId
    )

    private val watchFileOpenManager = com.sza.fastmediasorter.ui.browse.managers.BrowseWatchFileOpenManager(
        context = context,
        fileOperationUseCase = contentAuthoringUseCases.fileOperationUseCase,
        scope = viewModelScope,
        ioDispatcher = ioDispatcher,
        setLoading = { isLoading -> setLoading(isLoading) },
        sendEvent = { event -> sendEvent(event) }
    )

    // --- Resource / Media-file loading pipeline (delegated to BrowseResourceLoadManager) ---
    private val resourceLoadManager: BrowseResourceLoadManager = BrowseResourceLoadManager(
        context = context,
        updateResourceUseCase = contentAuthoringUseCases.updateResourceUseCase,
        cachedFileListRepository = contentDiscovery.cachedFileListRepository,
        verifyCloudAccountAuthUseCase = remoteAccess.verifyCloudAccountAuthUseCase,
        favoritesUseCase = persistedState.favoritesUseCase,
        audioMetadataLoader = contentDiscovery.audioMetadataLoader,
        cleanupOrphanedTempFilesUseCase = cleanupUseCases.cleanupOrphanedTempFilesUseCase,
        getResourcesUseCase = contentDiscovery.getResourcesUseCase,
        remoteSourceGate = remoteAccess.remoteSourceGate,
        resolveScanFilter = contentDiscovery.resolveScanFilterUseCase,
        mediaScannerFactory = contentDiscovery.mediaScannerFactory,
        cacheManager = cacheManager,
        loadingManager = loadingManager,
        scope = viewModelScope,
        ioDispatcher = ioDispatcher,
        exceptionHandler = exceptionHandler,
        stateFlow = state,
        updateState = { update -> updateState(update) },
        sendEvent = { event -> sendEvent(event) },
        setLoading = { isLoading -> setLoading(isLoading) },
        isLoading = { loading.value },
        getSettings = { getSettings() },
        resourceId = resourceId,
        awaitSourceAccess = sourcePinSession::awaitAccess,
        skipAvailabilityCheck = skipAvailabilityCheck,
        paginationThreshold = PAGINATION_THRESHOLD,
        setLoadFilesJobRef = { job -> loadFilesJob = job },
        setLoadResourceJobRef = { job -> loadResourceJob = job },
        setStopButtonTimerJobRef = { job -> stopButtonTimerJob = job },
        shouldStopScanRef = shouldStopScan,
        loadFavorites = { stateSyncManager.loadFavorites() },
        onFilesLoadedSaveAndEnrich = { resource, files ->
            if (state.value.isSubfolderMode) {
                val activePath = state.value.currentPath ?: resource.path
                navigationManager.seedDirectoryCache(activePath, files)
            }
            if (resource.rememberFileList) {
                try {
                    contentDiscovery.cachedFileListRepository.saveCachedFiles(resource.id, files)
                } catch (e: Exception) {
                    Timber.e(e, "BrowseViewModel: failed to save DB cache for ${resource.id}")
                }
            }
            auxManager.enrichAudioMetadataInBackground(resource)
        },
        onHandleLoadingError = { resource, e -> auxManager.handleLoadingError(resource, e) },
        schedulePlayerWarmup = { files -> auxManager.schedulePlayerWarmupIfEligible(files) },
        filterForDisplay = { files -> sortFilterManager.filterForDisplay(files) },
        updateResourceMetadata = { resource, fileCount, subfolderCount ->
            val persisted = metadataManager.updateMetadata(resource, fileCount, subfolderCount)
            // S1001: merge the freshly persisted stats into the in-memory resource. Without this,
            // every later full-entity write built from state.resource (scroll position, sort mode,
            // display mode) carries the stale load-time stats and clobbers this DB update.
            if (persisted != null) {
                updateState { st ->
                    val current = st.resource
                    if (current != null && current.id == persisted.id) {
                        st.copy(
                            resource = current.copy(
                                fileCount = persisted.fileCount,
                                subfolderCount = persisted.subfolderCount,
                                isAvailable = persisted.isAvailable,
                                lastBrowseDate = persisted.lastBrowseDate,
                                lastSyncDate = persisted.lastSyncDate
                            )
                        )
                    } else {
                        st
                    }
                }
            }
        },
        startFileObserver = { fileObserverManager.start() },
        sortFiles = { files, mode, force -> sortFilterManager.sortFiles(files, mode, force) }
    )

    // --- File-list mutations (delegated to BrowseFileListMutationManager) ---
    private val fileListMutationManager = com.sza.fastmediasorter.ui.browse.managers.BrowseFileListMutationManager(
        fileListManager = fileListManager,
        cachedFileListRepository = contentDiscovery.cachedFileListRepository,
        scope = viewModelScope,
        ioDispatcher = ioDispatcher,
        stateFlow = state,
        updateState = { update -> updateState(update) },
        resourceId = resourceId,
        invalidateDirectoryCache = {
            folderCountManager.clearCache()
            navigationManager.invalidateDirectoryCache()
        },
        onFilesRemoved = { paths -> selectionManager.onFilesRemoved(paths) },
        onFilePathChanged = { oldPath, newPath -> selectionManager.onFilePathChanged(oldPath, newPath) }
    )

    // --- Resource state persistence (delegated to BrowseResourceStateManager) ---
    private val resourceStateManager = com.sza.fastmediasorter.ui.browse.managers.BrowseResourceStateManager(
        context = context,
        favoritesUseCase = persistedState.favoritesUseCase,
        updateResourceUseCase = contentAuthoringUseCases.updateResourceUseCase,
        getResourcesUseCase = contentDiscovery.getResourcesUseCase,
        addResourceAsDestinationUseCase = contentAuthoringUseCases.addResourceAsDestinationUseCase,
        clearResumeStateUseCase = persistedState.clearResumeStateUseCase,
        windowIdProvider = windowIdProvider,
        scope = viewModelScope,
        ioDispatcher = ioDispatcher,
        exceptionHandler = exceptionHandler,
        stateFlow = state,
        updateState = { update -> updateState(update) },
        sendEvent = { event -> sendEvent(event) },
        resourceId = resourceId
    )

    // --- Shutdown / network-key helper (delegated to BrowseShutdownCoordinator) ---
    private val shutdownCoordinator = com.sza.fastmediasorter.ui.browse.managers.BrowseShutdownCoordinator(
        stateFlow = state,
        ioDispatcher = ioDispatcher,
        browseStateDataStore = persistedState.browseStateDataStore,
        hasActiveTransfer = { cleanupUseCases.browseTransferCoordinator.hasActiveTransfer() },
        cleanupTrash = { resource -> refreshManager.cleanupTrashOnBackground(resource) },
        resourceId = resourceId
    )

    // --- Manual-order ordering (delegated to BrowseManualOrderCoordinator) ---
    private val manualOrderCoordinator = com.sza.fastmediasorter.ui.browse.managers.BrowseManualOrderCoordinator(
        manualOrderPrefs = persistedState.manualOrderPrefs,
        resourceId = resourceId,
        stateFlow = state,
        updateState = { update -> updateState(update) },
        fallbackSort = { files, mode, force -> sortFilterManager.sortFiles(files, mode, force) }
    )

    // --- Lifecycle setup (delegated to BrowseLifecycleSetupManager) ---
    private val lifecycleSetupManager = com.sza.fastmediasorter.ui.browse.managers.BrowseLifecycleSetupManager(
        dependencies = com.sza.fastmediasorter.ui.browse.managers.BrowseLifecycleSetupDependencies(
            context = context,
            settingsRepository = fileMutation.settingsRepository,
            stateDependencies = com.sza.fastmediasorter.ui.browse.managers.BrowseLifecycleStateDependencies(
                browseStateDataStore = persistedState.browseStateDataStore,
                selectionManager = selectionManager,
                undoManager = undoManager,
                getResumeStateUseCase = persistedState.getResumeStateUseCase,
                clearResumeStateUseCase = persistedState.clearResumeStateUseCase,
                stateFlow = state,
                updateState = { update -> updateState(update) },
                sendEvent = { event -> sendEvent(event) },
                applyFilter = { applyFilter() }
            )
        ),
        windowIdProvider = windowIdProvider,
        scope = viewModelScope,
        ioDispatcher = ioDispatcher,
        exceptionHandler = exceptionHandler,
        resourceId = resourceId
    )

    // --- One-time notice about an unreachable Drive folder (delegated to BrowseDriveScopeNoticeManager) ---
    private val driveScopeNoticeManager = com.sza.fastmediasorter.ui.browse.managers.BrowseDriveScopeNoticeManager(
        trackNotice = remoteAccess.trackDriveScopeNoticeUseCase,
        scope = viewModelScope
    )

    /** True while this source owes the user the notice that its Google Drive folder is out of reach. */
    val isDriveScopeNoticeDue: StateFlow<Boolean> get() = driveScopeNoticeManager.isDue

    fun acknowledgeDriveScopeNotice() = driveScopeNoticeManager.acknowledge(resourceId)

    // Track last emitted list to avoid redundant UI updates (survives Activity recreation)
    var lastEmittedMediaFiles: List<MediaFile>? = null
        private set
    
    fun markListAsSubmitted(list: List<MediaFile>) {
        lastEmittedMediaFiles = list
    }

    override fun getInitialState() = BrowseState()

    // S2196: heuristic itself lives in BrowseFriendlyErrorResolver (shared with
    // BrowseLoadingAuxManager) - was a private duplicate here that had drifted.
    private fun getFriendlyBrowseErrorMessage(throwable: Throwable): String =
        BrowseFriendlyErrorResolver.message(context, throwable)

    /**
     * Map raw exception messages to concise, resource-backed user-facing strings.
     * BaseViewModel default leaks technical details (e.g. "Server unreachable (192.168.1.112:445)").
     */
    override fun handleError(throwable: Throwable) {
        setError(getFriendlyBrowseErrorMessage(throwable))
        setLoading(false)
        // The listed files went with the folder; keeping them would hide the error state and its Retry.
        if (throwable is FolderUnavailableException) {
            updateState { it.copy(mediaFiles = emptyList(), totalFileCount = 0) }
        }
    }

    init {
        navigationManager.attachSavedStateHandle(savedStateHandle)
        navigationManager.onFolderChanging = { folderCountManager.cancelAll() }
        navigationManager.onScanStarting = { clearError() }
        navigationManager.onFolderUnavailable = { resource, e -> auxManager.handleLoadingError(resource, e) }
        navigationManager.filterForDisplay = { files -> sortFilterManager.filterForDisplay(files) }
        sortFilterManager.activeDirectoryFilesProvider = {
            val st = state.value
            if (st.isSubfolderMode) {
                navigationManager.getCachedDirectoryFiles(st.currentPath ?: st.resource?.path)
            } else {
                null
            }
        }
        refreshManager.reloadCurrentSubfolder = { path ->
            folderCountManager.clearCache()
            navigationManager.invalidateDirectoryCache()
            launchSubfolderReload(path)
        }
        lifecycleSetupManager.initialize()
        loadResource()
        driveScopeNoticeManager.observe(
            combine(fileListUiState, state) { uiState, current ->
                current.resource?.takeIf { uiState === UiState.Empty }
            }
        )
        viewModelScope.launch {
            // Only a finished load is judged: an earlier batch could miss a saved file and drop it.
            selectionManager.restoreSavedSelection(
                combine(state, loading) { current, busy -> if (busy) emptyList() else current.mediaFiles }
            )
        }

        // Resume inline playback if launched from resume logic
        if (resumeInitialFilePath != null) {
            viewModelScope.launch {
                // The resume gives up after a fixed wait for the file list, which must not run while the PIN is typed.
                sourcePinSession.awaitUnlocked()
                audioManager.attemptResumeInlinePlayback(
                    initialFolderPath = resumeInitialFolderPath,
                    initialFilePath = resumeInitialFilePath,
                    isPlaying = resumeIsPlaying
                )
            }
        }
    }
    
    /** Get current settings - delegates to BrowseLifecycleSetupManager. */
    suspend fun getSettings(): com.sza.fastmediasorter.domain.model.AppSettings = lifecycleSetupManager.getSettings()

    /**
     * S3765: consumes the once-per-installation limited-reach watermark - the first limited folder
     * the user actually opens sets the flag, every later folder never asks again. The prefs I/O
     * runs on [ioDispatcher] because callers drive this from the state collector on the main
     * thread (StrictMode DiskRead, S1153).
     */
    suspend fun consumeLimitedReachNotice(): Boolean = withContext(ioDispatcher) {
        val prefs = context.getSharedPreferences(
            "${context.packageName}_preferences",
            Context.MODE_PRIVATE
        )
        val firstTime = !prefs.getBoolean(PREF_REACH_NOTICE_SHOWN, false)
        if (firstTime) prefs.edit { putBoolean(PREF_REACH_NOTICE_SHOWN, true) }
        firstTime
    }

    /** True if scheduled operations are enabled in user settings (runtime flag). */
    val scheduledOperationsEnabled: Boolean get() = lifecycleSetupManager.scheduledOperationsEnabled

    /**
     * S1329: the answer the row adapter needs - "may this resource offer a move/copy target" - rather than
     * the use case that computes it, so the host asks a question instead of holding a domain dependency.
     */
    suspend fun hasDestinationsExcluding(resourceId: Long): Boolean =
        fileMutation.getDestinationsUseCase.getDestinationsExcluding(resourceId).isNotEmpty()

    // S3779: hasDestinationsExcluding() rebuilds the full AppSettings (S0730) per call, and the
    // BrowseActivity state collector re-fires on every scan progress tick - so the answer is
    // cached per resource id and recomputed only when the id changes. [invalidateDestinationsCheck]
    // drops the cache on resume: destinations may have been edited elsewhere while paused.
    private var destinationsCheckResourceId: Long? = null
    private var destinationsCheckHasDestinations = false

    fun invalidateDestinationsCheck() {
        destinationsCheckResourceId = null
    }

    suspend fun resourceHasDestinations(resourceId: Long): Boolean {
        if (resourceId == destinationsCheckResourceId) return destinationsCheckHasDestinations
        val hasDestinations = hasDestinationsExcluding(resourceId)
        destinationsCheckResourceId = resourceId
        destinationsCheckHasDestinations = hasDestinations
        return hasDestinations
    }

    fun cancelBackgroundThumbnailLoading() = shutdownCoordinator.cancelBackgroundThumbnailLoading()

    /** Toggle inline playback - delegates to BrowseInlineAudioManager. */
    fun inlinePlayToggle(file: MediaFile) {
        // A watch file has no address the inline player could read, so it plays from its phone copy.
        if (!watchFileOpenManager.openIfOnWatch(file)) audioManager.inlinePlayToggle(file)
    }

    /** Stop inline playback - delegates to BrowseInlineAudioManager. */
    fun inlineStop() = audioManager.inlineStop()

    override fun onCleared() {
        Timber.d("BrowseViewModel.onCleared: START - resourceId=$resourceId, fileCount=${state.value.mediaFiles.size}")

        loadFilesJob?.cancel()
        loadResourceJob?.cancel()
        reloadFilesJob?.cancel()
        navigationManager.cancelDirectoryLoad()
        folderCountManager.clearCache()
        stopButtonTimerJob?.cancel()
        auxManager.cancelAll()
        shouldStopScan.set(true) // Graceful stop flag for any in-flight scanner

        fileObserverManager.stop()
        shutdownCoordinator.onShutdown(viewModelScope)
        inlineStop() // Release MediaPlayer
        navigationManager.clearDirectoryCache()
        shutdownCoordinator.launchPostShutdownCleanup()

        super.onCleared()
        Timber.d("BrowseViewModel.onCleared: COMPLETE")
    }

    private fun launchSubfolderReload(path: String) {
        viewModelScope.launch(ioDispatcher + exceptionHandler) {
            navigationManager.reloadCurrentSubfolder(path)
        }
    }

    fun removeFiles(filePaths: List<String>): Unit = fileListMutationManager.removeFiles(filePaths)
    fun addFiles(newFiles: List<MediaFile>): Unit = fileListMutationManager.addFiles(newFiles)
    
    fun updateFile(oldPath: String, newFile: MediaFile): Unit = fileListMutationManager.updateFile(oldPath, newFile)
    
    fun createFolder(name: String) = directoryOpsManager.createFolder(name)

    fun createTextNote(name: String) {
        textNoteCreateManager.createTextNote(name)
    }

    fun createDrawing(name: String, capturedAtMillis: Long) {
        drawingCreateManager.createDrawing(name, capturedAtMillis)
    }

    // The reload lists a renamed folder under its new path, so the old one would stay counted as selected
    // with no row checked.
    fun renameDirectory(path: String, newName: String) =
        directoryOpsManager.renameDirectory(path, newName, onRenamed = ::clearSelection)

    fun dismissUnreachableAlert() {
        updateState { st ->
            st.copy(unreachableState = st.unreachableState?.copy(alertDismissed = true))
        }
    }

    fun expandUnreachableAlert() {
        updateState { st ->
            st.copy(unreachableState = st.unreachableState?.copy(alertDismissed = false))
        }
    }

    fun reloadFiles(clearList: Boolean = false, syncMediaStore: Boolean = true) {
        clearError()
        folderCountManager.clearCache()
        val reloadFolderPath = if (clearList) {
            state.value.resource?.path
        } else {
            state.value.currentPath ?: state.value.resource?.path
        }
        navigationManager.prepareRestoreForFolder(reloadFolderPath)
        updateState { st ->
            st.copy(unreachableState = st.unreachableState?.copy(alertDismissed = true))
        }
        reloadFilesJob?.cancel()
        reloadFilesJob = refreshManager.launchReload(clearList, syncMediaStore)
    }

    fun scrollToFileAfterRefresh(fileName: String) {
        viewModelScope.launch {
            state.first { it.mediaFiles.any { f -> f.name == fileName } }
            sendEvent(BrowseEvent.ScrollToFile(fileName))
        }
    }

    /**
     * S0371: after a freshly recorded video is saved and the list reloaded, open it in the player.
     * Awaits the file's appearance in the reloaded list, resolves its index, and reuses the normal
     * [openFile] entry point (which emits [BrowseEvent.NavigateToPlayer]). No-op if it never arrives
     * because the reload was superseded.
     */
    fun openCapturedVideoAfterRefresh(fileName: String) {
        viewModelScope.launch {
            val files = state.first { it.mediaFiles.any { f -> f.name == fileName } }.mediaFiles
            val index = files.indexOfFirst { it.name == fileName }
            val file = files.getOrNull(index) ?: return@launch
            openFile(file, approximatePosition = index)
        }
    }

    fun refreshResourceMetadata() = resourceStateManager.refreshResourceMetadata()

    /**
     * Cancel active scan. For network resources the job is killed immediately
     * to stop SMB/SFTP/FTP I/O. For local resources the scanner is allowed
     * to finish gracefully so partial results can be displayed.
     */
    fun cancelScan(forceCancel: Boolean = false) {
        shouldStopScan.set(true)
        reloadFilesJob?.cancel()
        navigationManager.cancelDirectoryLoad()
        folderCountManager.cancelAll()
        auxManager.cancelPlayerWarmup()
        
        // For network resources (or forced cancel e.g. onStop), kill the job
        // to immediately release network connections and stop I/O.
        val isNetwork = state.value.resource?.type.let {
            it == ResourceType.SMB || it == ResourceType.SFTP || it == ResourceType.FTP
        }
        if (forceCancel || isNetwork) {
            loadFilesJob?.cancel()
            Timber.d("cancelScan: loadFilesJob cancelled (forceCancel=$forceCancel, network=$isNetwork)")
        }
    }

    fun navigateToFolder(folderPath: String, parentScrollPosition: FolderScrollPosition? = null) {
        // The owner of the set is selectionManager; the navigation manager resets only the screen copy.
        selectionManager.clearSelection()
        enterFolder(folderPath, parentScrollPosition)
    }

    /** Resume restores a saved subfolder together with its saved selection, so it must not clear. */
    private fun enterFolder(folderPath: String, parentScrollPosition: FolderScrollPosition? = null) {
        // S0120: track folder-enter events for BRW-sort endurance analysis
        MemoryEnduranceTracker.checkpoint("FOLDER_ENTER", "BRW-sort")
        navigationManager.navigateToFolder(folderPath, parentScrollPosition)
    }

    fun navigateBack(): Boolean {
        val moved = navigationManager.navigateBack()
        if (moved) selectionManager.clearSelection()
        return moved
    }
    fun getCurrentBreadcrumb(): String = navigationManager.getCurrentBreadcrumb()
    fun enableSubfolderMode() = navigationManager.enableSubfolderMode()
    fun disableSubfolderMode() = navigationManager.disableSubfolderMode()

    fun onVisibleRangeChanged(firstVisible: Int, lastVisible: Int) =
        folderCountManager.requestVisibleCounts(firstVisible, lastVisible)

    private fun loadResource(forceRescan: Boolean = false) {
        loadResourceJob?.cancel()
        navigationManager.cancelDirectoryLoad()
        folderCountManager.cancelAll()
        resourceLoadManager.loadResource(forceRescan)
    }

    private fun loadMediaFiles() {
        loadFilesJob?.cancel()
        navigationManager.cancelDirectoryLoad()
        folderCountManager.cancelAll()
        resourceLoadManager.loadMediaFiles()
    }

    // Sort / Display Mode - delegated to BrowseSortFilterManager
    fun setSortMode(sortMode: SortMode) = sortFilterManager.setSortMode(sortMode)
    fun reshuffleRandom() = sortFilterManager.reshuffleRandom()
    fun toggleDisplayMode() = sortFilterManager.toggleDisplayMode()

    /** Called from BrowseActivity's submitList callback after DiffUtil finishes for a sort. */
    fun clearSorting() {
        updateState { it.copy(isSorting = false) }
        setLoading(false)
    }

    fun selectFile(filePath: String) {
        selectionManager.toggleSelection(filePath)
    }

    /**
     * Returns the current selection set directly from [selectionManager] (synchronous read).
     * Use this immediately after [selectFile] in inline-item button callbacks to avoid the
     * async propagation lag of [state].selectedFiles (which is updated via a collect coroutine).
     */
    fun currentSelectedPaths(): Set<String> = selectionManager.selectionState.value.selectedFiles
    
    fun selectFileRange(filePath: String) {
        val mediaFiles = state.value.mediaFiles
        selectionManager.selectRange(filePath, mediaFiles)
    }

    fun clearSelection() {
        selectionManager.clearSelection()
    }

    /** Spends a Back press inside Browse: drops a live selection, else steps up. False means leave the screen. */
    fun consumeBack(): Boolean = when {
        currentSelectedPaths().isNotEmpty() -> {
            clearSelection()
            true
        }
        !canNavigateUp() -> false
        else -> {
            if (state.value.resource?.isAudioOnly() != true) inlineStop()
            navigateUp()
        }
    }

    fun selectAll() {
        val mediaFiles = state.value.mediaFiles
        selectionManager.selectAll(mediaFiles)
    }

    fun openFile(file: com.sza.fastmediasorter.domain.model.MediaFile, approximatePosition: Int = 0) {
        if (!watchFileOpenManager.openIfOnWatch(file)) fileOpenManager.openFile(file, approximatePosition)
    }

    /**
     * Delete files. When [overridePaths] is non-null, deletes those exact paths instead
     * of the global multiselect (used by the per-file overflow menu).
     */
    fun deleteSelectedFiles(overridePaths: Set<String>? = null) =
        deleteManager.deleteSelectedFiles(overridePaths)

    fun onConsentRequested(
        operationType: com.sza.fastmediasorter.domain.model.FileOperationType,
        grantOnly: Boolean,
        copies: List<String>,
    ) = deleteManager.onConsentRequested(operationType, grantOnly, copies)

    fun onDeletePermissionGranted() = deleteManager.onDeletePermissionGranted()

    fun onDeletePermissionDenied() = deleteManager.onDeletePermissionDenied()

    fun toggleFavorite(file: MediaFile) = resourceStateManager.toggleFavorite(file)

    fun saveUndoOperation(operation: UndoOperation) {
        undoManager.saveOperation(operation)
    }

    fun clearUndoOperation() {
        undoManager.clearOperation()
    }
    
    fun undoLastOperation() {
        viewModelScope.launch(ioDispatcher + exceptionHandler) {
            undoManager.undoLastOperation()
        }
    }
    
    /**
     * Clear undo operation if it has expired (older than 10 seconds).
     * Call this when activity resumes or when checking before showing undo button.
     */
    fun clearExpiredUndoOperation() {
        undoManager.clearIfExpired()
    }
    
    // Filter - delegated to BrowseSortFilterManager
    fun setFilter(filter: FileFilter?) = sortFilterManager.setFilter(filter)
    fun applyFilter() {
        // S0120: track filter-change events for BRW-sort endurance analysis
        MemoryEnduranceTracker.checkpoint("FILTER_CHANGE", "BRW-sort")
        sortFilterManager.applyFilter()
    }
    internal fun applyFilterToList(files: List<com.sza.fastmediasorter.domain.model.MediaFile>, filter: com.sza.fastmediasorter.domain.model.FileFilter): List<MediaFile> = sortFilterManager.applyFilterToList(files, filter)
    private fun sortFiles(
        files: List<MediaFile>,
        mode: SortMode,
        forceSort: Boolean = false
    ): List<MediaFile> = manualOrderCoordinator.sortFiles(files, mode, forceSort)

    /**
     * Persists drag-reordered file paths and updates the visible list immediately.
     * Called from BrowseManagerInitializer after drag ends (clearView).
     */
    fun saveManualOrder(orderedPaths: List<String>) = manualOrderCoordinator.saveManualOrder(orderedPaths)

    /**
     * Move [file] one position up in MANUAL sort order.
     * No-op if sort mode is not MANUAL, file is already first, or file is not in the list.
     */
    fun moveFileUp(file: MediaFile) {
        if (state.value.sortMode != SortMode.MANUAL) return
        val files = state.value.mediaFiles.toMutableList()
        val idx = files.indexOfFirst { it.path == file.path }
        if (idx <= 0) return
        files.add(idx - 1, files.removeAt(idx))
        saveManualOrder(files.map { it.path })
    }

    /**
     * Move [file] one position down in MANUAL sort order.
     * No-op if sort mode is not MANUAL, file is already last, or file is not in the list.
     */
    fun moveFileDown(file: MediaFile) {
        if (state.value.sortMode != SortMode.MANUAL) return
        val files = state.value.mediaFiles.toMutableList()
        val idx = files.indexOfFirst { it.path == file.path }
        if (idx < 0 || idx >= files.size - 1) return
        files.add(idx + 1, files.removeAt(idx))
        saveManualOrder(files.map { it.path })
    }

    fun saveLastViewedFile(filePath: String) = resourceStateManager.saveLastViewedFile(filePath)
    
    fun saveScrollPosition(position: Int) = resourceStateManager.saveScrollPosition(position)

    fun saveFolderScrollPosition(position: FolderScrollPosition) =
        navigationManager.saveFolderScrollPosition(position)

    fun getSavedFolderScrollPosition(folderPath: String? = null): FolderScrollPosition? =
        navigationManager.getSavedScrollPosition(folderPath)

    fun clearResumeState() = resourceStateManager.clearResumeState()

    fun createMediaFileFromFile(file: java.io.File): MediaFile = fileListMutationManager.createMediaFileFromFile(file)
    
    /**
     * S0242 Phase 03: replaces the visible media-files list with [updatedList].
     * Called by `BrowseActivity` after `BrowseReconcilerManager.reconcile(..)` returns
     * a list whose `visibleChanged == true`. Keeps adapter rebind single-shot - the
     * `observeData()` `collectOnLifecycle(viewModel.state)` handler sees one state emit
     * and submits the new list to the adapter via DiffUtil.
     */
    fun replaceMediaFiles(updatedList: List<MediaFile>) {
        updateState { it.copy(mediaFiles = updatedList, totalFileCount = updatedList.size) }
    }

    /**
     * Check if resource settings (supportedMediaTypes, scanSubdirectories) changed in database.
     * If changed, reload files to reflect new filter.
     * S0242 Phase 03: structural-equality fast-path removed - Reconciler runs first in
     * `BrowseActivity.onResumeWithViews` and handles all cache→visible diff application.
     * Called from BrowseActivity.onResume() when returning from PlayerActivity or ResourceEditorActivity.
     */
    fun checkAndReloadIfResourceChanged() = stateSyncManager.checkAndReloadIfResourceChanged()
    
    fun removeFilesFromList(paths: List<String>) = fileListMutationManager.removeFilesFromList(paths)

    suspend fun onFileMissingFromDisk(mediaFile: MediaFile) = fileListMutationManager.onFileMissingFromDisk(mediaFile)
    
    fun setIgnoringFileChanges(ignoring: Boolean) = fileObserverManager.setIgnoringFileChanges(ignoring)
    fun isIgnoringFileChanges(): Boolean = fileObserverManager.ignoringFileChanges

    // S5258: while a background transfer is active, each source delete fires the MediaStore
    // observer and would re-read the whole list once per file; the terminal event's consolidated
    // reload produces the same final state. Eager so the value is warm for the synchronous
    // observer callback that reads it (S1398: reuses the same transfer flow, raises no rate).
    val backgroundTransferActive: StateFlow<Boolean> =
        cleanupUseCases.browseTransferCoordinator.activeTransferFlow()
            .map { it.isActive }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.Eagerly, false)
    
    suspend fun isSubfolderModeEnabled(): Boolean = navigationManager.isSubfolderModeEnabled()
    fun navigateToFolder(folder: MediaFile, parentScrollPosition: FolderScrollPosition? = null) {
        // S0120: track folder-enter events for BRW-sort endurance analysis
        MemoryEnduranceTracker.checkpoint("FOLDER_ENTER", "BRW-sort")
        if (folder.isDirectory) selectionManager.clearSelection()
        navigationManager.navigateToFolder(folder, parentScrollPosition)
    }
    fun canNavigateUp(): Boolean = navigationManager.canNavigateUp()
    fun navigateUp(): Boolean {
        val moved = navigationManager.navigateUp()
        if (moved) selectionManager.clearSelection()
        return moved
    }
    fun resetToRoot() = navigationManager.resetToRoot()
    fun getCurrentFolderName(): String? = navigationManager.getCurrentFolderName()
    fun getBreadcrumbPath(): String = navigationManager.getBreadcrumbPath()
    fun getBreadcrumbParts(): Pair<String, List<String>> = navigationManager.getBreadcrumbParts()
    fun navigateToDepth(depth: Int): Boolean {
        val moved = navigationManager.navigateToDepth(depth)
        if (moved) selectionManager.clearSelection()
        return moved
    }

    // Delete - delegated to BrowseDeleteManager
    fun deleteBySize(minSizeMb: Float?, maxSizeMb: Float?) = deleteManager.deleteBySize(minSizeMb, maxSizeMb)
    fun scanBySize(minSizeMb: Float?, maxSizeMb: Float?) = deleteManager.scanBySize(minSizeMb, maxSizeMb)
    fun executeBySizeDeleteConfirmed(files: List<com.sza.fastmediasorter.domain.model.MediaFile>) = deleteManager.executeBySizeDeleteConfirmed(files)

    // Archive / Extraction - delegated to BrowseArchiveManager
    fun archiveSelectedFiles(archiveName: String, destinationPath: String) =
        archiveManager.archiveSelectedFiles(archiveName, destinationPath)

    fun cancelArchive() = archiveManager.cancelArchive()
    fun prepareExtraction(file: MediaFile) = archiveManager.prepareExtraction(file)
    fun extractArchive(file: MediaFile) = archiveManager.extractArchive(file)
    fun extractArchiveWithPassword(file: MediaFile, password: CharArray) =
        archiveManager.extractArchiveWithPassword(file, password)
    fun cancelExtraction() = archiveManager.cancelExtraction()
    fun addCurrentResourceAsDestination() = resourceStateManager.addCurrentResourceAsDestination()
    fun enableScanSubdirectoriesAndReload() =
        resourceStateManager.enableScanSubdirectoriesAndReload { reloadFiles(clearList = true) }
}
