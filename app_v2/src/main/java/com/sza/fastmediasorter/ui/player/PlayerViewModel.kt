package com.sza.fastmediasorter.ui.player

import android.content.Context
import android.graphics.Bitmap
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.BuildConfig
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.cache.MediaFilesCacheManager
import com.sza.fastmediasorter.core.constants.AppConstants
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.security.SourcePinProofs
import com.sza.fastmediasorter.core.security.SourcePinSession
import com.sza.fastmediasorter.core.ui.BaseViewModel
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.local.db.StereoFormatOverrideDao
import com.sza.fastmediasorter.data.local.db.StereoFormatOverrideEntity
import com.sza.fastmediasorter.data.repository.CachedFileListRepository
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.BackgroundAudioExitBehavior
import com.sza.fastmediasorter.domain.model.CleanupPromptRequest
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.OffloadOffer
import com.sza.fastmediasorter.domain.model.PlaybackOrderMode
import com.sza.fastmediasorter.domain.model.PrefetchCacheMultiplier
import com.sza.fastmediasorter.domain.model.PrefetchPlan
import com.sza.fastmediasorter.domain.model.ResourceProfile
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.ResumeState
import com.sza.fastmediasorter.domain.model.ScreenType
import com.sza.fastmediasorter.domain.model.StereoMode
import com.sza.fastmediasorter.domain.model.StreamingCacheCleanupMode
import com.sza.fastmediasorter.domain.model.SyntheticResourceIds
import com.sza.fastmediasorter.domain.model.UndoOperation
import com.sza.fastmediasorter.domain.repository.ResumeStateRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.repository.StreamingCacheRepository
import com.sza.fastmediasorter.domain.usecase.FileOperation
import com.sza.fastmediasorter.domain.usecase.FileOperationResult
import com.sza.fastmediasorter.domain.usecase.FileOperationUseCase
import com.sza.fastmediasorter.domain.usecase.GetDestinationsUseCase
import com.sza.fastmediasorter.domain.usecase.GetMediaFilesUseCase
import com.sza.fastmediasorter.domain.usecase.GetResourcesUseCase
import com.sza.fastmediasorter.domain.usecase.IsShareTargetEnabledUseCase
import com.sza.fastmediasorter.domain.usecase.SizeFilter
import com.sza.fastmediasorter.domain.usecase.StreamOffloadUseCase
import com.sza.fastmediasorter.ui.player.helpers.PrefetchPolicyManager
import com.sza.fastmediasorter.ui.player.helpers.PrefetchProgress
import com.sza.fastmediasorter.ui.player.state.PlayerImageEditMode
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

// S0995: one quarter turn per tap; a full turn wraps the cumulative angle back to 0.
private const val ROTATION_STEP_DEGREES = 90
private const val FULL_ROTATION_DEGREES = 360

// Pre-existing large state holder - the constructor was already 25 dependencies over the threshold of
// 10 and carried by the detekt baseline. S1502 adds one more, and a baseline entry keyed on the full
// signature stops matching the moment that signature changes, so the finding resurfaces. Suppressed in
// place rather than re-baselined, mirroring StreamsViewModel: each dependency is a distinct use case,
// and collapsing them into a config object would add indirection without removing a single one.
@Suppress("LongParameterList")
@HiltViewModel
class PlayerViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    @param:ApplicationContext private val appContext: Context,
    private val getResourcesUseCase: GetResourcesUseCase,
    private val getMediaFilesUseCase: GetMediaFilesUseCase,
    val fileOperationUseCase: FileOperationUseCase,
    val getDestinationsUseCase: GetDestinationsUseCase,
    private val settingsRepository: SettingsRepository,
    private val stereoFormatOverrideDao: StereoFormatOverrideDao,
    private val resourceRepository: com.sza.fastmediasorter.domain.repository.ResourceRepository,
    private val googleDriveClient: com.sza.fastmediasorter.data.cloud.GoogleDriveRestClient,
    private val credentialsRepository: com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository,
    private val favoritesUseCase: com.sza.fastmediasorter.domain.usecase.FavoritesUseCase,
    private val classifyMediaLoadFailureUseCase: com.sza.fastmediasorter.domain.usecase.ClassifyMediaLoadFailureUseCase,
    private val smbClient: com.sza.fastmediasorter.data.network.SmbClient,
    private val cachedFileListRepository: CachedFileListRepository,
    private val clearResumeStateUseCase: com.sza.fastmediasorter.domain.usecase.ClearResumeStateUseCase,
    private val saveResumeStateUseCase: com.sza.fastmediasorter.domain.usecase.SaveResumeStateUseCase,
    private val prefetchPolicyManager: PrefetchPolicyManager,
    private val streamOffloadUseCase: StreamOffloadUseCase,
    private val streamingCacheRepository: StreamingCacheRepository,
    // S0189: lookup for newly-created staged text notes (Downloads/FastMediaSorter/notes/)
    private val textNoteStagingRegistry: com.sza.fastmediasorter.data.local.staging.LocalStagingRegistry,
    private val isShareTargetEnabled: IsShareTargetEnabledUseCase,
    // S0581: resolve/remove the saved stream behind a failing stream URL so the player can offer
    // a friendly "stream unavailable" dialog with a remove-from-list action.
    private val getStreamSourceByUrlUseCase: com.sza.fastmediasorter.domain.usecase.streams.GetStreamSourceByUrlUseCase,
    private val removeStreamSourceUseCase: com.sza.fastmediasorter.domain.usecase.streams.RemoveStreamSourceUseCase,
    // S1502: the play outcome left the catalog row for its own table, so the "about this channel"
    // window has to ask for it separately instead of reading it off the resolved entity.
    private val getStreamPlayOutcomeUseCase: com.sza.fastmediasorter.domain.usecase.streams.GetStreamPlayOutcomeUseCase,
    // S0593: record a list stream's play outcome (OK on READY, FAIL on error) for the row status bullet.
    private val recordStreamPlayOutcomeUseCase: com.sza.fastmediasorter.domain.usecase.streams.RecordStreamPlayOutcomeUseCase,
    // S0640: snapshot the saved stream catalog so top-panel prev/next move between channels.
    private val observeStreamSourcesUseCase: com.sza.fastmediasorter.domain.usecase.streams.ObserveStreamSourcesUseCase,
    // S0189/S1195: persists an edited text note; the Activity used to inject this and hand it to the
    // text-viewer save flow itself.
    private val saveTextNoteUseCase: com.sza.fastmediasorter.domain.usecase.SaveTextNoteUseCase,
    // S1509: tells a channel that is really dead apart from a device that simply lost its link, so a
    // stream failing during an outage is not answered with an offer to delete the channel.
    private val networkContextAnalyzer: com.sza.fastmediasorter.core.network.NetworkContextAnalyzer,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    // S5200: local-copy deletion must outlive the screen that asked for it.
    @param:com.sza.fastmediasorter.core.di.ApplicationScope private val appScope: kotlinx.coroutines.CoroutineScope,
) : BaseViewModel<PlayerViewModel.PlayerState, PlayerViewModel.PlayerEvent>() {

    /** S0189: persist [content] as [name] beside [localFile], renaming on conflict. */
    suspend fun saveTextNote(
        localFile: java.io.File,
        name: String,
        content: String,
    ): Result<com.sza.fastmediasorter.domain.usecase.SaveTextNoteUseCase.SaveOutcome> =
        saveTextNoteUseCase(localFile, name, content)

    data class PlayerState(
        val files: List<MediaFile> = emptyList(),
        val currentIndex: Int = 0,
        val isSlideShowActive: Boolean = false,
        val slideShowInterval: Long = AppConstants.DEFAULT_SLIDESHOW_INTERVAL_MS,
        val slideshowMusicResourceId: Long? = null,
        val enableSlideshowBackgroundMusic: Boolean = false,
        val playToEndInSlideshow: Boolean = true,
        val enablePhotosDuringAudio: Boolean = false,
        val audioBackgroundPhotosResourceId: String? = null,
        val enablePersistentAudioPlayback: Boolean = false,
        val backgroundAudioExitBehavior: BackgroundAudioExitBehavior = BackgroundAudioExitBehavior.ASK,
        val showNowPlayingPanel: Boolean = false,
        val showControls: Boolean = false,
        val isPaused: Boolean = false,
        val showCommandPanel: Boolean = true,
        val imageEditMode: PlayerImageEditMode = PlayerImageEditMode.NONE,
        val showSmallControls: Boolean = false,
        val useCompactElements: Boolean = false, // True if global compact mode is enabled
        val allowRename: Boolean = true,
        val allowDelete: Boolean = true,
        val enableCopying: Boolean = true,
        val enableMoving: Boolean = true,
        val enableTranslation: Boolean = false,
        val enableOcr: Boolean = false,
        val enableGoogleLens: Boolean = false,
        val resource: MediaResource? = null,
        val lastOperation: UndoOperation? = null,
        val undoOperationTimestamp: Long? = null,
        val isCasting: Boolean = false,
        val castDeviceName: String? = null,
        val showBlackScreenButton: Boolean = false,
        // S0162 / S0439: screen rotation control
        val playerFollowSystemRotation: Boolean = false,
        val playerRotationSensorEnabled: Boolean = true,
        val showRotationToggle: Boolean = false,  // true when the player is not following the OS && hasAccelerometer
        val playbackOrderMode: PlaybackOrderMode = PlaybackOrderMode.LOOP_LIST,
        val shuffleIndices: List<Int> = emptyList(),
        // S0995: cumulative visual frame rotation (0/90/180/270) applied to the current image/video.
        // Session-scoped: never persisted, carried across file navigation, cleared on ViewModel destroy
        // (player exit). Distinct from the screen-orientation sensor and from destructive file rotation.
        val sessionRotationAngle: Int = 0
    ) {
        // Player rotation follows the OS solely via the player-scope flag, independent of the program flag.
        val effectiveFollowSystemRotation: Boolean get() = playerFollowSystemRotation
        val currentFile: MediaFile? get() = files.getOrNull(currentIndex)
        // Circular navigation: always allow prev/next if files.size > 1
        val hasPrevious: Boolean get() = files.size > 1
        val hasNext: Boolean get() = files.size > 1
        // True only for IMAGE/GIF slideshows - drives UI hiding, 9-zone gestures, system bars.
        // VIDEO/AUDIO use isSlideShowActive for auto-advance only, not visual slideshow mode.
        val isPhotoSlideshowActive: Boolean get() =
            isSlideShowActive && (currentFile?.type == MediaType.IMAGE || currentFile?.type == MediaType.GIF)
        // S0023: convenience aliases for callers that prefer the flat names.
        // resourceId is derived from the active resource; isSlideshowEnabled mirrors
        // isSlideShowActive for symmetry with intent-extra naming used to rebuild panels.
        val resourceId: Long get() = resource?.id ?: 0L
        val isSlideshowEnabled: Boolean get() = isSlideShowActive
        // S0631: single source of truth for the live-video-stream control profile. A stream is launched
        // into the player with the synthetic resource id STREAM (-200); scoping to MediaType.VIDEO keeps
        // audio (radio) streams on their existing control set. Every visibility/share consumer branches
        // on this instead of re-deriving the stream check from the path.
        val isLiveVideoStream: Boolean
            get() = resource?.id == SyntheticResourceIds.STREAM && currentFile?.type == MediaType.VIDEO
    }

    sealed class PlayerEvent {
        data class ShowError(val message: String) : PlayerEvent()
        data class ShowMessage(val message: String) : PlayerEvent()
        data class FileModified(val filePath: String) : PlayerEvent()
        data class ShowUndoSnackbar(val operation: UndoOperation) : PlayerEvent()
        data class CloudAuthRequired(val provider: String, val message: String) : PlayerEvent()
        data class ShowMissingFileInfo(val fileName: String) : PlayerEvent()
        // Removed: LoadingProgress event (dialog not needed for single file loads)
        object FinishActivity : PlayerEvent()
        data class CastStateChanged(val isCasting: Boolean, val deviceName: String?) : PlayerEvent()
        /** Standard flavor: 3D content detected, suggest VR edition. */
        data class ShowVrInstallCta(val stereoMode: StereoMode) : PlayerEvent()
        object StopPlayback : PlayerEvent()
        // S0581: a list stream failed to play; the Activity shows a retry / remove-from-list dialog.
        // S1509: [offline] means the device had no network when it failed, so the dialog explains that
        // instead of offering to remove a channel that was never asked anything.
        data class ShowStreamUnavailable(
            val source: com.sza.fastmediasorter.data.local.db.StreamSourceEntity,
            val offline: Boolean,
        ) : PlayerEvent()
        // S0162: fired when the player-level rotation sensor toggle is changed
        data class RotationSensorToggled(val sensorEnabled: Boolean) : PlayerEvent()

        // S2151: a media file failed to load for a recognised network reason. [gone] separates the
        // terminal outcome - the server answered that the file does not exist - from a resource
        // that is merely silent, because only the first one may offer to drop the favorite.
        data class ShowMediaUnavailable(val fileName: String, val gone: Boolean) : PlayerEvent()
    }

    override fun getInitialState(): PlayerState {
        return PlayerState(currentIndex = initialIndex)
    }

    private val resourceId = savedStateHandle.get<Long>("resourceId")
        ?: savedStateHandle.get<String>("resourceId")?.toLongOrNull() ?: 0L

    /** The PIN gate of the source this screen plays. */
    val sourcePinSession = SourcePinSession(resourceId, savedStateHandle.get<String>(SourcePinProofs.EXTRA_PROOF))

    private val initialIndex = savedStateHandle.get<Int>("initialIndex")
        ?: savedStateHandle.get<String>("initialIndex")?.toIntOrNull() ?: 0
    private val skipAvailabilityCheck: Boolean = savedStateHandle.get<Boolean>("skipAvailabilityCheck") ?: false
    private val initialFilePath: String? = savedStateHandle.get<String>("initialFilePath")
    val resumeIsPlaying: Boolean? = savedStateHandle.get<Boolean>("resumeIsPlaying")
    val resumeSlideshowEnabled: Boolean = savedStateHandle.get<Boolean>("resumeSlideshowEnabled") ?: false
    private val shuffleOnStart: Boolean = savedStateHandle.get<Boolean>("shuffleOnStart") ?: false
    // S0028: per-window resume state isolation
    val windowId: String = savedStateHandle.get<String>(PlayerActivity.EXTRA_WINDOW_ID)
        ?: ResumeStateRepository.WINDOW_ID_MAIN

    // ── Stereo / 3D video state ──────────────────────────────────────────────
    // Separate flow from PlayerState because the effective stereo mode needs to react
    // immediately to auto-detection, dialog overrides, and remembered VR format settings.
    // S0326: latest global default stereo mode for unidentified content. Prefer a user-set
    // spherical projection default; otherwise fall back to the flat layout default. Updated by the
    // settings collector below; read synchronously by the coordinator's global-default slot.
    @Volatile
    private var globalDefaultStereoMode: StereoMode = StereoMode.MONO

    private val stereoCoordinator = com.sza.fastmediasorter.ui.player.helpers.PlayerStereoModeCoordinator(
        stereoFormatOverrideDao = stereoFormatOverrideDao,
        scope = viewModelScope,
        getCurrentFilePath = { state.value.currentFile?.path },
        getGlobalDefaultStereoMode = { globalDefaultStereoMode },
    )

    val stereoMode: StateFlow<StereoMode> = stereoCoordinator.stereoMode
    val detectedStereoMode: StateFlow<StereoMode> = stereoCoordinator.detectedStereoMode

    private val deleteUndoCoordinator = com.sza.fastmediasorter.ui.player.helpers.PlayerDeleteUndoCoordinator(
        context = appContext,
        fileOperationUseCase = fileOperationUseCase,
        settingsRepository = settingsRepository,
        getMediaFilesUseCase = getMediaFilesUseCase,
        scope = viewModelScope,
        stateFlow = state,
        updateState = { update -> updateState(update) },
        sendEvent = { event -> sendEvent(event) },
        parentCallbacks = object : com.sza.fastmediasorter.ui.player.helpers.PlayerDeleteUndoCoordinator.ParentCallbacks {
            override fun saveResumeState() = this@PlayerViewModel.saveResumeState()
            override fun reloadFiles() = this@PlayerViewModel.reloadFiles()
        }
    )

    fun setStereoMode(mode: StereoMode) = stereoCoordinator.setStereoMode(mode)
    fun setAutoDetectedStereoMode(mode: StereoMode, forFilePath: String = "") =
        stereoCoordinator.setAutoDetectedStereoMode(mode, forFilePath)
    fun resetStereoModeForNewFile(filePath: String? = state.value.currentFile?.path) =
        stereoCoordinator.resetStereoModeForNewFile(filePath)
    fun rememberStereoModeForCurrentFile(mode: StereoMode) = stereoCoordinator.rememberStereoModeForCurrentFile(mode)

    // ── S0107: Draw overlay current-frame bitmap ──────────────────────────────
    /** Bitmap currently displayed in the image viewer; set by ImageLoadingManager on load. Null for video/audio. */
    var currentDisplayedBitmap: Bitmap? = null
        internal set
    // ── End S0107 ─────────────────────────────────────────────────────────────

    fun showMessage(message: String) {
        sendEvent(PlayerEvent.ShowMessage(message))
    }

    /**
     * S2151: reports an already-thrown media load failure by its cause instead of one generic string.
     * Returns false when the failure is not a recognised network one, so the caller keeps the existing
     * error surface - a calm message covering a real defect leaves nothing to diagnose.
     */
    fun onMediaLoadFailed(candidates: List<Throwable>, fileName: String): Boolean {
        val outcome = classifyMediaLoadFailureUseCase(candidates)
        if (outcome == com.sza.fastmediasorter.domain.usecase.MediaLoadFailureOutcome.UNRECOGNISED) {
            return false
        }
        val gone = outcome == com.sza.fastmediasorter.domain.usecase.MediaLoadFailureOutcome.GONE
        sendEvent(PlayerEvent.ShowMediaUnavailable(fileName = fileName, gone = gone))
        return true
    }

    /**
     * S0581: a stream URL failed to play. If it is a saved list entry, surface the friendly
     * "stream unavailable" dialog (retry / remove); otherwise fall back to the generic error so the
     * existing behavior is preserved for arbitrary http(s) media that is not a stored stream.
     */
    fun onStreamPlaybackFailed(url: String) {
        viewModelScope.launch {
            val source = getStreamSourceByUrlUseCase(url)
            if (source != null) {
                // S1509: one connectivity sample feeds both the recorded outcome and the dialog, so the
                // row bullet and the buttons cannot disagree about what just failed.
                val hasNetwork = networkContextAnalyzer.hasAnyNetwork()
                // S0593/S1509: red when the channel is to blame, amber when the device had no link.
                recordStreamPlayOutcomeUseCase.recordPlayFailure(source.id, hasNetwork)
                sendEvent(PlayerEvent.ShowStreamUnavailable(source, offline = !hasNetwork))
            } else {
                sendEvent(PlayerEvent.ShowError(appContext.getString(R.string.error_playback_failed)))
            }
        }
    }

    /**
     * S1474: the stored channel behind a playing url, or null when it is not in the list.
     *
     * A read with no side effect, unlike the two callers above it - the "about this channel" window shows
     * what is stored and records nothing.
     */
    suspend fun streamSourceByUrl(url: String): com.sza.fastmediasorter.data.local.db.StreamSourceEntity? =
        getStreamSourceByUrlUseCase(url)

    /** S1502: the last recorded outcome of a stored channel, for the same window. Also side-effect free. */
    suspend fun streamPlayOutcome(id: String): String? = getStreamPlayOutcomeUseCase(id)

    /** S0581: remove a dead stream from the local list after the user confirms in the dialog. */
    fun removeStreamSource(source: com.sza.fastmediasorter.data.local.db.StreamSourceEntity) {
        viewModelScope.launch { removeStreamSourceUseCase(source) }
    }

    /** S0593: a stream reached READY in the fullscreen player - record OK (green) for the row bullet. */
    fun recordStreamPlayOk(url: String) {
        viewModelScope.launch {
            val source = getStreamSourceByUrlUseCase(url) ?: return@launch
            recordStreamPlayOutcomeUseCase.recordPlaySuccess(source.id)
        }
    }

    /**
     * Emit CTA event suggesting the user install the VR edition.
     * Called from PlayerPlaybackCallbackImpl when 3D content is detected on standard flavor.
     */
    fun showVrInstallCta(mode: StereoMode) {
        sendEvent(PlayerEvent.ShowVrInstallCta(mode))
    }

    // ── Adaptive pre-cache & stream-offload - delegated to PlayerPrefetchOffloadCoordinator.
    // See spec: PLAN/spec_adaptive-playback-strategy.md §5.5-§5.6.
    private val prefetchOffloadCoordinator = com.sza.fastmediasorter.ui.player.helpers.PlayerPrefetchOffloadCoordinator(
        scope = viewModelScope,
        appScope = appScope,
        settingsRepository = settingsRepository,
        streamOffloadUseCase = streamOffloadUseCase,
        streamingCacheRepository = streamingCacheRepository,
        offerManager = com.sza.fastmediasorter.ui.player.helpers.StreamOffloadOfferManager(
            prefetchPolicyManager,
            streamOffloadUseCase
        )
    )

    val prefetchCacheMultiplier: StateFlow<PrefetchCacheMultiplier> = prefetchOffloadCoordinator.prefetchCacheMultiplier
    val prefetchPlan: StateFlow<PrefetchPlan?> = prefetchOffloadCoordinator.prefetchPlan
    val prefetchProgress: StateFlow<PrefetchProgress> = prefetchOffloadCoordinator.prefetchProgress
    val offloadOffer: SharedFlow<OffloadOffer> = prefetchOffloadCoordinator.offloadOffer
    val offloadProgress: StateFlow<StreamOffloadUseCase.OffloadProgress?> = prefetchOffloadCoordinator.offloadProgress
    val cleanupPrompt: SharedFlow<CleanupPromptRequest> = prefetchOffloadCoordinator.cleanupPrompt

    fun updatePrefetchPlan(plan: PrefetchPlan) = prefetchOffloadCoordinator.updatePrefetchPlan(plan)
    fun emitOffloadOffer(offer: OffloadOffer) = prefetchOffloadCoordinator.emitOffloadOffer(offer)
    fun acceptOffload(offer: OffloadOffer) = prefetchOffloadCoordinator.acceptOffload(offer)
    fun declineOffload(offer: OffloadOffer) = prefetchOffloadCoordinator.declineOffload(offer)
    fun cancelOffload() = prefetchOffloadCoordinator.cancelOffload()
    fun switchToLocalFile(entry: com.sza.fastmediasorter.data.local.db.StreamingCacheEntry) =
        prefetchOffloadCoordinator.switchToLocalFile(entry)
    fun requestCleanupIfNeeded(allowPrompt: Boolean) = prefetchOffloadCoordinator.requestCleanupIfNeeded(allowPrompt)
    suspend fun pendingCleanupPrompt(): CleanupPromptRequest? = prefetchOffloadCoordinator.pendingCleanupPrompt()
    fun clearCurrentLocalCopy() = prefetchOffloadCoordinator.clearCurrentLocalCopy()
    fun hasCurrentLocalCopy(): Boolean = prefetchOffloadCoordinator.hasCurrentLocalCopy()
    fun deleteLocalCopy(entry: com.sza.fastmediasorter.data.local.db.StreamingCacheEntry) =
        prefetchOffloadCoordinator.deleteLocalCopy(entry)

    val offloadDeclined: SharedFlow<Unit> = prefetchOffloadCoordinator.offloadDeclined
    suspend fun resolveLocalPlayback(originalPath: String): String? =
        prefetchOffloadCoordinator.resolveLocalPlayback(originalPath)
    fun attachStallTracker(
        player: androidx.media3.common.Player,
        target: com.sza.fastmediasorter.ui.player.helpers.BufferingTarget?
    ) = prefetchOffloadCoordinator.attachStallTracker(player, target)
    fun detachStallTracker() = prefetchOffloadCoordinator.detachStallTracker()

    /**
     * Video opened: resolves the owning resource (Favorites point at the original one) and its
     * credentials, then lets the coordinator decide whether to offer a local copy.
     */
    fun onVideoSessionStarted(file: MediaFile) {
        viewModelScope.launch {
            val current = state.value.resource
            val resource = if (current == null || current.id == SyntheticResourceIds.FAVORITES) {
                file.resourceId?.let { id ->
                    runCatching { getResourcesUseCase.getById(id) }
                        .onFailure { it.rethrowIfCancellation() }
                        .getOrNull()
                }
            } else {
                current
            }
            prefetchOffloadCoordinator.onVideoSessionStarted(file, resource, resource?.credentialsId)
        }
    }

    /**
     * Reload media files list.
     * Call when returning from background to reflect external changes.
     */
    fun reloadFiles() {
        loadMediaFiles()
    }

    /**
     * S0107: Inserts a newly created file immediately after the current file and navigates to it.
     * Used after a draw overlay save to the same directory.
     */
    fun onFileCreatedInCurrentDirectory(newFile: MediaFile) {
        val currentFiles = state.value.files.toMutableList()
        val insertAt = (state.value.currentIndex + 1).coerceAtMost(currentFiles.size)
        currentFiles.add(insertAt, newFile)
        updateState { it.copy(files = currentFiles, currentIndex = insertAt) }
    }

    fun updateCastState(isCasting: Boolean, deviceName: String?) {
        updateState { it.copy(isCasting = isCasting, castDeviceName = deviceName) }
        sendEvent(PlayerEvent.CastStateChanged(isCasting, deviceName))
    }

    // Settings collection + media-file loading pipeline extracted in Wave 4.1
    // (spec_decompose-giant-files.md). VM keeps only thin wrappers below.
    private val mediaFilesLoader = com.sza.fastmediasorter.ui.player.helpers.PlayerMediaFilesLoader(
        context = appContext,
        scope = viewModelScope,
        resourceId = resourceId,
        awaitSourceAccess = sourcePinSession::awaitAccess,
        initialFilePath = initialFilePath,
        initialIndex = initialIndex,
        skipAvailabilityCheck = skipAvailabilityCheck,
        resumeIsPlaying = resumeIsPlaying,
        shuffleOnStart = shuffleOnStart,
        getResourcesUseCase = getResourcesUseCase,
        getMediaFilesUseCase = getMediaFilesUseCase,
        settingsRepository = settingsRepository,
        favoritesUseCase = favoritesUseCase,
        googleDriveClient = googleDriveClient,
        cachedFileListRepository = cachedFileListRepository,
        textNoteStagingRegistry = textNoteStagingRegistry,
        stateFlow = state,
        updateState = { update -> updateState(update) },
        sendEvent = { event -> sendEvent(event) },
        setLoading = { loading -> setLoading(loading) },
        stereoCoordinator = stereoCoordinator,
        isShareTargetEnabled = isShareTargetEnabled,
        getStreamSourceByUrlUseCase = getStreamSourceByUrlUseCase,
        observeStreamSourcesUseCase = observeStreamSourcesUseCase,
    )

    private fun loadSettings() = mediaFilesLoader.loadSettings()

    private fun loadMediaFiles() = mediaFilesLoader.loadMediaFiles()

    // Navigation (next/prev/jump/lookahead/adjacent) extracted in Wave 4.2.
    private val navigationCoordinator = com.sza.fastmediasorter.ui.player.helpers.PlayerNavigationCoordinator(
        scope = viewModelScope,
        resourceRepository = resourceRepository,
        stateFlow = state,
        updateState = { update -> updateState(update) },
        saveResumeState = { this.saveResumeState() },
        clearPlaybackWatchdogs = { smbClient.playbackConnectionTracker.clearAllWatchdogs() },
        sendEvent = { event -> sendEvent(event) }
    )

    // IMPORTANT: init must run AFTER mediaFilesLoader/navigationCoordinator are initialized -
    // loadSettings()/loadMediaFiles() delegate into mediaFilesLoader. Moving this block above
    // the helper property initializers causes NPE at ViewModel construction (Wave 4.1 regression).
    init {
        loadSettings()
        loadMediaFiles()
    }

    /** Lookahead file info for prefetch system. */
    data class LookaheadItem(
        val file: MediaFile,
        val index: Int,
        val priority: com.sza.fastmediasorter.ui.player.render.RenderPriority
    )

    /**
     * Returns adjacent files for prefetch with assigned priorities.
     * Order: NEXT, PREV, then forward lookahead (+2, +3).
     * Does not include current file.
     *
     * @param maxLookahead Maximum lookahead depth (default 2 means +2 and +3 indices)
     * @return List of LookaheadItem for prefetch queue
     */
    fun getLookaheadTargets(maxLookahead: Int = 2): List<LookaheadItem> =
        navigationCoordinator.getLookaheadTargets(maxLookahead)
    
    /**
     * Get credentialsId for a resource by its ID.
     * Used for Favorites where currentFile.resourceId points to the original resource.
     */
    suspend fun getCredentialsIdForResource(resourceId: Long): String? {
        return try {
            if (resourceId == -100L) null // Favorites itself has no credentials
            else getResourcesUseCase.getById(resourceId)?.credentialsId
        } catch (e: Exception) {
            e.errorUnlessCancellation("Failed to get credentialsId for resource $resourceId")
            null
        }
    }

    /**
     * Sync ViewModel's currentIndex to match the audio service's auto-advanced position.
     * Called when ExoPlayer playlist advances via MEDIA_ITEM_TRANSITION_REASON_AUTO.
     * Unlike [nextFile], this does NOT save resume state or trigger any side effects -
     * the audio service is already playing the correct track; we only update the index
     * so the UI (title, cover art, next/prev buttons) reflects the current track.
     */
    fun syncAudioServiceIndex(serviceIndex: Int) = navigationCoordinator.syncAudioServiceIndex(serviceIndex)

    /** Path-keyed variant for the audio-only service queue, whose index differs from [PlayerState.files]. */
    fun syncAudioServicePath(sourcePath: String) = navigationCoordinator.syncAudioServicePath(sourcePath)

    fun jumpToIndex(index: Int, manual: Boolean = false) = navigationCoordinator.jumpToIndex(index, manual)

    fun nextFile(skipDocuments: Boolean = false, manual: Boolean = false) = navigationCoordinator.nextFile(skipDocuments, manual)

    fun previousFile(skipDocuments: Boolean = false, manual: Boolean = false) = navigationCoordinator.previousFile(skipDocuments, manual)

    /** S1279: drop the current entry after a delete/move so navigation cannot land on it again. */
    fun dropCurrentFileFromList(sourcePath: String) = navigationCoordinator.dropCurrentFile(sourcePath)

    /** S1279: put back what [dropCurrentFileFromList] removed when the queued operation failed. */
    fun restoreDroppedFile(sourcePath: String) = navigationCoordinator.restoreDroppedFile(sourcePath)

    /** S1279: the queued operation succeeded - drop the restore record and enforce the invariant. */
    fun confirmFileRemoved(sourcePath: String) {
        navigationCoordinator.forgetDroppedFile(sourcePath)
        navigationCoordinator.removeFileByPath(sourcePath)
    }

    
    fun cancelLoading() = mediaFilesLoader.cancelLoading()

    /** Clear resume state when user explicitly exits the player. */
    fun clearResumeState() {
        viewModelScope.launch {
            Timber.d("PlayerViewModel: clearResumeState - user explicitly exited player")
            clearResumeStateUseCase(windowId)
        }
    }

    /** Save resume state for the currently playing file (PLAYER screen). */
    fun saveResumeState() {
        val currentState = state.value
        val currentFile = currentState.currentFile ?: return
        val mediaType = currentFile.type
        if (mediaType != MediaType.AUDIO && mediaType != MediaType.VIDEO) return
        val resource = currentState.resource ?: return

        viewModelScope.launch {
            try {
                val resumeState = ResumeState(
                    filePath = currentFile.path,
                    resourceId = resourceId,
                    currentFolderPath = null,
                    screenType = ScreenType.PLAYER,
                    sortMode = resource.sortMode,
                    isPlaying = !currentState.isPaused,
                    isSlideshowEnabled = currentState.isSlideShowActive,
                    mediaType = mediaType,
                    savedAt = System.currentTimeMillis()
                )
                // NonCancellable: DB write must complete even if this coroutine is cancelled
                // (e.g. fast navigation to next file) to avoid silently losing resume position.
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    saveResumeStateUseCase(windowId, resumeState)
                }
            } catch (e: Exception) {
                e.errorUnlessCancellation("PlayerViewModel: Failed to save resume state")
            }
        }
    }

    // MEDIA-VIEWER 5.2: a repeated start speeds up the running show only - the stored preference stays
    // unchanged, so the interval it held before the first speed-up is kept here until the show stops.
    private var storedSlideShowIntervalMs: Long? = null

    fun toggleSlideShow() {
        setSlideShowActive(!state.value.isSlideShowActive)
    }

    fun setSlideShowActive(isActive: Boolean) {
        val restored = if (isActive) null else storedSlideShowIntervalMs
        storedSlideShowIntervalMs = null
        updateState { current ->
            current.copy(
                isSlideShowActive = isActive,
                slideShowInterval = restored ?: current.slideShowInterval
            )
        }
    }

    fun setSlideShowInterval(interval: Long) {
        storedSlideShowIntervalMs = null
        updateState { it.copy(slideShowInterval = interval) }
        saveSlideshowSettings(interval, state.value.playToEndInSlideshow)
    }

    fun accelerateRunningSlideShow(interval: Long) {
        Timber.d("S4898: accelerate running slideshow to $interval ms, stored=$storedSlideShowIntervalMs")
        if (storedSlideShowIntervalMs == null) storedSlideShowIntervalMs = state.value.slideShowInterval
        updateState { it.copy(slideShowInterval = interval) }
    }

    fun setPlayToEndInSlideshow(playToEnd: Boolean) {
        updateState { it.copy(playToEndInSlideshow = playToEnd) }
        saveSlideshowSettings(persistedSlideShowInterval(), playToEnd)
    }

    private fun persistedSlideShowInterval(): Long = storedSlideShowIntervalMs ?: state.value.slideShowInterval

    private fun saveSlideshowSettings(intervalMs: Long, playToEnd: Boolean) {
        viewModelScope.launch {
            try {
                settingsRepository.updateSettings { settings ->
                    settings.copy(
                        slideshowInterval = (intervalMs / 1000).toInt(),
                        playToEndInSlideshow = playToEnd
                    )
                }
            } catch (e: Exception) {
                e.errorUnlessCancellation("Failed to save slideshow settings")
            }
        }
    }

    fun updateExitBehavior(behavior: BackgroundAudioExitBehavior) {
        viewModelScope.launch {
            try {
                settingsRepository.updateSettings { it.copy(backgroundAudioExitBehavior = behavior) }
            } catch (e: Exception) {
                e.errorUnlessCancellation("Failed to save background audio exit behavior")
            }
        }
    }

    private fun rebuildShuffleIndices() {
        val files = state.value.files
        if (files.isEmpty()) return
        val indices = files.indices.toMutableList().also { it.shuffle(kotlin.random.Random) }
        val current = state.value.currentIndex
        val pos = indices.indexOf(current)
        if (pos == 0 && indices.size > 1) {
            val swap = kotlin.random.Random.nextInt(1, indices.size)
            indices[0] = indices[swap].also { indices[swap] = indices[0] }
        } else if (pos > 0) {
            indices.removeAt(pos)
            indices.add(0, current)
        }
        updateState { it.copy(shuffleIndices = indices) }
    }

    fun setPlaybackOrderMode(mode: PlaybackOrderMode) {
        updateState { it.copy(playbackOrderMode = mode) }
        if (mode == PlaybackOrderMode.SHUFFLE && state.value.files.isNotEmpty()) {
            rebuildShuffleIndices()
        }
    }

    fun cyclePlaybackOrderMode(): PlaybackOrderMode {
        val next = state.value.playbackOrderMode.next()
        setPlaybackOrderMode(next)
        return next
    }

    fun toggleControls() {
        updateState { it.copy(showControls = !it.showControls) }
    }

    fun togglePause() {
        updateState { it.copy(isPaused = !it.isPaused) }
        saveResumeState()
    }

    fun setPaused(isPaused: Boolean) {
        val wasPaused = state.value.isPaused
        updateState { it.copy(isPaused = isPaused) }
        if (wasPaused != isPaused) {
            saveResumeState()
        }
    }

    fun toggleCommandPanel() {
        val newShowCommandPanel = !state.value.showCommandPanel
        updateState { it.copy(showCommandPanel = newShowCommandPanel) }

        // Save user preference for this resource
        val resource = state.value.resource
        if (resource != null) {
            // Only the latest toggle's value may land; a rapid second click supersedes the first write.
            commandPanelSaveJob?.cancel()
            commandPanelSaveJob = viewModelScope.launch {
                try {
                    // If new value matches global default, reset resource setting to null (use global)
                    val currentSettings = settingsRepository.getSettings().first()
                    val effectiveShowCommandPanel = if (newShowCommandPanel == currentSettings.defaultShowCommandPanel) {
                        null // Reset to use global default
                    } else {
                        newShowCommandPanel // Override with specific value
                    }
                    // Re-read the row: the snapshot taken at load time would revert every column
                    // written elsewhere since then.
                    val stored = resourceRepository.getResourceById(resource.id) ?: return@launch
                    resourceRepository.updateResource(stored.copy(showCommandPanel = effectiveShowCommandPanel))
                    Timber.d("PlayerViewModel.toggleCommandPanel: Saved showCommandPanel=$effectiveShowCommandPanel for resource ${resource.id} (global default=${currentSettings.defaultShowCommandPanel})")
                } catch (e: Exception) {
                    e.errorUnlessCancellation("Failed to save command panel preference")
                }
            }
        }
    }
    
    /**
     * Enter fullscreen mode (hide command panel)
     */
    fun enterFullscreenMode() {
        if (state.value.showCommandPanel) {
            toggleCommandPanel()
        }
    }
    
    /**
     * Enter command panel mode (show command panel)
     */
    fun enterCommandPanelMode() {
        if (!state.value.showCommandPanel) {
            toggleCommandPanel()
        }
    }

    fun setImageEditMode(mode: PlayerImageEditMode) {
        if (state.value.imageEditMode == mode) return
        updateState { it.copy(imageEditMode = mode) }
    }

    /**
     * Delete the current file and navigate to next/previous file.
     * @return true if file deleted successfully and navigation occurred, false if deletion failed, null if no files remain (should finish activity)
     */
    fun deleteCurrentFile(): Boolean? = deleteUndoCoordinator.deleteCurrentFile()

    /**
     * Delete the current file and finish the activity (return to browse) on success.
     * On failure the activity stays open so the error can be surfaced.
     */
    fun deleteCurrentFileAndFinish(): Boolean? = deleteUndoCoordinator.deleteCurrentFile(finishOnSuccess = true)

    fun reloadAfterRename() = deleteUndoCoordinator.reloadAfterRename()

    fun saveUndoOperation(operation: UndoOperation) = deleteUndoCoordinator.saveUndoOperation(operation)

    fun undoLastOperation() = deleteUndoCoordinator.undoLastOperation()

    fun clearExpiredUndoOperation() = deleteUndoCoordinator.clearExpiredUndoOperation()

    suspend fun getSettings() = settingsRepository.getSettings().first()

    /**
     * S0023: hot StateFlow of app settings for UI consumers that need synchronous reads.
     * Eager start so `.value` is non-default after the first emission of the underlying
     * DataStore flow.
     */
    val settings: StateFlow<AppSettings> = settingsRepository.getSettings()
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())

    // S0326: keep the coordinator's global-default slot in sync with user settings.
    private val globalDefaultStereoCollector = viewModelScope.launch {
        settings.collect { s -> globalDefaultStereoMode = resolveGlobalDefaultStereoMode(s) }
    }

    /** Prefer a user-set spherical projection default; otherwise use the flat layout default. */
    private fun resolveGlobalDefaultStereoMode(s: AppSettings): StereoMode {
        val projection = s.stereoDefaultProjection
        return if (projection != StereoMode.MONO && projection.isSpherical()) projection else s.stereoDefaultLayout
    }

    // S0162: set once from PlayerActivity.onCreate via initRotationCapability()
    private var hasAccelerometer: Boolean = false
    private var rotationSettingsJob: Job? = null
    private var commandPanelSaveJob: Job? = null

    /**
     * S0162: Called from PlayerActivity.onCreate after ScreenRotationManager.isAccelerometerPresent().
     * Launches a coroutine that maps rotation-related AppSettings → PlayerState on every settings
     * emission; the coroutine lives for the ViewModel's lifetime. The ViewModel outlives activity
     * recreation, which calls this again, so only the first call starts the collector.
     */
    fun initRotationCapability(hasAccelerometer: Boolean) {
        this.hasAccelerometer = hasAccelerometer
        if (rotationSettingsJob?.isActive == true) return
        rotationSettingsJob = viewModelScope.launch {
            settingsRepository.getSettings().collect { s ->
                updateState {
                    it.copy(
                        playerFollowSystemRotation = s.playerFollowSystemRotation,
                        playerRotationSensorEnabled = s.playerRotationSensorEnabled,
                        showRotationToggle = !s.playerFollowSystemRotation &&
                            this@PlayerViewModel.hasAccelerometer
                    )
                }
            }
        }
    }

    /**
     * S0162: Toggle the player-level rotation sensor.
     * Guard: only fires when the player is not following the OS (showRotationToggle must be visible).
     * Persists the new state and emits RotationSensorToggled so the Activity applies it immediately.
     */
    fun toggleRotationSensor() {
        val current = state.value
        if (current.effectiveFollowSystemRotation) return   // guard: button hidden when the player follows the OS
        val newEnabled = !current.playerRotationSensorEnabled
        updateState { it.copy(playerRotationSensorEnabled = newEnabled) }
        viewModelScope.launch {
            settingsRepository.updateSettings { it.copy(playerRotationSensorEnabled = newEnabled) }
            sendEvent(PlayerEvent.RotationSensorToggled(newEnabled))
        }
    }

    /**
     * S0995: advance the session frame rotation by one clockwise quarter turn (0->90->180->270->0).
     * State-only; the host reads [PlayerState.sessionRotationAngle] and applies it to the live surface
     * (video effect + image view). Not persisted; the screen sensor and file bytes are untouched.
     */
    fun rotateSession90() = rotateSessionBy(ROTATION_STEP_DEGREES)

    /** S1364: the counter-clockwise twin of [rotateSession90] (0->270->180->90->0). */
    fun rotateSessionCounter90() = rotateSessionBy(-ROTATION_STEP_DEGREES)

    // Kotlin's % keeps the dividend's sign, so a negative step would store a negative angle and the
    // host applies sessionRotationAngle absolutely. The second modulo folds it back into 0..359.
    private fun rotateSessionBy(stepDegrees: Int) {
        updateState {
            val next = (it.sessionRotationAngle + stepDegrees) % FULL_ROTATION_DEGREES
            it.copy(sessionRotationAngle = (next + FULL_ROTATION_DEGREES) % FULL_ROTATION_DEGREES)
        }
    }

    /**
     * Get adjacent files for preloading (previous + next).
     * Only returns IMAGE and GIF files for preloading.
     * Supports circular navigation.
     * 
     * @return List of MediaFile to preload (previous, next)
     */
    fun getAdjacentFiles(): List<MediaFile> = navigationCoordinator.getAdjacentFiles()

    fun getNextAudioFile(): MediaFile? = navigationCoordinator.getNextAudioFile()

    fun saveLastViewedFile(filePath: String) = navigationCoordinator.saveLastViewedFile(filePath)
    
    /**
     * Handle file moved event (from MoveToDialog).
     * Removes file from list and updates cache.
     */
    fun onFileMoved(path: String) {
        val resource = state.value.resource ?: return
        val updatedFiles = state.value.files.toMutableList()
        val index = updatedFiles.indexOfFirst { it.path == path }
        
        if (index != -1) {
            updatedFiles.removeAt(index)
            MediaFilesCacheManager.removeFile(resource.id, path)
            
            if (updatedFiles.isEmpty()) {
                sendEvent(PlayerEvent.ShowMessage(appContext.getString(R.string.player_file_moved)))
                sendEvent(PlayerEvent.FinishActivity)
            } else {
                // Check if we moved the last file
                if (index >= updatedFiles.size) {
                    // We moved the last file. Loop back to first file.
                    val newIndex = 0
                    updateState { it.copy(files = updatedFiles, currentIndex = newIndex) }
                    saveResumeState()
                    sendEvent(PlayerEvent.ShowMessage(appContext.getString(R.string.player_file_moved)))
                    Timber.d("File moved (was last), looping to first file. New list size: ${updatedFiles.size}")
                } else {
                    // Navigate to next file (which is now at the same index)
                    val newIndex = index
                    updateState { it.copy(files = updatedFiles, currentIndex = newIndex) }
                    saveResumeState()
                    sendEvent(PlayerEvent.ShowMessage(appContext.getString(R.string.player_file_moved)))
                }
            }
        }
    }
    
    /**
     * Refresh current file info (size, modification date) after edit operations.
     * This triggers cache invalidation in Glide because size changes.
     */
    fun refreshCurrentFileInfo() {
        viewModelScope.launch {
            try {
                val currentFile = state.value.currentFile ?: return@launch
                
                // For network files, increment size by 1 as workaround (actual size changed on server)
                // The main cache invalidation now happens via NetworkFileData.equals() using path+size
                val updatedSize = when {
                    currentFile.path.startsWith("smb://") || 
                    currentFile.path.startsWith("sftp://") || 
                    currentFile.path.startsWith("ftp://") ||
                    currentFile.path.startsWith("cloud://") -> {
                        // Network/cloud files: increment size to force cache invalidation
                        // Real size will be fetched on next BrowseActivity refresh
                        currentFile.size + 1
                    }
                    currentFile.path.startsWith("content://") || currentFile.path.startsWith("file://") -> {
                        currentFile.size // Keep existing for content URIs
                    }
                    else -> withContext(ioDispatcher) {
                        val file = java.io.File(currentFile.path)
                        if (file.exists()) file.length() else currentFile.size
                    }
                }
                
                val updatedFiles = state.value.files.toMutableList()
                val currentIndex = state.value.currentIndex
                if (currentIndex in updatedFiles.indices) {
                    updatedFiles[currentIndex] = currentFile.copy(size = updatedSize)
                    updateState { it.copy(files = updatedFiles) }
                    
                    Timber.d("PlayerViewModel: Refreshed file info - old size: ${currentFile.size}, new size: $updatedSize")
                }
            } catch (e: Exception) {
                e.errorUnlessCancellation("Failed to refresh file info")
            }
        }
    }
    
    /**
     * Remove moved file from the list and update state
     * @param movedFilePath Path of the file that was moved
     * @return true if there are files remaining, false if list is empty
     */
    fun removeMovedFile(movedFilePath: String): Boolean {
        return removeFileFromList(movedFilePath, "moved")
    }
    
    /**
     * Remove deleted file from the list and update state
     * @param deletedFilePath Path of the file that was deleted
     * @return true if there are files remaining, false if list is empty
     */
    fun removeDeletedFile(deletedFilePath: String): Boolean {
        return removeFileFromList(deletedFilePath, "deleted")
    }

    fun updateRenamedFilePath(oldPath: String, newPath: String): Boolean {
        val currentState = state.value
        val updatedFiles = currentState.files.toMutableList()
        val fileIndex = updatedFiles.indexOfFirst { it.path == oldPath }
        if (fileIndex == -1) {
            Timber.w("updateRenamedFilePath: file not found by path '$oldPath'")
            return false
        }
        updatedFiles[fileIndex] = updatedFiles[fileIndex].copy(
            path = newPath,
            name = java.io.File(newPath).name
        )
        updateState { it.copy(files = updatedFiles) }
        saveResumeState()
        Timber.d("File renamed in list at index=$fileIndex: '$oldPath' → '$newPath'")
        return true
    }

    /**
     * Common logic to remove a file from the list and update state.
     * Identifies the target by path, not by currentIndex, so it is safe to call
     * after optimistic navigation has already advanced currentIndex.
     * @param filePath Path of the file to remove
     * @param operation Description of operation for logging
     * @return true if there are files remaining, false if list is empty
     */
    private fun removeFileFromList(filePath: String, operation: String): Boolean {
        val currentState = state.value
        val updatedFiles = currentState.files.toMutableList()
        val removeIndex = updatedFiles.indexOfFirst { it.path == filePath }

        if (removeIndex == -1) {
            Timber.w("removeFileFromList: '$filePath' not found in list (already removed?)")
            return updatedFiles.isNotEmpty()
        }

        updatedFiles.removeAt(removeIndex)

        if (updatedFiles.isEmpty()) return false

        val currentIndex = currentState.currentIndex
        val newIndex = when {
            currentIndex > removeIndex -> (currentIndex - 1).coerceAtLeast(0)
            currentIndex >= updatedFiles.size -> 0
            else -> currentIndex
        }

        updateState { it.copy(files = updatedFiles, currentIndex = newIndex) }
        saveResumeState()
        Timber.d("File $operation removed by path at index=$removeIndex, new size=${updatedFiles.size}, currentIndex=$newIndex")
        return true
    }

    fun toggleFavorite() {
        val currentFile = state.value.currentFile ?: return
        val resource = state.value.resource ?: return

        // Optimistic UI update
        val updatedFiles = state.value.files.map {
            if (it.path == currentFile.path) it.copy(isFavorite = !it.isFavorite) else it
        }
        updateState { it.copy(files = updatedFiles) }

        viewModelScope.launch {
            try {
                // Use resourceId from file (original source) or fallback to current resource
                val targetResourceId = currentFile.resourceId ?: resource.id
                favoritesUseCase.toggleFavorite(currentFile, targetResourceId)
            } catch (e: Exception) {
                e.errorUnlessCancellation("Error toggling favorite")
                // Revert UI on error
                val revertedFiles = state.value.files.map {
                    if (it.path == currentFile.path) it.copy(isFavorite = !it.isFavorite) else it
                }
                updateState { it.copy(files = revertedFiles) }
                sendEvent(PlayerEvent.ShowError(appContext.getString(R.string.error_favorite_status_update_failed)))
            }
        }
    }

}

