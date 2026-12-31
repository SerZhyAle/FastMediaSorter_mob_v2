package com.sza.fastmediasorter.data.preset

import android.content.Context
import com.sza.fastmediasorter.core.compat.MultiWindowCapabilityDetector
import com.sza.fastmediasorter.core.constants.AppConstants
import com.sza.fastmediasorter.core.letterbox.LetterboxFillMath
import com.sza.fastmediasorter.domain.launcher.LauncherModeContract
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.BackgroundAudioExitBehavior
import com.sza.fastmediasorter.domain.model.BrowseSwipeAction
import com.sza.fastmediasorter.domain.model.BrowseSwipeDirection
import com.sza.fastmediasorter.domain.model.PowerSavingTrigger
import com.sza.fastmediasorter.domain.model.PrefetchCacheMultiplier
import com.sza.fastmediasorter.domain.model.ResourceGridCellSize
import com.sza.fastmediasorter.domain.model.ScreenshotGestureAction
import com.sza.fastmediasorter.domain.model.SortMode
import com.sza.fastmediasorter.domain.model.StereoMode
import com.sza.fastmediasorter.domain.model.StreamDefaultSort
import com.sza.fastmediasorter.domain.model.StreamMediaTypeFilter
import com.sza.fastmediasorter.domain.model.StreamTrackLanguage
import com.sza.fastmediasorter.domain.model.StreamingCacheCleanupMode
import com.sza.fastmediasorter.domain.model.StreamsCatalogRefreshPolicy
import com.sza.fastmediasorter.domain.model.UnitSystem
import com.sza.fastmediasorter.domain.model.sos.SosMode
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Coerces a single raw CSV preset cell into the correctly typed [AppSettings] field and returns a
 * copy of the settings with that one field overridden.
 *
 * Coercion is by the field's Kotlin type. Unknown field names and unparseable values are skipped
 * with a warning, leaving the current value intact. Size fields are converted from the unit shown
 * on the corresponding Settings screen into the stored byte value (see [applySizeField]).
 */
@Singleton
class DeviceProfilePresetApplier @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val launcherMode: LauncherModeContract
) {

    /**
     * Returns a copy of [settings] with [field] set from [raw], coerced by the field's type.
     * On an unknown field or an unparseable value, returns [settings] unchanged and logs a warning.
     */
    fun applyOverride(settings: AppSettings, field: String, raw: String): AppSettings {
        return when (field) {
            // ── Booleans ──────────────────────────────────────────────────
            "isResourceGridMode" -> settings.copy(isResourceGridMode = raw.toBool())
            "isResourceTableMode" -> settings.copy(isResourceTableMode = raw.toBool())
            "resourceGridCellSize" ->
                runCatching { ResourceGridCellSize.valueOf(raw.trim()) }.getOrNull()
                    ?.let { settings.copy(resourceGridCellSize = it) } ?: skip(field, raw, settings)
            "unitSystem" ->
                runCatching { UnitSystem.valueOf(raw.trim()) }.getOrNull()
                    ?.let { settings.copy(unitSystem = it) } ?: skip(field, raw, settings)
            "resourceOpsInOverflowMenu" -> settings.copy(resourceOpsInOverflowMenu = raw.toBool())
            "preventSleep" -> settings.copy(preventSleep = raw.toBool())
            "keepScreenOnPlayer" -> settings.copy(keepScreenOnPlayer = raw.toBool())
            "showSmallControls" -> settings.copy(showSmallControls = raw.toBool())
            "enableCalculator" -> settings.withPrograms { copy(enableCalculator = raw.toBool()) }
            "enableStopwatch" -> settings.withPrograms { copy(enableStopwatch = raw.toBool()) }
            "enableTourist" -> settings.withPrograms { copy(enableTourist = raw.toBool()) }
            "enableNotes" -> settings.withPrograms { copy(enableNotes = raw.toBool()) }
            "enableFeedback" -> settings.withPrograms { copy(enableFeedback = raw.toBool()) }
            "flashlightShortcutNotificationEnabled" ->
                settings.withPrograms { copy(flashlightShortcutNotificationEnabled = raw.toBool()) }
            "suppressWearMediaTakeover" -> settings.withPrograms { copy(suppressWearMediaTakeover = raw.toBool()) }
            "streamsVisualizeAsMusic" -> settings.copy(streamsVisualizeAsMusic = raw.toBool())
            "launcherShowScreenNumber" -> settings.withLauncher { copy(showScreenNumber = raw.toBool()) }
            "stopwatchMusicEnabled" -> settings.copy(stopwatchMusicEnabled = raw.toBool())
            "stopwatchVolumeKeysControl" -> settings.copy(stopwatchVolumeKeysControl = raw.toBool())
            "embeddedGameEnabled" -> settings.withPrograms { copy(embeddedGameEnabled = raw.toBool()) }
            "frontFlashlightEnabled" -> settings.withPrograms { copy(frontFlashlightEnabled = raw.toBool()) }
            "waterFlashlightEnabled" -> settings.withPrograms { copy(waterFlashlightEnabled = raw.toBool()) }
            "enableSos" -> settings.withPrograms { copy(enableSos = raw.toBool()) }
            "enableFiller" -> settings.withPrograms { copy(enableFiller = raw.toBool()) }
            "sosMode" ->
                runCatching { SosMode.valueOf(raw.trim()) }.getOrNull()
                    ?.let { settings.withPrograms { copy(sosMode = it) } } ?: skip(field, raw, settings)
            "mirrorEnabled" -> settings.withPrograms { copy(mirrorEnabled = raw.toBool()) }
            "enableNetworkMonitor" -> settings.withPrograms { copy(enableNetworkMonitor = raw.toBool()) }
            "enableSystemInfo" -> settings.withPrograms { copy(enableSystemInfo = raw.toBool()) }
            "enableWearCompanion" -> settings.withPrograms { copy(enableWearCompanion = raw.toBool()) }
            "disableAnimations" -> settings.copy(disableAnimations = raw.toBool())
            "launcherTrayShowSpeed" -> settings.withLauncher { copy(trayShowSpeed = raw.toBool()) }
            "isCacheSizeUserModified" -> settings.copy(isCacheSizeUserModified = raw.toBool())
            "enableBackgroundSync" -> settings.copy(enableBackgroundSync = raw.toBool())
            "enableStreams" -> settings.copy(enableStreams = raw.toBool())
            "enableBroadcasting" -> settings.copy(enableBroadcasting = raw.toBool())
            "streamsSmartBuffering" -> {
                settings.copy(streamsSmartBuffering = raw.toBool())
            }
            "allFiles" -> settings.copy(allFiles = raw.toBool())
            "showHiddenFiles" -> settings.copy(showHiddenFiles = raw.toBool())
            "showSubfoldersAsItems" -> settings.copy(showSubfoldersAsItems = raw.toBool())
            "supportImages" -> settings.copy(supportImages = raw.toBool())
            "loadFullSizeImages" -> settings.copy(loadFullSizeImages = raw.toBool())
            "cropImagesToFullscreen" -> settings.copy(cropImagesToFullscreen = raw.toBool())
            "supportGifs" -> settings.copy(supportGifs = raw.toBool())
            "supportVideos" -> settings.copy(supportVideos = raw.toBool())
            "supportAudio" -> settings.copy(supportAudio = raw.toBool())
            "searchAudioCoversOnline" -> settings.copy(searchAudioCoversOnline = raw.toBool())
            "searchAudioCoversOnlyOnWifi" -> settings.copy(searchAudioCoversOnlyOnWifi = raw.toBool())
            "saveAudioMetadataLocally" -> settings.copy(saveAudioMetadataLocally = raw.toBool())
            "enablePhotosDuringAudio" -> settings.copy(enablePhotosDuringAudio = raw.toBool())
            "enablePersistentAudioPlayback" -> settings.copy(enablePersistentAudioPlayback = raw.toBool())
            "showNowPlayingPanel" -> settings.copy(showNowPlayingPanel = raw.toBool())
            "supportText" -> settings.copy(supportText = raw.toBool())
            "supportPdf" -> settings.copy(supportPdf = raw.toBool())
            "supportEpub" -> settings.copy(supportEpub = raw.toBool())
            "supportOfficeDocuments" -> settings.copy(supportOfficeDocuments = raw.toBool())
            "showPdfThumbnails" -> settings.copy(showPdfThumbnails = raw.toBool())
            "showTextLineNumbers" -> settings.copy(showTextLineNumbers = raw.toBool())
            "markdownRendered" -> settings.copy(markdownRendered = raw.toBool())
            "syntaxHighlighting" -> settings.copy(syntaxHighlighting = raw.toBool())
            "pdfScrollMode" -> settings.copy(pdfScrollMode = raw.toBool())
            "enableTranslation" -> settings.copy(enableTranslation = raw.toBool())
            "translationLensStyle" -> settings.copy(translationLensStyle = raw.toBool())
            "enableOcr" -> settings.copy(enableOcr = raw.toBool())
            "cameraOcrTranslationEnabled" -> settings.copy(cameraOcrTranslationEnabled = raw.toBool())
            "cameraOcrOnly" -> settings.copy(cameraOcrOnly = raw.toBool())
            "enableSlideshowBackgroundMusic" -> settings.copy(enableSlideshowBackgroundMusic = raw.toBool())
            "playToEndInSlideshow" -> settings.copy(playToEndInSlideshow = raw.toBool())
            "skipVideosInSlideshow" -> settings.copy(skipVideosInSlideshow = raw.toBool())
            "allowRename" -> settings.copy(allowRename = raw.toBool())
            "allowDelete" -> settings.copy(allowDelete = raw.toBool())
            "useTrash" -> settings.copy(useTrash = raw.toBool())
            "confirmDelete" -> settings.copy(confirmDelete = raw.toBool())
            "confirmMove" -> settings.copy(confirmMove = raw.toBool())
            "defaultGridMode" -> settings.copy(defaultGridMode = raw.toBool())
            "hideGridActionButtons" -> settings.copy(hideGridActionButtons = raw.toBool())
            "fileOpsInOverflowMenu" -> settings.copy(fileOpsInOverflowMenu = raw.toBool())
            "fileOpsOverflowMenuHintShown" -> settings.copy(fileOpsOverflowMenuHintShown = raw.toBool())
            "hideSystemUiInFullscreen" -> settings.copy(hideSystemUiInFullscreen = raw.toBool())
            "defaultShowCommandPanel" -> settings.copy(defaultShowCommandPanel = raw.toBool())
            "showDetailedErrors" -> settings.copy(showDetailedErrors = raw.toBool())
            "showPlayerHintOnFirstRun" -> settings.copy(showPlayerHintOnFirstRun = raw.toBool())
            "alwaysShowTouchZonesOverlay" -> settings.copy(alwaysShowTouchZonesOverlay = raw.toBool())
            "nineZoneGridEnabled" -> settings.copy(nineZoneGridEnabled = raw.toBool())
            "showVideoThumbnails" -> settings.copy(showVideoThumbnails = raw.toBool())
            "openVideoInFullscreen" -> settings.copy(openVideoInFullscreen = raw.toBool())
            "enablePlayerWarmup" -> settings.copy(enablePlayerWarmup = raw.toBool())
            "rendererMigrationEnabled" -> settings.copy(rendererMigrationEnabled = raw.toBool())
            "enableSafeMode" -> settings.copy(enableSafeMode = raw.toBool())
            "enableScheduledOperations" -> settings.copy(enableScheduledOperations = raw.toBool())
            "enableCopying" -> settings.copy(enableCopying = raw.toBool())
            "goToNextAfterCopy" -> settings.copy(goToNextAfterCopy = raw.toBool())
            "overwriteOnCopy" -> settings.copy(overwriteOnCopy = raw.toBool())
            "enableMoving" -> settings.copy(enableMoving = raw.toBool())
            "overwriteOnMove" -> settings.copy(overwriteOnMove = raw.toBool())
            "enableUndo" -> settings.copy(enableUndo = raw.toBool())
            "enableFavorites" -> settings.withPrograms { copy(enableFavorites = raw.toBool()) }
            "disableCameraCapture" -> settings.copy(disableCameraCapture = raw.toBool())
            "skipCameraFilenameDialog" -> settings.copy(skipCameraFilenameDialog = raw.toBool())
            "cameraCaptureOpenForEditing" -> settings.copy(cameraCaptureOpenForEditing = raw.toBool())
            "cameraCaptureCopyToClipboard" -> settings.copy(cameraCaptureCopyToClipboard = raw.toBool())
            "videoFrameCopyToClipboard" -> settings.copy(videoFrameCopyToClipboard = raw.toBool())
            "disableVideoCapture" -> settings.copy(disableVideoCapture = raw.toBool())
            "videoCaptureOpenInPlayer" -> settings.copy(videoCaptureOpenInPlayer = raw.toBool())
            "micRecordingEnabled" -> settings.copy(micRecordingEnabled = raw.toBool())
            "micRecordingAskFilename" -> settings.copy(micRecordingAskFilename = raw.toBool())
            "copyPanelCollapsed" -> settings.copy(copyPanelCollapsed = raw.toBool())
            "movePanelCollapsed" -> settings.copy(movePanelCollapsed = raw.toBool())
            "enablePictureInPicture" -> settings.copy(enablePictureInPicture = raw.toBool())
            "defaultRememberFileList" -> settings.copy(defaultRememberFileList = raw.toBool())
            "dynamicBackgroundExtension" -> settings.copy(dynamicBackgroundExtension = raw.toBool())
            "letterboxHaloEnabled" ->
                settings.copy(letterboxHalo = settings.letterboxHalo.copy(enabled = raw.toBool()))
            "letterboxHaloGrowth" ->
                settings.copy(letterboxHalo = settings.letterboxHalo.copy(growth = raw.toBool()))
            "letterboxHaloSpeed" -> settings.copy(
                letterboxHalo = settings.letterboxHalo.copy(speed = LetterboxFillMath.normalizeSpeed(raw)),
            )
            "isPrimaryMediaPlayer" -> settings.copy(isPrimaryMediaPlayer = raw.toBool())
            "acceptSharedFiles" -> settings.copy(acceptSharedFiles = raw.toBool())
            "enableThumbnailPreload" -> settings.copy(enableThumbnailPreload = raw.toBool())
            "thumbnailPreloadWifiOnly" -> settings.copy(thumbnailPreloadWifiOnly = raw.toBool())
            "useCompactElements" -> settings.copy(useCompactElements = raw.toBool())
            "linkAutoDownloadEnabled" -> settings.copy(linkAutoDownloadEnabled = raw.toBool())
            "linkAutoDownloadOpenInPlayer" -> settings.copy(linkAutoDownloadOpenInPlayer = raw.toBool())
            "linkDownloadAudioOnly" -> settings.copy(linkDownloadAudioOnly = raw.toBool())
            "linkDownloadLoginWallHeuristicEnabled" -> settings.copy(
                linkDownloadLoginWallHeuristicEnabled = raw.toBool()
            )
            "vrAutoImmersive" -> settings.copy(vrAutoImmersive = raw.toBool())
            "vrPlayerEntryPromptDismissed" -> settings.copy(vrPlayerEntryPromptDismissed = raw.toBool())
            "disable3dVr" -> settings.copy(disable3dVr = raw.toBool())
            "panelStereoSingleEye" -> settings.copy(panelStereoSingleEye = raw.toBool())
            "vrShowFps" -> settings.copy(vrShowFps = raw.toBool())
            "playerShowFps" -> settings.copy(playerShowFps = raw.toBool())
            "stereoAutoDetectEnabled" -> settings.copy(stereoAutoDetectEnabled = raw.toBool())
            "stereoTrustFilename" -> settings.copy(stereoTrustFilename = raw.toBool())
            "stereoTrustMetadata" -> settings.copy(stereoTrustMetadata = raw.toBool())
            "stereoTrustAspectRatio" -> settings.copy(stereoTrustAspectRatio = raw.toBool())
            "stereoAmbiguityBestGuess" -> settings.copy(stereoAmbiguityBestGuess = raw.toBool())
            "resumeOnNextLaunch" -> settings.copy(resumeOnNextLaunch = raw.toBool())
            "showBlackScreenButton" -> settings.copy(showBlackScreenButton = raw.toBool())
            "dimClockOverlayEnabled" -> settings.copy(dimClockOverlayEnabled = raw.toBool())
            "programFollowSystemRotation" -> settings.copy(programFollowSystemRotation = raw.toBool())
            "playerFollowSystemRotation" -> settings.copy(playerFollowSystemRotation = raw.toBool())
            "playerRotationSensorEnabled" -> settings.copy(playerRotationSensorEnabled = raw.toBool())
            "smbEnabled" -> settings.copy(smbEnabled = raw.toBool())
            "sftpEnabled" -> settings.copy(sftpEnabled = raw.toBool())
            "ftpEnabled" -> settings.copy(ftpEnabled = raw.toBool())
            "googleDriveEnabled" -> settings.copy(googleDriveEnabled = raw.toBool())
            "oneDriveEnabled" -> settings.copy(oneDriveEnabled = raw.toBool())
            "dropboxEnabled" -> settings.copy(dropboxEnabled = raw.toBool())
            "gestureOverlayEnabled" -> settings.copy(gestureOverlayEnabled = raw.toBool())
            "copyScreenshotToClipboard" -> settings.copy(copyScreenshotToClipboard = raw.toBool())

            // ── Ints ──────────────────────────────────────────────────────
            "networkParallelism" -> raw.toIntOrSkip(field) { settings.copy(networkParallelism = it) } ?: settings
            "cacheSizeMb" -> raw.toIntOrSkip(field) { settings.copy(cacheSizeMb = it) } ?: settings
            "backgroundSyncIntervalHours" -> raw.toIntOrSkip(field) { settings.copy(backgroundSyncIntervalHours = it) } ?: settings
            "slideshowInterval" -> raw.toIntOrSkip(field) {
                settings.copy(
                    slideshowInterval = it.coerceIn(
                        AppConstants.MIN_SLIDESHOW_INTERVAL_SECONDS,
                        AppConstants.MAX_SLIDESHOW_INTERVAL_SECONDS
                    )
                )
            } ?: settings
            "defaultIconSize" -> raw.toIntOrSkip(field) { settings.copy(defaultIconSize = it) } ?: settings
            "stopwatchParticipantCount" ->
                raw.toIntOrSkip(field) { settings.copy(stopwatchParticipantCount = it) } ?: settings
            "playerPanelAutoHideSeconds" ->
                raw.toIntOrSkip(field) { settings.copy(playerPanelAutoHideSeconds = it) } ?: settings
            "maxRecipients" -> raw.toIntOrSkip(field) { settings.copy(maxRecipients = it) } ?: settings
            "streamingCacheTtlDays" -> raw.toIntOrSkip(field) { settings.copy(streamingCacheTtlDays = it) } ?: settings
            "epubHorizontalMargin" -> raw.toIntOrSkip(field) { settings.copy(epubHorizontalMargin = it) } ?: settings

            // ── Float ─────────────────────────────────────────────────────
            "epubLineHeight" ->
                raw.trim().toFloatOrNull()?.let { settings.copy(epubLineHeight = it) } ?: skip(field, raw, settings)

            // ── Long SIZE fields (CSV value in the unit shown on the Settings screen) ──
            // Images/Video screens display KB; Audio screen displays MB. textSizeMax has no editable
            // size widget (plain bytes default); treat its raw as bytes - it is empty in the CSV today.
            "imageSizeMin" -> applySizeField(field, raw, KB_TO_BYTES, settings) { s, v -> s.copy(imageSizeMin = v) }
            "imageSizeMax" -> applySizeField(field, raw, KB_TO_BYTES, settings) { s, v -> s.copy(imageSizeMax = v) }
            "videoSizeMin" -> applySizeField(field, raw, KB_TO_BYTES, settings) { s, v -> s.copy(videoSizeMin = v) }
            "videoSizeMax" -> applySizeField(field, raw, KB_TO_BYTES, settings) { s, v -> s.copy(videoSizeMax = v) }
            "audioSizeMin" -> applySizeField(field, raw, MB_TO_BYTES, settings) { s, v -> s.copy(audioSizeMin = v) }
            "audioSizeMax" -> applySizeField(field, raw, MB_TO_BYTES, settings) { s, v -> s.copy(audioSizeMax = v) }
            "textSizeMax" -> applySizeField(field, raw, BYTES_IDENTITY, settings) { s, v -> s.copy(textSizeMax = v) }

            // ── Enums (safe parse; keep current value on failure) ─────────
            "defaultSortMode" ->
                runCatching { SortMode.valueOf(raw.trim()) }.getOrNull()
                    ?.let { settings.copy(defaultSortMode = it) } ?: skip(field, raw, settings)
            "stereoDefaultLayout" -> {
                val mode = StereoMode.fromKey(raw.trim())
                // fromKey() falls back to AUTO on an unknown value; treat AUTO-from-unknown as a skip
                // unless the cell literally said AUTO.
                if (mode == StereoMode.AUTO && !raw.trim().equals("AUTO", ignoreCase = false)) {
                    skip(field, raw, settings)
                } else {
                    settings.copy(stereoDefaultLayout = mode)
                }
            }
            "stereoDefaultProjection" -> {
                val mode = StereoMode.fromKey(raw.trim())
                if (mode == StereoMode.AUTO && !raw.trim().equals("AUTO", ignoreCase = false)) {
                    skip(field, raw, settings)
                } else {
                    settings.copy(stereoDefaultProjection = mode)
                }
            }
            "prefetchCacheMultiplier" ->
                runCatching { PrefetchCacheMultiplier.valueOf(raw.trim()) }.getOrNull()
                    ?.let { settings.copy(prefetchCacheMultiplier = it) } ?: skip(field, raw, settings)
            "streamingCacheCleanupMode" ->
                runCatching { StreamingCacheCleanupMode.valueOf(raw.trim()) }.getOrNull()
                    ?.let { settings.copy(streamingCacheCleanupMode = it) } ?: skip(field, raw, settings)
            "backgroundAudioExitBehavior" ->
                runCatching { BackgroundAudioExitBehavior.valueOf(raw.trim()) }.getOrNull()
                    ?.let { settings.copy(backgroundAudioExitBehavior = it) } ?: skip(field, raw, settings)
            "powerSavingTrigger" ->
                runCatching { PowerSavingTrigger.valueOf(raw.trim()) }.getOrNull()
                    ?.let { settings.copy(powerSavingTrigger = it) } ?: skip(field, raw, settings)
            // S2533 forbids touching the two swipe fields outside BrowseSwipeDirection, so the slot
            // does the write and this branch only names which slot the cell belongs to.
            "browseSwipeLeftAction" ->
                runCatching { BrowseSwipeAction.valueOf(raw.trim()) }.getOrNull()
                    ?.let { BrowseSwipeDirection.LEFT.withAction(settings, it) } ?: skip(field, raw, settings)
            "browseSwipeRightAction" ->
                runCatching { BrowseSwipeAction.valueOf(raw.trim()) }.getOrNull()
                    ?.let { BrowseSwipeDirection.RIGHT.withAction(settings, it) } ?: skip(field, raw, settings)
            "streamsDefaultSort" ->
                runCatching { StreamDefaultSort.valueOf(raw.trim()) }.getOrNull()
                    ?.let { settings.copy(streamsDefaultSort = it) } ?: skip(field, raw, settings)
            "streamsDefaultMediaFilter" ->
                runCatching { StreamMediaTypeFilter.valueOf(raw.trim()) }.getOrNull()
                    ?.let { settings.copy(streamsDefaultMediaFilter = it) } ?: skip(field, raw, settings)
            "streamsCatalogRefreshPolicy" ->
                runCatching { StreamsCatalogRefreshPolicy.valueOf(raw.trim()) }.getOrNull()
                    ?.let { settings.copy(streamsCatalogRefreshPolicy = it) } ?: skip(field, raw, settings)
            "streamsDefaultAudioLanguage" ->
                runCatching { StreamTrackLanguage.valueOf(raw.trim()) }.getOrNull()
                    ?.let { settings.copy(streamsDefaultAudioLanguage = it) } ?: skip(field, raw, settings)
            "streamsDefaultSubtitleLanguage" ->
                runCatching { StreamTrackLanguage.valueOf(raw.trim()) }.getOrNull()
                    ?.let { settings.copy(streamsDefaultSubtitleLanguage = it) } ?: skip(field, raw, settings)

            // ── S0847 capture bands: per-zone action, one branch per zone/direction ───
            "screenshotGestureLeftTopDown" ->
                raw.toScreenshotGestureActionOrNull()?.let {
                    settings.copy(screenshotGesture = settings.screenshotGesture.copy(leftTopDown = it))
                } ?: skip(field, raw, settings)
            "screenshotGestureLeftTopRight" ->
                raw.toScreenshotGestureActionOrNull()?.let {
                    settings.copy(screenshotGesture = settings.screenshotGesture.copy(leftTopRight = it))
                } ?: skip(field, raw, settings)
            "screenshotGestureLeftTopUp" ->
                raw.toScreenshotGestureActionOrNull()?.let {
                    settings.copy(screenshotGesture = settings.screenshotGesture.copy(leftTopUp = it))
                } ?: skip(field, raw, settings)
            "screenshotGestureLeftBottomDown" ->
                raw.toScreenshotGestureActionOrNull()?.let {
                    settings.copy(screenshotGesture = settings.screenshotGesture.copy(leftBottomDown = it))
                } ?: skip(field, raw, settings)
            "screenshotGestureLeftBottomRight" ->
                raw.toScreenshotGestureActionOrNull()?.let {
                    settings.copy(screenshotGesture = settings.screenshotGesture.copy(leftBottomRight = it))
                } ?: skip(field, raw, settings)
            "screenshotGestureLeftBottomUp" ->
                raw.toScreenshotGestureActionOrNull()?.let {
                    settings.copy(screenshotGesture = settings.screenshotGesture.copy(leftBottomUp = it))
                } ?: skip(field, raw, settings)
            "screenshotGestureRightTopDown" ->
                raw.toScreenshotGestureActionOrNull()?.let {
                    settings.copy(screenshotGesture = settings.screenshotGesture.copy(rightTopDown = it))
                } ?: skip(field, raw, settings)
            "screenshotGestureRightTopRight" ->
                raw.toScreenshotGestureActionOrNull()?.let {
                    settings.copy(screenshotGesture = settings.screenshotGesture.copy(rightTopRight = it))
                } ?: skip(field, raw, settings)
            "screenshotGestureRightTopUp" ->
                raw.toScreenshotGestureActionOrNull()?.let {
                    settings.copy(screenshotGesture = settings.screenshotGesture.copy(rightTopUp = it))
                } ?: skip(field, raw, settings)
            "screenshotGestureRightBottomDown" ->
                raw.toScreenshotGestureActionOrNull()?.let {
                    settings.copy(screenshotGesture = settings.screenshotGesture.copy(rightBottomDown = it))
                } ?: skip(field, raw, settings)
            "screenshotGestureRightBottomRight" ->
                raw.toScreenshotGestureActionOrNull()?.let {
                    settings.copy(screenshotGesture = settings.screenshotGesture.copy(rightBottomRight = it))
                } ?: skip(field, raw, settings)
            "screenshotGestureRightBottomUp" ->
                raw.toScreenshotGestureActionOrNull()?.let {
                    settings.copy(screenshotGesture = settings.screenshotGesture.copy(rightBottomUp = it))
                } ?: skip(field, raw, settings)

            // ── S1216 Booleans: capture bands, main-window panels, initial panel state ───
            "screenshotGestureZoneLeftTopEnabled" ->
                settings.copy(screenshotGesture = settings.screenshotGesture.copy(zoneLeftTopEnabled = raw.toBool()))
            "screenshotGestureZoneLeftBottomEnabled" ->
                settings.copy(
                    screenshotGesture = settings.screenshotGesture.copy(zoneLeftBottomEnabled = raw.toBool())
                )
            "screenshotGestureZoneRightTopEnabled" ->
                settings.copy(
                    screenshotGesture = settings.screenshotGesture.copy(zoneRightTopEnabled = raw.toBool())
                )
            "screenshotGestureZoneRightBottomEnabled" ->
                settings.copy(
                    screenshotGesture = settings.screenshotGesture.copy(zoneRightBottomEnabled = raw.toBool())
                )
            "screenshotGestureZoneLeftTopStripVisible" ->
                settings.copy(
                    screenshotGesture = settings.screenshotGesture.copy(zoneLeftTopStripVisible = raw.toBool())
                )
            "screenshotGestureZoneLeftBottomStripVisible" ->
                settings.copy(
                    screenshotGesture = settings.screenshotGesture.copy(zoneLeftBottomStripVisible = raw.toBool())
                )
            "screenshotGestureZoneRightTopStripVisible" ->
                settings.copy(
                    screenshotGesture = settings.screenshotGesture.copy(zoneRightTopStripVisible = raw.toBool())
                )
            "screenshotGestureZoneRightBottomStripVisible" ->
                settings.copy(
                    screenshotGesture = settings.screenshotGesture.copy(zoneRightBottomStripVisible = raw.toBool())
                )
            "showProgramsPanelInMainWindow" ->
                settings.withPrograms { copy(showProgramsPanelInMainWindow = raw.toBool()) }
            "showStreamsPanelInMainWindow" -> settings.copy(showStreamsPanelInMainWindow = raw.toBool())
            "screenRecordingEnabled" -> settings.copy(screenRecordingEnabled = raw.toBool())
            "resourceTypeTabCollapsed" -> settings.copy(resourceTypeTabCollapsed = raw.toBool())
            "programsPanelCollapsed" -> settings.copy(programsPanelCollapsed = raw.toBool())
            "streamsPanelCollapsed" -> settings.copy(streamsPanelCollapsed = raw.toBool())
            // Strategic 6.2: a profile may set this in BOTH directions - a photo frame or a TV box
            // may drop the guard because capture is one of its declared functions.
            "secureSensitiveScreens" -> settings.copy(secureSensitiveScreens = raw.toBool())
            "cameraAspectRatio" -> raw.toIntOrSkip(field) { settings.copy(cameraAspectRatio = it) } ?: settings
            "cameraGridEnabled" -> settings.copy(cameraGridEnabled = raw.toBool())

            // ── S1216 Launcher family: applied only where the home surface is compiled in ───
            "launcherDensityFactor" -> applyLauncherField(field, raw, settings) { s ->
                raw.trim().toFloatOrNull()?.let { s.withLauncher { copy(densityFactor = it) } }
            }
            "launcherTaskbarPlacement" -> applyLauncherField(field, raw, settings) { s ->
                raw.trim().takeIf { it in AppSettings.LAUNCHER_TASKBAR_PLACEMENT_OPTIONS }
                    ?.let { s.withLauncher { copy(taskbarPlacement = it) } }
            }
            "launcherTaskbarPlacementLandscape" -> applyLauncherField(field, raw, settings) { s ->
                raw.trim().takeIf { it in AppSettings.LAUNCHER_TASKBAR_PLACEMENT_OPTIONS }
                    ?.let { s.withLauncher { copy(taskbarPlacementLandscape = it) } }
            }
            "launcherTaskbarRows" -> applyLauncherField(field, raw, settings) { s ->
                raw.trim().toIntOrNull()
                    ?.coerceIn(AppSettings.MIN_LAUNCHER_TASKBAR_ROWS, AppSettings.MAX_LAUNCHER_TASKBAR_ROWS)
                    ?.let { rows -> s.withLauncher { copy(taskbarRows = rows) } }
            }
            "launcherTaskbarShowRecents" -> applyLauncherField(field, raw, settings) { s ->
                s.withLauncher { copy(taskbarShowRecents = raw.toBool()) }
            }
            "launcherTaskbarShowPinned" -> applyLauncherField(field, raw, settings) { s ->
                s.withLauncher { copy(taskbarShowPinned = raw.toBool()) }
            }
            "launcherTaskbarShowTray" -> applyLauncherField(field, raw, settings) { s ->
                s.withLauncher { copy(taskbarShowTray = raw.toBool()) }
            }
            "launcherReplaceSystemStatusArea" -> applyLauncherField(field, raw, settings) { s ->
                s.withLauncher { copy(replaceSystemStatusArea = raw.toBool()) }
            }
            "launcherTopStatusStripMode" -> applyLauncherField(field, raw, settings) { s ->
                s.withLauncher { copy(topStatusStripMode = raw.toBool()) }
            }
            "launcherForeignNotificationsEnabled" -> applyLauncherField(field, raw, settings) { s ->
                s.withLauncher { copy(foreignNotificationsEnabled = raw.toBool()) }
            }
            "launcherTrayShowClock" -> applyLauncherField(field, raw, settings) { s ->
                s.withLauncher { copy(trayShowClock = raw.toBool()) }
            }
            "launcherTrayShowBluetooth" -> applyLauncherField(field, raw, settings) { s ->
                s.withLauncher { copy(trayShowBluetooth = raw.toBool()) }
            }
            "launcherTrayShowTethering" -> applyLauncherField(field, raw, settings) { s ->
                s.withLauncher { copy(trayShowTethering = raw.toBool()) }
            }
            "launcherTrayShowSim1" -> applyLauncherField(field, raw, settings) { s ->
                s.withLauncher { copy(trayShowSim1 = raw.toBool()) }
            }
            "launcherTrayShowSim2" -> applyLauncherField(field, raw, settings) { s ->
                s.withLauncher { copy(trayShowSim2 = raw.toBool()) }
            }
            "launcherTrayShowNetwork" -> applyLauncherField(field, raw, settings) { s ->
                s.withLauncher { copy(trayShowNetwork = raw.toBool()) }
            }
            "launcherTrayShowBattery" -> applyLauncherField(field, raw, settings) { s ->
                s.withLauncher { copy(trayShowBattery = raw.toBool()) }
            }
            "launcherDesktopLocked" -> applyLauncherField(field, raw, settings) { s ->
                s.withLauncher { copy(desktopLocked = raw.toBool()) }
            }
            "launcherWallpaperMode" -> applyLauncherField(field, raw, settings) { s ->
                raw.trim().takeIf { it in AppSettings.LAUNCHER_WALLPAPER_MODES }
                    ?.let { s.withLauncher { copy(wallpaperMode = it) } }
            }
            "launcherScreenBlackoutTimeoutSeconds" -> applyLauncherField(field, raw, settings) { s ->
                raw.trim().toIntOrNull()?.coerceAtLeast(
                    0
                )?.let { s.withLauncher { copy(screenBlackoutTimeoutSeconds = it) } }
            }
            "launcherScreenBlackoutTimeoutOnChargeSeconds" -> applyLauncherField(field, raw, settings) { s ->
                raw.trim().toIntOrNull()?.coerceAtLeast(
                    0
                )?.let { s.withLauncher { copy(screenBlackoutTimeoutOnChargeSeconds = it) } }
            }
            "launcherWidgetBackdropAlpha" -> applyLauncherField(field, raw, settings) { s ->
                raw.trim().toFloatOrNull()?.coerceIn(0.0f, 1.0f)
                    ?.let { AppSettings.snapLauncherWidgetBackdropAlpha(it) }
                    ?.let { s.withLauncher { copy(widgetBackdropAlpha = it) } }
            }
            "launcherWallpaperIntensity" -> applyLauncherField(field, raw, settings) { s ->
                raw.trim().toFloatOrNull()
                    ?.let { AppSettings.coerceLauncherWallpaperIntensity(it) }
                    ?.let { s.withLauncher { copy(wallpaperIntensity = it) } }
            }
            "launcherWallpaperAnimationSpeed" -> applyLauncherField(field, raw, settings) { s ->
                raw.trim().toFloatOrNull()
                    ?.let { AppSettings.coerceLauncherWallpaperAnimationSpeed(it) }
                    ?.let { s.withLauncher { copy(wallpaperAnimationSpeed = it) } }
            }
            "launcherWallpaperParticleDensity" -> applyLauncherField(field, raw, settings) { s ->
                raw.trim().toFloatOrNull()
                    ?.let { AppSettings.coerceLauncherWallpaperParticleDensity(it) }
                    ?.let { s.withLauncher { copy(wallpaperParticleDensity = it) } }
            }
            "launcherCaptionSize" -> applyLauncherField(field, raw, settings) { s ->
                raw.trim().takeIf { it in AppSettings.LAUNCHER_CAPTION_SIZE_OPTIONS }
                    ?.let { s.withLauncher { copy(captionSize = it) } }
            }
            "launcherSingleLineCaptions" -> applyLauncherField(field, raw, settings) { s ->
                s.withLauncher { copy(singleLineCaptions = raw.toBool()) }
            }
            "launcherStrongFocusFrame" -> applyLauncherField(field, raw, settings) { s ->
                s.withLauncher { copy(strongFocusFrame = raw.toBool()) }
            }

            // ── String set fields (delimiter: comma, semicolon or pipe) ───
            "enabledShareTargets" -> settings.copy(enabledShareTargets = raw.toStringSet())
            "disabledShareTargets" -> settings.copy(disabledShareTargets = raw.toStringSet())

            // ── String fields stored verbatim ─────────────────────────────
            // colorTheme accepts AUTO/LIGHT/DARK; the CSV authored BLACK as the dark variant.
            "colorTheme" -> settings.copy(
                colorTheme = if (raw.trim().equals("BLACK", ignoreCase = true)) "DARK" else raw.trim()
            )
            "textReaderTheme" -> settings.copy(textReaderTheme = raw.trim())
            "pdfColorMode" -> settings.copy(pdfColorMode = raw.trim())
            "audioEmptyStateMode" -> settings.copy(audioEmptyStateMode = raw.trim())
            "ocrDefaultFontSize" -> settings.copy(ocrDefaultFontSize = raw.trim())
            "ocrDefaultFontFamily" -> settings.copy(ocrDefaultFontFamily = raw.trim())
            "ocrEngineType" -> settings.copy(ocrEngineType = raw.trim())
            "paddleOcrModel" -> settings.copy(paddleOcrModel = raw.trim())
            "linkDownloadMaxResolution" -> settings.copy(linkDownloadMaxResolution = raw.trim())
            // S2571: no "language" branch. LocaleHelper owns the interface language, and applying it
            // means saveLanguage, which restarts the activity stack - unacceptable mid-onboarding,
            // where a profile is applied. The field is registered non-presettable, so it lands in skip().
            "translationSourceLanguage" -> settings.copy(translationSourceLanguage = raw.trim())
            "ocrLanguage" -> settings.copy(ocrLanguage = raw.trim())
            "translationTargetLanguage" -> settings.copy(translationTargetLanguage = raw.trim())
            "videoSnapshotFormat" -> settings.copy(videoSnapshotFormat = raw.trim())

            // ── Special: multi-window capability gate ─────────────────────
            "allowSeparateWindow" -> {
                val value = when {
                    raw.trim().equals(CAPABILITY_TOKEN, ignoreCase = true) ->
                        MultiWindowCapabilityDetector.defaultAllowSeparateWindow(context)
                    else -> raw.toBool()
                }
                settings.copy(allowSeparateWindow = value)
            }

            // ── Unknown field name, or a deliberately non-presettable field ───
            // Credentials, pointers, consents, session state and one-shot hints intentionally have no
            // branch: even with a non-empty CSV cell a profile apply must never overwrite them. Since
            // S1216 that intent is also data - docs/settings/device-profile-nonpresettable.json - so the
            // coverage gate can tell a forbidden field from a forgotten one. This branch stays the last
            // line of defence at runtime; the registry is what makes the rule checkable.
            else -> skip(field, raw, settings)
        }
    }

    /**
     * Applies a launcher row only where the build ships the home surface (strategic ADR-5).
     * Without the seam check a flavor without the launcher would persist values for a screen the
     * user can never open, and the divergence would surface only on a device.
     * [set] returns null when the raw cell does not parse, which is treated as a skip.
     */
    private fun applyLauncherField(
        field: String,
        raw: String,
        settings: AppSettings,
        set: (AppSettings) -> AppSettings?
    ): AppSettings {
        if (!launcherMode.isAvailableInBuild) return skip(field, raw, settings)
        return set(settings) ?: skip(field, raw, settings)
    }

    private fun applySizeField(
        field: String,
        raw: String,
        multiplier: Long,
        settings: AppSettings,
        set: (AppSettings, Long) -> AppSettings
    ): AppSettings {
        val units = raw.trim().toLongOrNull() ?: return skip(field, raw, settings)
        return set(settings, units * multiplier)
    }

    private fun String.toBool(): Boolean = this.trim().equals("TRUE", ignoreCase = true)

    /** Parses a [ScreenshotGestureAction] by exact enum name; null (→ skip) on an unknown value. */
    private fun String.toScreenshotGestureActionOrNull(): ScreenshotGestureAction? =
        runCatching { ScreenshotGestureAction.valueOf(this.trim()) }.getOrNull()

    /** Splits a CSV-list cell into a set of non-empty trimmed tokens (comma, semicolon or pipe). */
    private fun String.toStringSet(): Set<String> =
        this.split(',', ';', '|').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    private inline fun String.toIntOrSkip(field: String, set: (Int) -> AppSettings): AppSettings? {
        val parsed = this.trim().toIntOrNull()
        if (parsed == null) {
            Timber.w("Device profile preset: skipped $field=$this")
            return null
        }
        return set(parsed)
    }

    private fun skip(field: String, raw: String, settings: AppSettings): AppSettings {
        Timber.w("Device profile preset: skipped $field=$raw")
        return settings
    }

    companion object {
        private const val KB_TO_BYTES = 1024L
        private const val MB_TO_BYTES = 1024L * 1024L
        private const val BYTES_IDENTITY = 1L
        private const val CAPABILITY_TOKEN = "true_if_capable"
    }
}
