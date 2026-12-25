package com.sza.fastmediasorter.ui.settings

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.cache.MediaFilesCacheManager
import com.sza.fastmediasorter.core.capability.RemoteSourceAvailabilityGate
import com.sza.fastmediasorter.core.capability.RemoteSourceId
import com.sza.fastmediasorter.core.util.DestinationColors
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.DeviceStorageState
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.TranslationModelPrewarmStatus
import com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.translation.TranslationModelPrewarmer
import com.sza.fastmediasorter.domain.usecase.CheckLocalFolderWritableUseCase
import com.sza.fastmediasorter.domain.usecase.CleanupHiddenResourceUseCase
import com.sza.fastmediasorter.domain.usecase.CleanupTrashFoldersUseCase
import com.sza.fastmediasorter.domain.usecase.ExportSettingsUseCase
import com.sza.fastmediasorter.domain.usecase.GetDestinationsUseCase
import com.sza.fastmediasorter.domain.usecase.GetDeviceStorageUseCase
import com.sza.fastmediasorter.domain.usecase.GetResourcesUseCase
import com.sza.fastmediasorter.domain.usecase.ImportSettingsUseCase
import com.sza.fastmediasorter.domain.usecase.ResetSmbConnectionsUseCase
import com.sza.fastmediasorter.domain.usecase.ResolveLocalFolderResourceUseCase
import com.sza.fastmediasorter.domain.usecase.SetStatisticsCollectionEnabledUseCase
import com.sza.fastmediasorter.domain.usecase.SyncNetworkResourcesUseCase
import com.sza.fastmediasorter.domain.usecase.UpdateResourceUseCase
import com.sza.fastmediasorter.domain.usecase.launcher.LauncherWallpaperImport
import com.sza.fastmediasorter.domain.usecase.launcher.StoreLauncherWallpaperUseCase
import com.sza.fastmediasorter.domain.usecase.streams.ClearStreamPlayOutcomesUseCase
import com.sza.fastmediasorter.util.VirtualPathUtils
import com.sza.fastmediasorter.widget.GameLaunchWidgetProvider
import com.sza.fastmediasorter.worker.WorkManagerScheduler
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import javax.inject.Inject

data class ManualNetworkSyncUiState(
    val inProgress: Boolean = false,
    val processedCount: Int = 0,
    val totalCount: Int = 0,
    val successCount: Int = 0,
    val completed: Boolean = false,
    val cancelled: Boolean = false,
    val errorMessage: String? = null
)

@HiltViewModel
@Suppress("TooManyFunctions") // S2997: one update method per setting group; grows with each
class SettingsViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    val settingsRepository: SettingsRepository,
    val resourceRepository: ResourceRepository,
    val credentialsRepository: NetworkCredentialsRepository,
    val getDestinationsUseCase: GetDestinationsUseCase,
    val getResourcesUseCase: GetResourcesUseCase,
    private val updateResourceUseCase: UpdateResourceUseCase,
    val exportSettingsUseCase: ExportSettingsUseCase,
    val importSettingsUseCase: ImportSettingsUseCase,
    val resetSmbConnectionsUseCase: ResetSmbConnectionsUseCase,
    private val syncNetworkResourcesUseCase: SyncNetworkResourcesUseCase,
    private val cleanupTrashFoldersUseCase: CleanupTrashFoldersUseCase,
    private val workManagerScheduler: WorkManagerScheduler,
    private val getDeviceStorageUseCase: GetDeviceStorageUseCase,
    private val prewarmTranslationModelUseCase: TranslationModelPrewarmer,
    private val setStatisticsCollectionEnabledUseCase: SetStatisticsCollectionEnabledUseCase,
    private val clearStreamPlayOutcomesUseCase: ClearStreamPlayOutcomesUseCase,
    private val remoteSourceGate: RemoteSourceAvailabilityGate,
    private val storeLauncherWallpaperUseCase: StoreLauncherWallpaperUseCase,
    private val checkLocalFolderWritableUseCase: CheckLocalFolderWritableUseCase,
    private val resolveLocalFolderResourceUseCase: ResolveLocalFolderResourceUseCase,
    private val cleanupHiddenResourceUseCase: CleanupHiddenResourceUseCase
) : ViewModel() {

    /** S0994: companion import (SFTP) availability gates the publish-folders help link in settings. */
    val isCompanionImportAvailable: Boolean
        get() = remoteSourceGate.isEnabled(RemoteSourceId.SFTP)

    private val _manualNetworkSyncState = MutableStateFlow(ManualNetworkSyncUiState())
    val manualNetworkSyncState: StateFlow<ManualNetworkSyncUiState> = _manualNetworkSyncState.asStateFlow()
    private var manualSyncJob: Job? = null

    private val _deviceStorage = MutableStateFlow<DeviceStorageState>(DeviceStorageState.Error("Loading.."))
    val deviceStorage: StateFlow<DeviceStorageState> = _deviceStorage.asStateFlow()

    val translationModelPrewarmStatus: StateFlow<TranslationModelPrewarmStatus> =
        prewarmTranslationModelUseCase.status

    private var lastTranslationPrewarmCode: String? = null

    init {
        viewModelScope.launch {
            _deviceStorage.value = getDeviceStorageUseCase()
        }
        observeTranslationPrewarmTriggers()
    }

    fun refreshDeviceStorage() {
        viewModelScope.launch {
            _deviceStorage.value = getDeviceStorageUseCase()
        }
    }

    fun retryTranslationModelPrewarm() {
        val targetCode = settings.value.translationTargetLanguage.trim()
        if (targetCode.isEmpty()) {
            return
        }
        requestTranslationModelPrewarm(targetCode, force = true)
    }

    private fun observeTranslationPrewarmTriggers() {
        viewModelScope.launch {
            var previousSettings: AppSettings? = null
            settingsRepository.getSettings().collect { current ->
                val previous = previousSettings
                previousSettings = current
                if (!current.enableTranslation) {
                    lastTranslationPrewarmCode = null
                    return@collect
                }

                val targetCode = current.translationTargetLanguage.trim()
                if (targetCode.isEmpty()) {
                    return@collect
                }

                val targetChanged = previous?.translationTargetLanguage != current.translationTargetLanguage
                val enabledNow = previous?.enableTranslation == false && current.enableTranslation
                if (previous == null || targetChanged || enabledNow) {
                    requestTranslationModelPrewarm(targetCode)
                }
            }
        }
    }

    private fun requestTranslationModelPrewarm(targetCode: String, force: Boolean = false) {
        if (!force && lastTranslationPrewarmCode == targetCode) {
            return
        }
        lastTranslationPrewarmCode = targetCode
        viewModelScope.launch {
            prewarmTranslationModelUseCase.prewarm(targetCode)
        }
    }

    // Holds the optimistic result of the last updateSettings() transform so that settings.value is
    // immediately current even before the async DataStore write completes.
    // Without this, rapid consecutive switch toggles read a stale .value and overwrite
    // each other's changes (e.g. Black Screen toggle turns off on next switch press).
    private val _settingsOverride = MutableStateFlow<AppSettings?>(null)

    // S2800: the written snapshot the persisted flow must catch up to before the
    // optimistic override is released. Set alongside _settingsOverride right before
    // the write; cleared by the settings flow's own persisted emission (event-driven)
    // or by awaitOverrideRelease's timeout fallback, whichever fires first.
    private val _pendingClearSnapshot = MutableStateFlow<AppSettings?>(null)

    private val persistedSettingsLoaded = CompletableDeferred<Unit>()

    // S3819: the base of the optimistic override. [settings] reaches the latest stored value only after its
    // stateIn collector runs, and until the first time it does it is the AppSettings() seed - an override
    // built on that would show every other row at its default until the write lands.
    @Volatile
    private var lastPersisted: AppSettings? = null
    private val persistedSettings = settingsRepository.getSettings()
        .onEach {
            lastPersisted = it
            persistedSettingsLoaded.complete(Unit)
        }

    // Carries the resolved value alongside the raw persisted snapshot so the onEach
    // below can decide whether the store has caught up to the written object.
    private data class SettingsResolution(val value: AppSettings, val persisted: AppSettings)

    // S1535: seeded with AppSettings(), so `.value` read during fragment setup can still be the
    // constructor defaults rather than anything stored. Fine for rendering (the real value arrives
    // and re-renders); never sound for a decision that compares against a stored value - use
    // [awaitPersistedSettings] there.
    // S2800: the override is released from inside this pipeline (onEach, downstream of combine)
    // once persistedSettings re-emits the written snapshot. Releasing it here - after the combine
    // has already incorporated the post-write persisted value - guarantees the override=null
    // re-emission carries the post-write snapshot, never the pre-write one. A separate coroutine
    // clearing the override can race ahead of the combine's own subscription and republish the
    // pre-write value for one tick, which is the defect this fixes.
    val settings: StateFlow<AppSettings> = combine(
        persistedSettings,
        _settingsOverride
    ) { persisted, override -> SettingsResolution(override ?: persisted, persisted) }
        .onEach { resolution ->
            val pending = _pendingClearSnapshot.value
            if (pending != null && resolution.persisted == pending) {
                _settingsOverride.value = null
                _pendingClearSnapshot.value = null
            }
        }
        .map { it.value }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = AppSettings()
        )

    /**
     * Settings as actually stored, suspending until storage has answered at least once.
     *
     * S1535: a pending optimistic override wins, exactly as in [settings]; otherwise this waits for
     * the first DataStore emission instead of returning the `AppSettings()` seed.
     */
    suspend fun awaitPersistedSettings(): AppSettings =
        _settingsOverride.value ?: persistedSettings.first()

    /**
     * S2800: waits for the event-driven release in [settings] to fire, with a bounded timeout.
     *
     * The onEach in the settings pipeline normally releases the override the instant the persisted
     * flow re-emits the written snapshot. This suspend is the fallback for the normalization edge
     * case (fields rewritten on save so the persisted emission never equals the written object):
     * bounded by [PERSISTED_SYNC_TIMEOUT_MS], after which the caller clears the override itself.
     * By then the persisted flow has re-emitted the post-write value, so the forced clear still
     * carries the post-write snapshot rather than the pre-write one.
     */
    private suspend fun awaitOverrideRelease(written: AppSettings) {
        withTimeoutOrNull(PERSISTED_SYNC_TIMEOUT_MS) {
            _settingsOverride.first { it != written }
        }
    }

    val destinations: StateFlow<List<MediaResource>> = getDestinationsUseCase()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    val resources: StateFlow<List<MediaResource>> = getResourcesUseCase()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    /**
     * The only settings write path of this screen: [transform] is applied to the repository's latest
     * persisted snapshot under its serializing mutex (S0876), so a field another component committed
     * meanwhile survives. S3819: the whole-snapshot overload this replaced wrote `settings.value` back
     * and rolled such a field back.
     *
     * [transform] runs twice - once on the value the screen shows for the optimistic override, which makes the
     * edit visible to the caller synchronously, and once on the persisted snapshot for the write - so it
     * must be a pure function of its argument.
     */
    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        val optimistic = showOptimisticEdit(transform) ?: return
        viewModelScope.launch { persistOptimisticEdit(transform, optimistic) }
    }

    /**
     * S4785: [updateSettings] for a caller that leaves the screen right after the edit. The write is
     * finished before this returns, so a `finish()` that clears [viewModelScope] cannot drop it.
     * [NonCancellable] because the caller's own scope can go with the screen, and an edit the user
     * already confirmed must still land.
     */
    suspend fun updateSettingsAwaitingWrite(transform: (AppSettings) -> AppSettings) {
        val optimistic = showOptimisticEdit(transform) ?: return
        withContext(NonCancellable) { persistOptimisticEdit(transform, optimistic) }
    }

    /** Null while storage has not answered yet - the edit is dropped - else the value now shown. */
    private fun showOptimisticEdit(transform: (AppSettings) -> AppSettings): AppSettings? {
        // Settings fragments bind their controls before the first DataStore emission, and a listener
        // fired then is not a user edit; writing it would replace a stored preference with the seed's.
        if (!persistedSettingsLoaded.isCompleted) return null

        val optimistic = transform(_settingsOverride.value ?: lastPersisted ?: settings.value)
        _settingsOverride.value = optimistic
        return optimistic
    }

    private suspend fun persistOptimisticEdit(transform: (AppSettings) -> AppSettings, optimistic: AppSettings) {
        var updated: AppSettings? = null
        try {
            var previous: AppSettings? = null
            settingsRepository.updateSettings { current ->
                previous = current
                transform(current).also {
                    updated = it
                    // A later edit already replaced the override with its own optimistic value;
                    // publishing this intermediate result would flash that edit away until its write.
                    // Null means an earlier write's release cleared ours, and nothing newer is shown.
                    val shown = _settingsOverride.value
                    if (shown == optimistic || shown == null) {
                        _settingsOverride.value = it
                        _pendingClearSnapshot.value = it // S2800
                    }
                }
            }
            val oldSettings = previous ?: return
            val newSettings = updated ?: return
            awaitOverrideRelease(newSettings)
            if (_settingsOverride.value == newSettings) {
                _settingsOverride.value = null
                _pendingClearSnapshot.value = null
            }
            applySettingsSideEffects(oldSettings, newSettings)
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            val override = _settingsOverride.value
            if (override == optimistic || override == updated) {
                _settingsOverride.value = null
                _pendingClearSnapshot.value = null
            }
            Timber.e(e, "Error updating settings")
        }
    }

    private fun applySettingsSideEffects(previous: AppSettings, settings: AppSettings) {
        if (settings.enableBackgroundSync != previous.enableBackgroundSync ||
            settings.backgroundSyncIntervalHours != previous.backgroundSyncIntervalHours
        ) {
            applyBackgroundSyncSchedule(
                enabled = settings.enableBackgroundSync,
                intervalHours = settings.backgroundSyncIntervalHours.toLong()
            )
        }
        // The scheduled-operations switch is followed by WorkManagerScheduler for every writer.
        // Cached Browse lists were scanned under the old visibility; reopening a resource inside the
        // cache window would keep showing (or keep hiding) dot entries after the toggle.
        if (settings.showHiddenFiles != previous.showHiddenFiles) {
            MediaFilesCacheManager.clearAllCaches()
        }
    }

    /**
     * S1101: switches the launcher desktop wallpaper to a mode that needs no user file. Leaving image
     * mode drops the stored copy in the same step, so an abandoned wallpaper never keeps occupying
     * private storage.
     */
    fun applyLauncherWallpaperMode(mode: String) {
        if (settings.value.launcherWallpaperMode == mode) return
        // S2076: the camera id is dropped alongside the image copy, so a mode the user left behind cannot
        // reappear pointing at a lens they no longer chose.
        updateSettings { current ->
            current.copy(
                launcher = current.launcher.copy(
                    wallpaperMode = mode,
                    wallpaperImagePath = "",
                    wallpaperCameraId = "",
                ),
            )
        }
        viewModelScope.launch { storeLauncherWallpaperUseCase.clear() }
    }

    /**
     * S2076: switches the desktop to the live camera backdrop and records which lens it opens.
     *
     * Token and lens id are one write: written separately, the desktop would briefly read camera mode
     * against the previous lens (strategic §5.2).
     */
    fun applyLauncherWallpaperCamera(cameraId: String) {
        updateSettings { current ->
            current.copy(
                launcher = current.launcher.copy(
                    wallpaperMode = AppSettings.LAUNCHER_WALLPAPER_CAMERA,
                    wallpaperImagePath = "",
                    wallpaperCameraId = cameraId,
                ),
            )
        }
        viewModelScope.launch { storeLauncherWallpaperUseCase.clear() }
    }

    /**
     * S2210: sets wallpaper mode to instant photo with selected camera lens ID.
     */
    fun applyLauncherWallpaperInstantPhoto(cameraId: String) {
        updateSettings { current ->
            current.copy(
                launcher = current.launcher.copy(
                    wallpaperMode = AppSettings.LAUNCHER_WALLPAPER_INSTANT_PHOTO,
                    wallpaperImagePath = "",
                    wallpaperCameraId = cameraId,
                ),
            )
        }
        viewModelScope.launch { storeLauncherWallpaperUseCase.clear() }
    }

    /**
     * S1101: takes the picked image into private storage and switches to image mode only if the copy
     * succeeded - a failed import leaves the previous wallpaper untouched rather than blanking it.
     */
    fun applyLauncherWallpaperImage(uri: Uri) {
        viewModelScope.launch {
            when (val stored = storeLauncherWallpaperUseCase(uri)) {
                is LauncherWallpaperImport.Stored -> updateSettings { current ->
                    current.copy(
                        launcher = current.launcher.copy(
                            wallpaperMode = AppSettings.LAUNCHER_WALLPAPER_IMAGE,
                            wallpaperImagePath = stored.absolutePath,
                        ),
                    )
                }

                LauncherWallpaperImport.Failed -> _launcherWallpaperImportFailed.send(Unit)
            }
        }
    }

    private val _launcherWallpaperImportFailed = Channel<Unit>(Channel.BUFFERED)

    /** S1101: one message per failed wallpaper import, consumed by the launcher settings dialog. */
    val launcherWallpaperImportFailed: Flow<Unit> = _launcherWallpaperImportFailed.receiveAsFlow()

    private fun applyBackgroundSyncSchedule(enabled: Boolean, intervalHours: Long) {
        if (enabled) {
            workManagerScheduler.scheduleResourcesSync(intervalHours)
            Timber.i("SettingsViewModel: Background sync enabled, interval=${intervalHours}h")
        } else {
            workManagerScheduler.cancelResourcesSync()
            Timber.i("SettingsViewModel: Background sync disabled")
        }
    }

    fun resetToDefaults() {
        viewModelScope.launch {
            try {
                settingsRepository.resetToDefaults()
                _settingsOverride.value = null
                _pendingClearSnapshot.value = null
                // Settings reset
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Error resetting settings")
            }
        }
    }

    fun updateEmbeddedGameEnabled(enabled: Boolean) {
        updateSettings { it.withPrograms { copy(embeddedGameEnabled = enabled) } }
        GameLaunchWidgetProvider.updateAll(context, enabled)
    }

    /**
     * S0473: persists the opt-in statistics flag through [SetStatisticsCollectionEnabledUseCase],
     * which also wipes detailed activity when turned off. Optimistic override keeps the switch
     * stable until the DataStore write re-emits, matching [updateSettings].
     */
    fun setStatisticsCollectionEnabled(enabled: Boolean) {
        if (!persistedSettingsLoaded.isCompleted) return
        val optimisticSettings = settings.value.copy(enableStatistics = enabled)
        _settingsOverride.value = optimisticSettings
        _pendingClearSnapshot.value = optimisticSettings // S2800
        viewModelScope.launch {
            try {
                setStatisticsCollectionEnabledUseCase(enabled)
                awaitOverrideRelease(optimisticSettings)
                if (_settingsOverride.value == optimisticSettings) {
                    _settingsOverride.value = null
                    _pendingClearSnapshot.value = null
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                if (_settingsOverride.value == optimisticSettings) {
                    _settingsOverride.value = null
                }
                _pendingClearSnapshot.value = null
                Timber.e(e, "Error updating statistics collection flag")
            }
        }
    }

    fun resetGeneralSection() {
        val defaults = AppSettings()
        updateSettings { current ->
            current.copy(
                // S2571: the interface language is not part of this snapshot - LocaleHelper owns it, and
                // the reset keeps the language the user is reading this screen in. Only the language row
                // itself changes it.
                showSmallControls = defaults.showSmallControls,
                defaultUser = defaults.defaultUser,
                defaultPassword = defaults.defaultPassword,
                networkParallelism = defaults.networkParallelism,
                cacheSizeMb = defaults.cacheSizeMb,
                isCacheSizeUserModified = defaults.isCacheSizeUserModified,
                enableBackgroundSync = defaults.enableBackgroundSync,
                backgroundSyncIntervalHours = defaults.backgroundSyncIntervalHours,
                smbEnabled = defaults.smbEnabled,
                sftpEnabled = defaults.sftpEnabled,
                ftpEnabled = defaults.ftpEnabled,
                googleDriveEnabled = defaults.googleDriveEnabled,
                oneDriveEnabled = defaults.oneDriveEnabled,
                dropboxEnabled = defaults.dropboxEnabled,
                allFiles = defaults.allFiles,
                showHiddenFiles = defaults.showHiddenFiles,
                showSubfoldersAsItems = defaults.showSubfoldersAsItems,
                defaultGridMode = defaults.defaultGridMode,
                hideGridActionButtons = defaults.hideGridActionButtons,
                fileOpsInOverflowMenu = defaults.fileOpsInOverflowMenu,
                defaultIconSize = defaults.defaultIconSize,
                enableSafeMode = defaults.enableSafeMode,
                confirmDelete = defaults.confirmDelete,
                confirmMove = defaults.confirmMove
            ).withPrograms { copy(enableFavorites = defaults.enableFavorites) }
        }
    }

    fun resetMediaSection() {
        val defaults = AppSettings()
        updateSettings { current ->
            current.copy(
                supportImages = defaults.supportImages,
                imageSizeMin = defaults.imageSizeMin,
                imageSizeMax = defaults.imageSizeMax,
                loadFullSizeImages = defaults.loadFullSizeImages,
                cropImagesToFullscreen = defaults.cropImagesToFullscreen,
                supportGifs = defaults.supportGifs,
                supportVideos = defaults.supportVideos,
                videoSizeMin = defaults.videoSizeMin,
                videoSizeMax = defaults.videoSizeMax,
                supportAudio = defaults.supportAudio,
                audioSizeMin = defaults.audioSizeMin,
                audioSizeMax = defaults.audioSizeMax,
                searchAudioCoversOnline = defaults.searchAudioCoversOnline,
                searchAudioCoversOnlyOnWifi = defaults.searchAudioCoversOnlyOnWifi,
                enablePhotosDuringAudio = defaults.enablePhotosDuringAudio,
                audioBackgroundPhotosResourceId = defaults.audioBackgroundPhotosResourceId,
                supportText = defaults.supportText,
                supportPdf = defaults.supportPdf,
                supportEpub = defaults.supportEpub,
                supportOfficeDocuments = defaults.supportOfficeDocuments,
                showPdfThumbnails = defaults.showPdfThumbnails,
                textSizeMax = defaults.textSizeMax,
                showTextLineNumbers = defaults.showTextLineNumbers,
                enableTranslation = defaults.enableTranslation,
                translationSourceLanguage = defaults.translationSourceLanguage,
                translationTargetLanguage = defaults.translationTargetLanguage,
                translationLensStyle = defaults.translationLensStyle,
                enableOcr = defaults.enableOcr,
                ocrDefaultFontSize = defaults.ocrDefaultFontSize,
                ocrDefaultFontFamily = defaults.ocrDefaultFontFamily,
                showVideoThumbnails = defaults.showVideoThumbnails,
                videoSnapshotResourceId = defaults.videoSnapshotResourceId,
                videoSnapshotFormat = defaults.videoSnapshotFormat,
                videoFrameCopyToClipboard = defaults.videoFrameCopyToClipboard,
                openVideoInFullscreen = defaults.openVideoInFullscreen,
                // S0659: Streams settings live in the Media section, so a Media reset must clear them too.
                // enableStreams was previously omitted here - fixed so the master toggle resets as well.
                enableStreams = defaults.enableStreams,
                streamsDefaultSort = defaults.streamsDefaultSort,
                streamsDefaultMediaFilter = defaults.streamsDefaultMediaFilter,
                streamsCatalogRefreshPolicy = defaults.streamsCatalogRefreshPolicy,
                // S1144: the stream track-language defaults live in the same section, so a Media reset
                // must clear them too - the omission above is exactly the bug the S0659 comment records.
                streamsDefaultAudioLanguage = defaults.streamsDefaultAudioLanguage,
                streamsDefaultSubtitleLanguage = defaults.streamsDefaultSubtitleLanguage
            )
        }
    }

    /**
     * S0659: clear every stream channel's OK/FAIL play-status bullet (channels are kept). Invoked from
     * the Streams settings group behind a confirmation dialog.
     */
    fun clearStreamPlayStatuses() {
        viewModelScope.launch {
            try {
                clearStreamPlayOutcomesUseCase()
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Failed to clear stream play statuses")
            }
        }
    }

    fun resetPlaybackSection() {
        val defaults = AppSettings()
        updateSettings { current ->
            current.copy(
                defaultSortMode = defaults.defaultSortMode,
                slideshowInterval = defaults.slideshowInterval,
                enableSlideshowBackgroundMusic = defaults.enableSlideshowBackgroundMusic,
                slideshowMusicResourceId = defaults.slideshowMusicResourceId,
                playToEndInSlideshow = defaults.playToEndInSlideshow,
                skipVideosInSlideshow = defaults.skipVideosInSlideshow,
                allowRename = defaults.allowRename,
                allowDelete = defaults.allowDelete,
                fileOpsOverflowMenuHintShown = defaults.fileOpsOverflowMenuHintShown,
                hideSystemUiInFullscreen = defaults.hideSystemUiInFullscreen,
                defaultShowCommandPanel = defaults.defaultShowCommandPanel,
                showPlayerHintOnFirstRun = defaults.showPlayerHintOnFirstRun,
                alwaysShowTouchZonesOverlay = defaults.alwaysShowTouchZonesOverlay,
                nineZoneGridEnabled = defaults.nineZoneGridEnabled
            )
        }
        // Touch zone hints live outside AppSettings; explicit repo calls are required to reset them
        viewModelScope.launch {
            try {
                settingsRepository.setPlayerFirstRun(true)
                settingsRepository.resetAllTouchZoneHints()
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Error resetting touch zone hints during playback section reset")
            }
        }
    }

    fun resetOperationsSection() {
        val defaults = AppSettings()
        updateSettings { current ->
            current.copy(
                // Safety group
                enableSafeMode = defaults.enableSafeMode,
                confirmDelete = defaults.confirmDelete,
                confirmMove = defaults.confirmMove,
                useTrash = defaults.useTrash,
                enableFileDoOperations = defaults.enableFileDoOperations,
                // Copy/Move group
                enableCopying = defaults.enableCopying,
                goToNextAfterCopy = defaults.goToNextAfterCopy,
                overwriteOnCopy = defaults.overwriteOnCopy,
                enableMoving = defaults.enableMoving,
                overwriteOnMove = defaults.overwriteOnMove,
                enableUndo = defaults.enableUndo,
                maxRecipients = defaults.maxRecipients,
                // Behaviour group (moved from Player tab)
                showDetailedErrors = defaults.showDetailedErrors,
                resumeOnNextLaunch = defaults.resumeOnNextLaunch,
                defaultRememberFileList = defaults.defaultRememberFileList,
                // OtherFeatures group (moved from Player tab)
                cameraOcrTranslationEnabled = defaults.cameraOcrTranslationEnabled,
                cameraOcrOnly = defaults.cameraOcrOnly,
                disableCameraCapture = defaults.disableCameraCapture,
                skipCameraFilenameDialog = defaults.skipCameraFilenameDialog,
                cameraCaptureOpenForEditing = defaults.cameraCaptureOpenForEditing,
                cameraCaptureCopyToClipboard = defaults.cameraCaptureCopyToClipboard,
                disableVideoCapture = defaults.disableVideoCapture,
                videoCaptureOpenInPlayer = defaults.videoCaptureOpenInPlayer,
                micRecordingEnabled = defaults.micRecordingEnabled,
                micRecordingAskFilename = defaults.micRecordingAskFilename,
                showBlackScreenButton = defaults.showBlackScreenButton,
                // SystemApps group (moved from Player tab)
                preventSleep = defaults.preventSleep,
                programFollowSystemRotation = defaults.programFollowSystemRotation,
                playerFollowSystemRotation = defaults.playerFollowSystemRotation,
                isPrimaryMediaPlayer = defaults.isPrimaryMediaPlayer,
                acceptSharedFiles = defaults.acceptSharedFiles,
                linkAutoDownloadEnabled = defaults.linkAutoDownloadEnabled,
                linkAutoDownloadOpenInPlayer = defaults.linkAutoDownloadOpenInPlayer,
                linkAutoDownloadResourceId = defaults.linkAutoDownloadResourceId,
                linkDownloadWithoutAsking = defaults.linkDownloadWithoutAsking,
                linkDownloadSuppressSuccessNotification = defaults.linkDownloadSuppressSuccessNotification,
                // ScreenGestures group (moved from Player tab)
                gestureOverlayEnabled = defaults.gestureOverlayEnabled,
                // S0847: reset the four edge bands (toggles + 12 slots). S1008: + per-zone strip visibility.
                // S1470: payload slots are deliberately left untouched here, same as before the nesting -
                // only the zone/action fields below were ever part of this reset.
                screenshotGesture = current.screenshotGesture.copy(
                    zoneLeftTopEnabled = defaults.screenshotGesture.zoneLeftTopEnabled,
                    zoneLeftBottomEnabled = defaults.screenshotGesture.zoneLeftBottomEnabled,
                    zoneRightTopEnabled = defaults.screenshotGesture.zoneRightTopEnabled,
                    zoneRightBottomEnabled = defaults.screenshotGesture.zoneRightBottomEnabled,
                    zoneLeftTopStripVisible = defaults.screenshotGesture.zoneLeftTopStripVisible,
                    zoneLeftBottomStripVisible = defaults.screenshotGesture.zoneLeftBottomStripVisible,
                    zoneRightTopStripVisible = defaults.screenshotGesture.zoneRightTopStripVisible,
                    zoneRightBottomStripVisible = defaults.screenshotGesture.zoneRightBottomStripVisible,
                    leftTopDown = defaults.screenshotGesture.leftTopDown,
                    leftTopRight = defaults.screenshotGesture.leftTopRight,
                    leftTopUp = defaults.screenshotGesture.leftTopUp,
                    leftBottomDown = defaults.screenshotGesture.leftBottomDown,
                    leftBottomRight = defaults.screenshotGesture.leftBottomRight,
                    leftBottomUp = defaults.screenshotGesture.leftBottomUp,
                    rightTopDown = defaults.screenshotGesture.rightTopDown,
                    rightTopRight = defaults.screenshotGesture.rightTopRight,
                    rightTopUp = defaults.screenshotGesture.rightTopUp,
                    rightBottomDown = defaults.screenshotGesture.rightBottomDown,
                    rightBottomRight = defaults.screenshotGesture.rightBottomRight,
                    rightBottomUp = defaults.screenshotGesture.rightBottomUp
                )
            ).withPrograms {
                copy(
                    enableCalculator = defaults.enableCalculator,
                    enableTourist = defaults.enableTourist,
                    enableNotes = defaults.enableNotes,
                    enableFeedback = defaults.enableFeedback,
                    embeddedGameEnabled = defaults.embeddedGameEnabled,
                )
            }
        }
    }

    fun resetPlayerFirstRun() {
        viewModelScope.launch {
            try {
                settingsRepository.setPlayerFirstRun(true)
                settingsRepository.resetAllTouchZoneHints()
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Error resetting player first-run flag")
            }
        }
    }

    fun clearAllTrash(context: Context) {
        viewModelScope.launch {
            android.widget.Toast.makeText(context, R.string.deleting_files, android.widget.Toast.LENGTH_SHORT).show()
            val cleanedCount = withContext(Dispatchers.IO) {
                resources.value
                    .filter { it.type == ResourceType.LOCAL }
                    .sumOf { resource ->
                        try {
                            // Manual clear must reuse the same contract + legacy migration path as the worker.
                            cleanupTrashFoldersUseCase.cleanup(resource.path, maxAgeMs = 0L)
                        } catch (e: Exception) {
                            e.rethrowIfCancellation()
                            Timber.w(e, "SettingsViewModel: Failed to clear trash for ${resource.path}")
                            0
                        }
                    }
            }
            android.widget.Toast.makeText(
                context,
                context.getString(R.string.trash_cleared, cleanedCount),
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }

    fun moveDestination(resource: MediaResource, direction: Int) {
        viewModelScope.launch {
            try {
                val allDestinations = destinations.value
                val currentIndex = allDestinations.indexOfFirst { it.id == resource.id }
                if (currentIndex == -1) return@launch

                val targetIndex = currentIndex + direction
                if (targetIndex < 0 || targetIndex >= allDestinations.size) return@launch

                val targetResource = allDestinations[targetIndex]

                // Swap destination orders
                val currentOrder = resource.destinationOrder ?: return@launch
                val targetOrder = targetResource.destinationOrder ?: return@launch

                // Wait for both updates to complete before continuing
                val result1 = updateResourceUseCase(resource.copy(destinationOrder = targetOrder))
                val result2 = updateResourceUseCase(targetResource.copy(destinationOrder = currentOrder))

                if (result1.isSuccess && result2.isSuccess) {
                    Timber.d(
                        "Destination moved: %s %d->%d, %s %d->%d",
                        resource.name,
                        currentOrder,
                        targetOrder,
                        targetResource.name,
                        targetOrder,
                        currentOrder,
                    )
                } else {
                    Timber.e(
                        "Error moving destination: result1=%s, result2=%s",
                        result1.exceptionOrNull(),
                        result2.exceptionOrNull(),
                    )
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Error moving destination")
            }
        }
    }

    fun removeDestination(resource: MediaResource) {
        viewModelScope.launch {
            try {
                updateResourceUseCase(
                    resource.copy(
                        isDestination = false,
                        destinationOrder = null
                    )
                )
                Timber.d("Destination removed successfully")
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Error removing destination")
            }
        }
    }

    suspend fun getWritableNonDestinationResources(): List<MediaResource> {
        return try {
            // Get fresh data from database, not from cached stateIn()
            val allResources = withContext(Dispatchers.IO) {
                getResourcesUseCase().first()
            }
            releaseStrayVirtualDestinations(allResources)
            allResources.filter {
                it.isWritable && !it.isDestination && getDestinationsUseCase.canBeDestination(it)
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "Error getting writable resources")
            emptyList()
        }
    }

    // The picker used to offer virtual resources; one picked that way stays flagged as a
    // destination that no list shows, so the user has no other way to take it back.
    private suspend fun releaseStrayVirtualDestinations(resources: List<MediaResource>) {
        resources
            .filter { it.isDestination && VirtualPathUtils.isVirtualPath(it.path) }
            .forEach { updateResourceUseCase(it.copy(isDestination = false, destinationOrder = null)) }
    }

    suspend fun getLastNetworkSyncTimestamp(): Long? {
        return try {
            withContext(Dispatchers.IO) {
                getResourcesUseCase().first()
                    .asSequence()
                    .filter {
                        it.type == ResourceType.LOCAL ||
                            it.type == ResourceType.SMB ||
                            it.type == ResourceType.SFTP ||
                            it.type == ResourceType.FTP
                    }
                    .mapNotNull { it.lastSyncDate }
                    .filter { it > 0L }
                    .maxOrNull()
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "Error getting last sync timestamp")
            null
        }
    }

    fun addDestination(resource: MediaResource) {
        viewModelScope.launch {
            try {
                // Double-check resource is writable before adding to destinations
                if (!resource.isWritable) {
                    Timber.w("Cannot add non-writable resource as destination: ${resource.name}")
                    return@launch
                }

                val nextOrder = getDestinationsUseCase.getNextAvailableOrder()
                if (nextOrder == -1) {
                    Timber.w("Cannot add destination: all 10 slots are full")
                    return@launch
                }

                val color = DestinationColors.getColorForDestination(nextOrder)
                updateResourceUseCase(
                    resource.copy(
                        isDestination = true,
                        destinationOrder = nextOrder,
                        destinationColor = color
                    )
                )
                Timber.d("Destination added successfully with order $nextOrder and color $color")
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Error adding destination")
            }
        }
    }

    fun startManualNetworkSync() {
        if (manualSyncJob?.isActive == true) {
            return
        }

        _manualNetworkSyncState.value = ManualNetworkSyncUiState(inProgress = true)

        manualSyncJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val result = syncNetworkResourcesUseCase.syncAll { processed, total, success ->
                    _manualNetworkSyncState.value = ManualNetworkSyncUiState(
                        inProgress = true,
                        processedCount = processed,
                        totalCount = total,
                        successCount = success
                    )
                }

                withContext(Dispatchers.Main) {
                    if (result.isSuccess) {
                        val syncedCount = result.getOrNull() ?: 0
                        _manualNetworkSyncState.value = ManualNetworkSyncUiState(
                            inProgress = false,
                            processedCount = _manualNetworkSyncState.value.processedCount,
                            totalCount = _manualNetworkSyncState.value.totalCount,
                            successCount = syncedCount,
                            completed = true
                        )
                    } else {
                        _manualNetworkSyncState.value = ManualNetworkSyncUiState(
                            inProgress = false,
                            errorMessage = context.getString(R.string.sync_failed)
                        )
                    }
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                withContext(Dispatchers.Main) {
                    _manualNetworkSyncState.value = ManualNetworkSyncUiState(
                        inProgress = false,
                        cancelled = true
                    )
                }
            } catch (e: Exception) {
                Timber.e(e, "Error in manual network sync")
                withContext(Dispatchers.Main) {
                    _manualNetworkSyncState.value = ManualNetworkSyncUiState(
                        inProgress = false,
                        errorMessage = context.getString(R.string.sync_failed)
                    )
                }
            }
        }
    }

    fun cancelManualNetworkSync() {
        manualSyncJob?.cancel()
    }

    fun clearManualNetworkSyncTerminalState() {
        if (_manualNetworkSyncState.value.inProgress) {
            return
        }
        _manualNetworkSyncState.value = ManualNetworkSyncUiState()
    }

    fun updateDestinationColor(resource: MediaResource, color: Int) {
        viewModelScope.launch {
            try {
                updateResourceUseCase(resource.copy(destinationColor = color))
                Timber.d("Destination color updated successfully")
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Error updating destination color")
            }
        }
    }

    /** S1010: write-check for an ad-hoc local folder picked as a write receiver in settings. */
    suspend fun isLocalFolderWritable(path: String): Boolean = checkLocalFolderWritableUseCase(path)

    /**
     * S1010: persist a picked local folder as a hidden resource (or reuse a matching visible one) and
     * return it, so the caller can assign it to a destination setting without it appearing in the list.
     */
    suspend fun resolveLocalFolderResource(path: String, name: String, isWritable: Boolean): MediaResource? {
        val id = resolveLocalFolderResourceUseCase(path, name, isWritable)
        return resourceRepository.getResourceById(id)
    }

    /** S1010: drop the hidden resource a destination setting no longer points at (1:1 ownership). */
    suspend fun cleanupPreviousHiddenDestination(previousResourceId: Long?) =
        cleanupHiddenResourceUseCase(previousResourceId)

    // Methods for importing test credentials/resources
    fun addCredentials(credentials: com.sza.fastmediasorter.data.local.db.NetworkCredentialsEntity) {
        viewModelScope.launch {
            try {
                credentialsRepository.insert(credentials)
                Timber.d("Added credentials: ${credentials.username}@${credentials.server}")
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Error adding credentials")
            }
        }
    }

    fun getAllCredentials() = credentialsRepository.getAllCredentials()

    fun addResourceDirectly(resource: MediaResource) {
        viewModelScope.launch {
            try {
                resourceRepository.addResource(resource)
                Timber.d("Added resource: ${resource.name}")
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Error adding resource")
            }
        }
    }

    companion object {
        // S2800: fallback deadline for the persisted flow to catch up to a write before the
        // optimistic override is released unconditionally. Only the normalization edge case
        // (fields rewritten on save so the persisted emission never equals the written object)
        // reaches this; the event-driven clear in the settings flow normally fires immediately.
        private const val PERSISTED_SYNC_TIMEOUT_MS = 500L
    }
}
