package com.sza.fastmediasorter.domain.usecase

import android.os.Build
import com.sza.fastmediasorter.core.letterbox.LetterboxFillMath
import com.sza.fastmediasorter.data.local.db.AutoSortRuleEntity
import com.sza.fastmediasorter.data.local.db.FavoritesEntity
import com.sza.fastmediasorter.data.local.db.LauncherCellEntity
import com.sza.fastmediasorter.data.local.db.LauncherJournalEntity
import com.sza.fastmediasorter.data.local.db.LauncherLaunchStatsEntity
import com.sza.fastmediasorter.data.local.db.NetworkCredentialsEntity
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.BackupAutoSortRule
import com.sza.fastmediasorter.domain.model.BackupHostPort
import com.sza.fastmediasorter.domain.model.BackupLauncherRecent
import com.sza.fastmediasorter.domain.model.FileTypeFlags
import com.sza.fastmediasorter.domain.model.HostPort
import com.sza.fastmediasorter.domain.model.LauncherRecentsMerge
import com.sza.fastmediasorter.domain.model.LetterboxHaloSettings
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ScheduledFileConditions
import com.sza.fastmediasorter.domain.model.ScheduledOpType
import com.sza.fastmediasorter.domain.model.ScheduledOperation
import com.sza.fastmediasorter.domain.model.StereoMode
import com.sza.fastmediasorter.domain.model.TimeFilter
import com.sza.fastmediasorter.domain.model.autosort.AutoSortAction
import com.sza.fastmediasorter.domain.model.autosort.AutoSortNameMatchMode
import com.sza.fastmediasorter.domain.model.autosort.AutoSortRule
import com.sza.fastmediasorter.domain.model.autosort.AutoSortSubfolderMode
import com.sza.fastmediasorter.domain.model.launcher.LauncherSettings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Converts domain models to backup DTOs and back. Since S5117 no secret is written, and one found in an
 * older copy (network password, SSH key, default network password, source PIN) is never read back.
 */
@Suppress("LargeClass")
object BackupMapper {

    // S1346: pinned threshold, deliberately NOT BackupPayload.CURRENT_VERSION - a future bump of
    // that constant for an unrelated schema change must not silently change this gate.
    private const val MIN_VERSION_FOR_TRUSTED_OPEN_IN_PLAYER = 6

    /**
     * S1346: pre-v6 backups always persisted `true` (the pre-S0981 default was ON), so an old
     * backup's value cannot be trusted as a deliberate choice - force OFF, matching
     * `S0981OpenInPlayerDefaultOff`'s own "cannot distinguish old default from deliberate choice,
     * reset unconditionally" trade-off (S0386 precedent).
     */
    private fun resolveOpenInPlayer(backupValue: Boolean?, currentValue: Boolean, payloadVersion: Int): Boolean =
        if (payloadVersion >= MIN_VERSION_FOR_TRUSTED_OPEN_IN_PLAYER) {
            backupValue ?: currentValue
        } else {
            false
        }

    fun toBackupPayload(
        settings: AppSettings,
        resources: List<MediaResource>,
        favorites: List<BackupFavorite>,
        appVersionCode: Long,
        appVersionName: String,
        scheduledOperations: List<BackupScheduledOperation> = emptyList(),
        autoSortRules: List<BackupAutoSortRule>? = null
    ): BackupPayload {
        val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return BackupPayload(
            version = BackupPayload.CURRENT_VERSION,
            appVersionCode = appVersionCode,
            appVersionName = appVersionName,
            createdAt = isoFormat.format(Date()),
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
            androidVersion = Build.VERSION.SDK_INT,
            settings = toBackupSettings(settings),
            resources = resources.map { toBackupResource(it) },
            favorites = favorites,
            scheduledOperations = scheduledOperations,
            autoSortRules = autoSortRules
        )
    }

    fun toAutoSortRuleEntity(rule: AutoSortRule): AutoSortRuleEntity = AutoSortRuleEntity(
        id = rule.id,
        name = rule.name,
        sourceResourceId = rule.sourceResourceId,
        priorityOrder = rule.priorityOrder,
        isEnabled = rule.isEnabled,
        mediaTypesMask = rule.mediaTypesMask,
        namePattern = rule.namePattern,
        nameMatchMode = rule.nameMatchMode.name,
        minSizeBytes = rule.minSizeBytes,
        maxSizeBytes = rule.maxSizeBytes,
        minAgeDays = rule.minAgeDays,
        maxAgeDays = rule.maxAgeDays,
        action = rule.action.name,
        targetResourceId = rule.targetResourceId,
        targetSubfolder = rule.targetSubfolder,
        subfolderMode = rule.subfolderMode.name,
        createdAt = rule.createdAt,
        updatedAt = rule.updatedAt,
    )

    fun toBackupAutoSortRule(
        entity: AutoSortRuleEntity,
        resourceLookup: Map<Long, MediaResource>,
    ): BackupAutoSortRule? = toBackupAutoSortRule(
        AutoSortRule(
            id = entity.id,
            name = entity.name,
            sourceResourceId = entity.sourceResourceId,
            priorityOrder = entity.priorityOrder,
            isEnabled = entity.isEnabled,
            mediaTypesMask = entity.mediaTypesMask,
            namePattern = entity.namePattern,
            nameMatchMode = runCatching { AutoSortNameMatchMode.valueOf(entity.nameMatchMode) }
                .getOrDefault(AutoSortNameMatchMode.CONTAINS),
            minSizeBytes = entity.minSizeBytes,
            maxSizeBytes = entity.maxSizeBytes,
            minAgeDays = entity.minAgeDays,
            maxAgeDays = entity.maxAgeDays,
            action = runCatching { AutoSortAction.valueOf(entity.action) }
                .getOrDefault(AutoSortAction.MOVE),
            targetResourceId = entity.targetResourceId,
            targetSubfolder = entity.targetSubfolder,
            subfolderMode = runCatching { AutoSortSubfolderMode.valueOf(entity.subfolderMode) }
                .getOrDefault(AutoSortSubfolderMode.NONE),
            createdAt = entity.createdAt,
            updatedAt = entity.updatedAt,
        ),
        resourceLookup,
    )

    fun toBackupAutoSortRule(
        rule: AutoSortRule,
        resourceLookup: Map<Long, MediaResource>,
    ): BackupAutoSortRule? {
        val src = resourceLookup[rule.sourceResourceId]
        val dst = resourceLookup[rule.targetResourceId]
        return if (src == null || dst == null) {
            null
        } else {
            BackupAutoSortRule(
                name = rule.name,
                sourceResourcePath = src.path,
                sourceResourceType = src.type.name,
                sourceExchangeAccount = src.exchangeAccount,
                sourceExchangeResourceId = src.exchangeResourceId,
                priorityOrder = rule.priorityOrder,
                isEnabled = rule.isEnabled,
                mediaTypesMask = rule.mediaTypesMask,
                namePattern = rule.namePattern,
                nameMatchMode = rule.nameMatchMode.name,
                minSizeBytes = rule.minSizeBytes,
                maxSizeBytes = rule.maxSizeBytes,
                minAgeDays = rule.minAgeDays,
                maxAgeDays = rule.maxAgeDays,
                action = rule.action.name,
                targetResourcePath = dst.path,
                targetResourceType = dst.type.name,
                targetExchangeAccount = dst.exchangeAccount,
                targetExchangeResourceId = dst.exchangeResourceId,
                targetSubfolder = rule.targetSubfolder,
                subfolderMode = rule.subfolderMode.name,
                createdAt = rule.createdAt,
                updatedAt = rule.updatedAt,
            )
        }
    }

    fun toAutoSortRule(
        backup: BackupAutoSortRule,
        resourcesByPath: Map<String, MediaResource>,
    ): AutoSortRule? {
        val src = findResource(
            candidates = resourcesByPath.values,
            exchangeAccount = backup.sourceExchangeAccount,
            exchangeResourceId = backup.sourceExchangeResourceId,
            path = backup.sourceResourcePath,
            type = backup.sourceResourceType,
        )
        val dst = findResource(
            candidates = resourcesByPath.values,
            exchangeAccount = backup.targetExchangeAccount,
            exchangeResourceId = backup.targetExchangeResourceId,
            path = backup.targetResourcePath,
            type = backup.targetResourceType,
        )
        val name = backup.name.trim().takeIf { it.isNotEmpty() }
        return if (src == null || dst == null || name == null) {
            null
        } else {
            AutoSortRule(
                id = 0L,
                name = name,
                sourceResourceId = src.id,
                priorityOrder = backup.priorityOrder,
                isEnabled = backup.isEnabled,
                mediaTypesMask = backup.mediaTypesMask,
                namePattern = backup.namePattern,
                nameMatchMode = runCatching { AutoSortNameMatchMode.valueOf(backup.nameMatchMode) }
                    .getOrDefault(AutoSortNameMatchMode.CONTAINS),
                minSizeBytes = backup.minSizeBytes,
                maxSizeBytes = backup.maxSizeBytes,
                minAgeDays = backup.minAgeDays,
                maxAgeDays = backup.maxAgeDays,
                action = runCatching { AutoSortAction.valueOf(backup.action) }
                    .getOrDefault(AutoSortAction.MOVE),
                targetResourceId = dst.id,
                targetSubfolder = backup.targetSubfolder,
                subfolderMode = runCatching { AutoSortSubfolderMode.valueOf(backup.subfolderMode) }
                    .getOrDefault(AutoSortSubfolderMode.NONE),
                createdAt = backup.createdAt,
                updatedAt = backup.updatedAt,
            )
        }
    }

    fun toBackupScheduledOperation(
        op: ScheduledOperation,
        resourceLookup: Map<Long, MediaResource>
    ): BackupScheduledOperation? =
        if (op.operationType == ScheduledOpType.WATCH_MESSAGE) {
            toBackupWatchMessage(op)
        } else {
            toBackupFileOperation(op, resourceLookup)
        }

    /**
     * S4248: a watch message reads no resource, so its source path is written empty. A reader from before
     * S4248 resolves an empty path to no resource and skips the record, which is the intended degradation.
     */
    private fun toBackupWatchMessage(op: ScheduledOperation) = BackupScheduledOperation(
        isEnabled = op.isEnabled,
        sourceResourcePath = "",
        operationType = op.operationType.name,
        startTimeHour = op.startTimeHour,
        startTimeMinute = op.startTimeMinute,
        intervalHours = op.intervalHours,
        intervalMinutes = op.intervalMinutes,
        silentMode = op.silentMode,
        watchTitle = op.watchTitle,
        watchText = op.watchText,
        watchImageUri = op.watchImageUri
    )

    private fun toBackupFileOperation(
        op: ScheduledOperation,
        resourceLookup: Map<Long, MediaResource>
    ): BackupScheduledOperation? {
        val src = op.sourceResourceId?.let { resourceLookup[it] } ?: return null
        val dst = if (op.targetResourceId != null) resourceLookup[op.targetResourceId] else null
        return BackupScheduledOperation(
            isEnabled = op.isEnabled,
            sourceResourcePath = src.path,
            sourceResourceType = src.type.name,
            sourceExchangeAccount = src.exchangeAccount,
            sourceExchangeResourceId = src.exchangeResourceId,
            operationType = op.operationType.name,
            targetResourcePath = dst?.path,
            targetResourceType = dst?.type?.name,
            targetExchangeAccount = dst?.exchangeAccount,
            targetExchangeResourceId = dst?.exchangeResourceId,
            fileTypeMask = op.fileTypeMask,
            fileTypeFilter = null,
            timeFilter = op.timeFilter.name,
            startTimeHour = op.startTimeHour,
            startTimeMinute = op.startTimeMinute,
            intervalHours = op.intervalHours,
            intervalMinutes = op.intervalMinutes,
            overwrite = op.overwrite,
            silentMode = op.silentMode,
            fileNameMask = op.fileConditions.nameMask,
            minAgeHours = op.fileConditions.minAgeHours,
            maxAgeHours = op.fileConditions.maxAgeHours,
            minSizeBytes = op.fileConditions.minSizeBytes,
            maxSizeBytes = op.fileConditions.maxSizeBytes
        )
    }

    fun toScheduledOperation(
        backup: BackupScheduledOperation,
        resourcesByPath: Map<String, MediaResource>
    ): ScheduledOperation? {
        val opType = runCatching { ScheduledOpType.valueOf(backup.operationType) }
            .getOrElse { ScheduledOpType.COPY }
        return if (opType == ScheduledOpType.WATCH_MESSAGE) {
            toWatchMessage(backup)
        } else {
            toFileOperation(backup, opType, resourcesByPath)
        }
    }

    /** S4248: restored with no source and no target; a record without a title is not a message and is dropped. */
    private fun toWatchMessage(backup: BackupScheduledOperation): ScheduledOperation? {
        val title = backup.watchTitle?.takeIf { it.isNotBlank() } ?: return null
        return ScheduledOperation(
            id = 0,
            isEnabled = backup.isEnabled,
            sourceResourceId = null,
            operationType = ScheduledOpType.WATCH_MESSAGE,
            targetResourceId = null,
            timeFilter = TimeFilter.ALL,
            startTimeHour = backup.startTimeHour,
            startTimeMinute = backup.startTimeMinute,
            intervalHours = backup.intervalHours,
            intervalMinutes = backup.intervalMinutes,
            silentMode = backup.silentMode,
            watchTitle = title,
            watchText = backup.watchText,
            watchImageUri = backup.watchImageUri
        )
    }

    private fun toFileOperation(
        backup: BackupScheduledOperation,
        opType: ScheduledOpType,
        resourcesByPath: Map<String, MediaResource>
    ): ScheduledOperation? {
        val src = findResource(
            candidates = resourcesByPath.values,
            exchangeAccount = backup.sourceExchangeAccount,
            exchangeResourceId = backup.sourceExchangeResourceId,
            path = backup.sourceResourcePath,
            type = backup.sourceResourceType
        )

        val dst = findResource(
            candidates = resourcesByPath.values,
            exchangeAccount = backup.targetExchangeAccount,
            exchangeResourceId = backup.targetExchangeResourceId,
            path = backup.targetResourcePath,
            type = backup.targetResourceType
        )

        if (src == null || (opType.usesTarget && dst == null)) return null

        return ScheduledOperation(
            id = 0,
            isEnabled = backup.isEnabled,
            sourceResourceId = src.id,
            operationType = opType,
            targetResourceId = dst?.id,
            fileTypeMask = backup.fileTypeMask
                ?: FileTypeFlags.fromLegacyName(backup.fileTypeFilter ?: ""),
            timeFilter = runCatching { TimeFilter.valueOf(backup.timeFilter) }
                .getOrElse { TimeFilter.ALL },
            startTimeHour = backup.startTimeHour,
            startTimeMinute = backup.startTimeMinute,
            intervalHours = backup.intervalHours,
            intervalMinutes = backup.intervalMinutes,
            overwrite = backup.overwrite,
            silentMode = backup.silentMode,
            fileConditions = ScheduledFileConditions(
                nameMask = backup.fileNameMask,
                minAgeHours = backup.minAgeHours,
                maxAgeHours = backup.maxAgeHours,
                minSizeBytes = backup.minSizeBytes,
                maxSizeBytes = backup.maxSizeBytes
            )
        )
    }

    /**
     * S4238: the exchange identity names a resource the way the exchange directory does and outlives a
     * changed path, so it is tried first; path and type remain the key for everything that never came from
     * the directory and for a payload written before the identity was carried.
     */
    private fun findResource(
        candidates: Collection<MediaResource>,
        exchangeAccount: String?,
        exchangeResourceId: String?,
        path: String?,
        type: String?
    ): MediaResource? {
        val byIdentity = if (exchangeAccount != null && exchangeResourceId != null) {
            candidates.firstOrNull {
                it.exchangeAccount == exchangeAccount && it.exchangeResourceId == exchangeResourceId
            }
        } else {
            null
        }
        return byIdentity ?: if (path != null && type != null) {
            candidates.firstOrNull { it.path == path && it.type.name == type }
        } else {
            null
        }
    }

    fun toBackupSettings(settings: AppSettings): BackupSettings {
        return BackupSettings(
            isResourceGridMode = settings.isResourceGridMode,
            isResourceTableMode = settings.isResourceTableMode,
            resourceGridCellSize = settings.resourceGridCellSize.name,
            language = settings.language,
            defaultUser = settings.defaultUser,
            preventSleep = settings.preventSleep,
            keepScreenOnPlayer = settings.keepScreenOnPlayer,
            showSmallControls = settings.showSmallControls,
            embeddedGameEnabled = settings.embeddedGameEnabled,
            frontFlashlightEnabled = settings.frontFlashlightEnabled,
            frontFlashlightColor = settings.frontFlashlightColor,
            waterFlashlightEnabled = settings.waterFlashlightEnabled,
            networkParallelism = settings.networkParallelism,
            cacheSizeMb = settings.cacheSizeMb,
            isCacheSizeUserModified = settings.isCacheSizeUserModified,
            enableBackgroundSync = settings.enableBackgroundSync,
            backgroundSyncIntervalHours = settings.backgroundSyncIntervalHours,
            smbEnabled = settings.smbEnabled,
            sftpEnabled = settings.sftpEnabled,
            ftpEnabled = settings.ftpEnabled,
            googleDriveEnabled = settings.googleDriveEnabled,
            oneDriveEnabled = settings.oneDriveEnabled,
            dropboxEnabled = settings.dropboxEnabled,
            allFiles = settings.allFiles,
            showHiddenFiles = settings.showHiddenFiles,
            showSubfoldersAsItems = settings.showSubfoldersAsItems,
            supportImages = settings.supportImages,
            imageSizeMin = settings.imageSizeMin,
            imageSizeMax = settings.imageSizeMax,
            loadFullSizeImages = settings.loadFullSizeImages,
            cropImagesToFullscreen = settings.cropImagesToFullscreen,
            supportGifs = settings.supportGifs,
            supportVideos = settings.supportVideos,
            videoSizeMin = settings.videoSizeMin,
            videoSizeMax = settings.videoSizeMax,
            supportAudio = settings.supportAudio,
            audioSizeMin = settings.audioSizeMin,
            audioSizeMax = settings.audioSizeMax,
            searchAudioCoversOnline = settings.searchAudioCoversOnline,
            searchAudioCoversOnlyOnWifi = settings.searchAudioCoversOnlyOnWifi,
            saveAudioMetadataLocally = settings.saveAudioMetadataLocally,
            enablePhotosDuringAudio = settings.enablePhotosDuringAudio,
            audioBackgroundPhotosResourceId = settings.audioBackgroundPhotosResourceId,
            enablePersistentAudioPlayback = settings.enablePersistentAudioPlayback,
            audioEmptyStateMode = settings.audioEmptyStateMode,
            supportText = settings.supportText,
            supportPdf = settings.supportPdf,
            supportEpub = settings.supportEpub,
            supportOfficeDocuments = settings.supportOfficeDocuments,
            showPdfThumbnails = settings.showPdfThumbnails,
            textSizeMax = settings.textSizeMax,
            showTextLineNumbers = settings.showTextLineNumbers,
            textReaderTheme = settings.textReaderTheme,
            markdownRendered = settings.markdownRendered,
            syntaxHighlighting = settings.syntaxHighlighting,
            pdfScrollMode = settings.pdfScrollMode,
            pdfColorMode = settings.pdfColorMode,
            epubLineHeight = settings.epubLineHeight,
            epubHorizontalMargin = settings.epubHorizontalMargin,
            enableTranslation = settings.enableTranslation,
            translationSourceLanguage = settings.translationSourceLanguage,
            ocrLanguage = settings.ocrLanguage,
            translationTargetLanguage = settings.translationTargetLanguage,
            translationLensStyle = settings.translationLensStyle,
            enableOcr = settings.enableOcr,
            ocrDefaultFontSize = settings.ocrDefaultFontSize,
            ocrDefaultFontFamily = settings.ocrDefaultFontFamily,
            ocrEngineType = settings.ocrEngineType,
            paddleOcrModel = settings.paddleOcrModel,
            defaultSortMode = settings.defaultSortMode.name,
            slideshowInterval = settings.slideshowInterval,
            enableSlideshowBackgroundMusic = settings.enableSlideshowBackgroundMusic,
            playToEndInSlideshow = settings.playToEndInSlideshow,
            skipVideosInSlideshow = settings.skipVideosInSlideshow,
            allowRename = settings.allowRename,
            allowDelete = settings.allowDelete,
            useTrash = settings.useTrash,
            enableFileDoOperations = settings.enableFileDoOperations,
            confirmDelete = settings.confirmDelete,
            confirmMove = settings.confirmMove,
            defaultGridMode = settings.defaultGridMode,
            hideGridActionButtons = settings.hideGridActionButtons,
            fileOpsInOverflowMenu = settings.fileOpsInOverflowMenu,
            fileOpsOverflowMenuHintShown = settings.fileOpsOverflowMenuHintShown,
            hideSystemUiInFullscreen = settings.hideSystemUiInFullscreen,
            defaultIconSize = settings.defaultIconSize,
            defaultShowCommandPanel = settings.defaultShowCommandPanel,
            openVideoInFullscreen = settings.openVideoInFullscreen,
            showDetailedErrors = settings.showDetailedErrors,
            showPlayerHintOnFirstRun = settings.showPlayerHintOnFirstRun,
            alwaysShowTouchZonesOverlay = settings.alwaysShowTouchZonesOverlay,
            nineZoneGridEnabled = settings.nineZoneGridEnabled,
            showVideoThumbnails = settings.showVideoThumbnails,
            enablePlayerWarmup = settings.enablePlayerWarmup,
            rendererMigrationEnabled = settings.rendererMigrationEnabled,
            enableSafeMode = settings.enableSafeMode,
            enableScheduledOperations = settings.enableScheduledOperations,
            enableCopying = settings.enableCopying,
            goToNextAfterCopy = settings.goToNextAfterCopy,
            overwriteOnCopy = settings.overwriteOnCopy,
            enableMoving = settings.enableMoving,
            overwriteOnMove = settings.overwriteOnMove,
            enableUndo = settings.enableUndo,
            maxRecipients = settings.maxRecipients,
            enableFavorites = settings.enableFavorites,
            disableCameraCapture = settings.disableCameraCapture,
            skipCameraFilenameDialog = settings.skipCameraFilenameDialog,
            cameraCaptureOpenForEditing = settings.cameraCaptureOpenForEditing,
            cameraCaptureCopyToClipboard = settings.cameraCaptureCopyToClipboard,
            copyPanelCollapsed = settings.copyPanelCollapsed,
            movePanelCollapsed = settings.movePanelCollapsed,
            resourceTypeTabCollapsed = settings.resourceTypeTabCollapsed,
            enablePictureInPicture = settings.enablePictureInPicture,
            defaultRememberFileList = settings.defaultRememberFileList,
            dynamicBackgroundExtension = settings.dynamicBackgroundExtension,
            letterboxHaloEnabled = settings.letterboxHalo.enabled,
            letterboxHaloGrowth = settings.letterboxHalo.growth,
            letterboxHaloSpeed = settings.letterboxHalo.speed,
            enableThumbnailPreload = settings.enableThumbnailPreload,
            thumbnailPreloadWifiOnly = settings.thumbnailPreloadWifiOnly,
            videoSnapshotResourceId = settings.videoSnapshotResourceId,
            videoSnapshotFormat = settings.videoSnapshotFormat,
            videoFrameCopyToClipboard = settings.videoFrameCopyToClipboard,
            linkAutoDownloadEnabled = settings.linkAutoDownloadEnabled,
            linkAutoDownloadResourceId = settings.linkAutoDownloadResourceId,
            linkAutoDownloadOpenInPlayer = settings.linkAutoDownloadOpenInPlayer,
            linkDownloadWithoutAsking = settings.linkDownloadWithoutAsking,
            linkDownloadSuppressSuccessNotification = settings.linkDownloadSuppressSuccessNotification,
            linkDownloadMaxResolution = settings.linkDownloadMaxResolution,
            linkDownloadAudioOnly = settings.linkDownloadAudioOnly,
            linkDownloadLoginWallHeuristicEnabled = settings.linkDownloadLoginWallHeuristicEnabled,
            vrAutoImmersive = settings.vrAutoImmersive,
            disable3dVr = settings.disable3dVr,
            // S0326: global 3D/VR default settings
            stereoAutoDetectEnabled = settings.stereoAutoDetectEnabled,
            stereoTrustFilename = settings.stereoTrustFilename,
            stereoTrustMetadata = settings.stereoTrustMetadata,
            stereoTrustAspectRatio = settings.stereoTrustAspectRatio,
            stereoAmbiguityBestGuess = settings.stereoAmbiguityBestGuess,
            stereoDefaultLayout = settings.stereoDefaultLayout.name,
            stereoDefaultProjection = settings.stereoDefaultProjection.name,
            // S1740: Launcher settings
            launcherDensityFactor = settings.launcherDensityFactor,
            launcherTaskbarPlacement = settings.launcherTaskbarPlacement,
            launcherTaskbarShowRecents = settings.launcherTaskbarShowRecents,
            launcherTaskbarShowPinned = settings.launcherTaskbarShowPinned,
            launcherTaskbarShowTray = settings.launcherTaskbarShowTray,
            launcherReplaceSystemStatusArea = settings.launcherReplaceSystemStatusArea,
            launcherTopStatusStripMode = settings.launcherTopStatusStripMode,
            launcherForeignNotificationsEnabled = settings.launcherForeignNotificationsEnabled,
            launcherTrayShowClock = settings.launcherTrayShowClock,
            launcherTrayShowBluetooth = settings.launcherTrayShowBluetooth,
            launcherTrayShowTethering = settings.launcherTrayShowTethering,
            launcherTrayShowSim1 = settings.launcherTrayShowSim1,
            launcherTrayShowSim2 = settings.launcherTrayShowSim2,
            launcherTrayShowNetwork = settings.launcherTrayShowNetwork,
            launcherTrayShowBattery = settings.launcherTrayShowBattery,
            launcherRotationHintShown = settings.launcherRotationHintShown,
            launcherDesktopLocked = settings.launcherDesktopLocked,
            launcherDesktopDoubleTapLockEnabled = settings.launcherDesktopDoubleTapLockEnabled,
            launcherWallpaperMode = settings.launcherWallpaperMode,
            launcherWallpaperImagePath = settings.launcherWallpaperImagePath,
            launcherWallpaperCameraId = settings.launcherWallpaperCameraId,
            allAppsSortOrder = settings.allAppsSortOrder,
            allAppsSortDescending = settings.allAppsSortDescending,
            launcherScreenBlackoutTimeoutSeconds = settings.launcherScreenBlackoutTimeoutSeconds,
            launcherScreenBlackoutTimeoutOnChargeSeconds = settings.launcherScreenBlackoutTimeoutOnChargeSeconds,
            // S2632: absent from BackupSettings until now, so a restore silently reset both.
            launcherTrayShowSpeed = settings.launcherTrayShowSpeed,
            launcherAnimationPalette = settings.launcherAnimationPalette,
            // S2648: the 124 settings the flat block above never carried, written as eight groups.
            screenshotGesture = BackupSettingsGroupMapper.toGesture(settings),
            launcherExtra = BackupSettingsGroupMapper.toLauncherExtra(settings),
            capture = BackupSettingsGroupMapper.toCapture(settings),
            programs = BackupSettingsGroupMapper.toPrograms(settings),
            streams = BackupSettingsGroupMapper.toStreams(settings),
            appearance = BackupSettingsGroupMapper.toAppearance(settings),
            playerExtra = BackupSettingsGroupMapper.toPlayerExtra(settings),
            integration = BackupSettingsGroupMapper.toIntegration(settings),
        )
    }

    fun toBackupResource(resource: MediaResource): BackupResource {
        return BackupResource(
            name = resource.name,
            path = resource.path,
            type = resource.type.name,
            cloudProvider = resource.cloudProvider?.name,
            cloudFolderId = resource.cloudFolderId,
            accountId = resource.accountId,
            credentialsId = resource.credentialsId,
            displayMode = resource.displayMode.name,
            sortMode = resource.sortMode.name,
            displayOrder = resource.displayOrder,
            isDestination = resource.isDestination,
            destinationColor = resource.destinationColor,
            destinationOrder = resource.destinationOrder ?: -1,
            isWritable = resource.isWritable,
            isReadOnly = resource.isReadOnly,
            scanSubdirectories = resource.scanSubdirectories,
            disableThumbnails = resource.disableThumbnails,
            allFiles = resource.allFiles,
            showHiddenFiles = resource.showHiddenFiles,
            showSubfoldersAsItems = resource.showSubfoldersAsItems,
            supportedMediaTypes = resource.supportedMediaTypes.map { it.name },
            profile = resource.profile.name,
            readSpeedMbps = resource.readSpeedMbps,
            writeSpeedMbps = resource.writeSpeedMbps,
            recommendedThreads = resource.recommendedThreads,
            slideshowInterval = resource.slideshowInterval,
            rememberFileList = resource.rememberFileList,
            comment = resource.comment,
            showCommandPanel = resource.showCommandPanel,
            hostKeyFingerprint = resource.hostKeyFingerprint,
            altAccessPaths = resource.altAccessPaths.takeIf { it.isNotEmpty() }
                ?.map { BackupHostPort(host = it.host, port = it.port) },
            exchangeAccount = resource.exchangeAccount,
            exchangeResourceId = resource.exchangeResourceId,
            exchangeDeviceName = resource.exchangeDeviceName,
            pinRequired = resource.isPinProtected.takeIf { it }
        )
    }

    fun toAppSettings(backup: BackupSettings, current: AppSettings, payloadVersion: Int): AppSettings {
        val flatRestored = current.copy(
            isResourceGridMode = backup.isResourceGridMode,
            isResourceTableMode = backup.isResourceTableMode,
            resourceGridCellSize = com.sza.fastmediasorter.domain.model.ResourceGridCellSize
                .fromName(backup.resourceGridCellSize),
            // S2571: no language here. LocaleHelper owns it and this mapper has no Context; the restore
            // applies BackupSettings.language itself, after the transaction. The backup still records it.
            preventSleep = backup.preventSleep,
            keepScreenOnPlayer = backup.keepScreenOnPlayer,
            showSmallControls = backup.showSmallControls,
            // S5117: the login is restored, the password on this device is kept.
            defaultUser = backup.defaultUser,
            defaultPassword = current.defaultPassword,
            networkParallelism = backup.networkParallelism,
            cacheSizeMb = backup.cacheSizeMb,
            isCacheSizeUserModified = backup.isCacheSizeUserModified,
            enableBackgroundSync = backup.enableBackgroundSync,
            backgroundSyncIntervalHours = backup.backgroundSyncIntervalHours,
            smbEnabled = backup.smbEnabled,
            sftpEnabled = backup.sftpEnabled,
            ftpEnabled = backup.ftpEnabled,
            googleDriveEnabled = backup.googleDriveEnabled,
            oneDriveEnabled = backup.oneDriveEnabled,
            dropboxEnabled = backup.dropboxEnabled,
            allFiles = backup.allFiles,
            showHiddenFiles = backup.showHiddenFiles,
            showSubfoldersAsItems = backup.showSubfoldersAsItems,
            supportImages = backup.supportImages,
            imageSizeMin = backup.imageSizeMin,
            imageSizeMax = backup.imageSizeMax,
            loadFullSizeImages = backup.loadFullSizeImages,
            cropImagesToFullscreen = backup.cropImagesToFullscreen,
            supportGifs = backup.supportGifs,
            supportVideos = backup.supportVideos,
            videoSizeMin = backup.videoSizeMin,
            videoSizeMax = backup.videoSizeMax,
            supportAudio = backup.supportAudio,
            audioSizeMin = backup.audioSizeMin,
            audioSizeMax = backup.audioSizeMax,
            searchAudioCoversOnline = backup.searchAudioCoversOnline,
            searchAudioCoversOnlyOnWifi = backup.searchAudioCoversOnlyOnWifi,
            saveAudioMetadataLocally = backup.saveAudioMetadataLocally,
            enablePhotosDuringAudio = backup.enablePhotosDuringAudio,
            audioBackgroundPhotosResourceId = backup.audioBackgroundPhotosResourceId,
            enablePersistentAudioPlayback = backup.enablePersistentAudioPlayback,
            audioEmptyStateMode = backup.audioEmptyStateMode.gsonSafe(current.audioEmptyStateMode),
            supportText = backup.supportText,
            supportPdf = backup.supportPdf,
            supportEpub = backup.supportEpub,
            supportOfficeDocuments = backup.supportOfficeDocuments,
            showPdfThumbnails = backup.showPdfThumbnails,
            textSizeMax = backup.textSizeMax,
            showTextLineNumbers = backup.showTextLineNumbers,
            textReaderTheme = backup.textReaderTheme.gsonSafe(current.textReaderTheme),
            markdownRendered = backup.markdownRendered,
            syntaxHighlighting = backup.syntaxHighlighting,
            pdfScrollMode = backup.pdfScrollMode,
            pdfColorMode = backup.pdfColorMode.gsonSafe(current.pdfColorMode),
            epubLineHeight = backup.epubLineHeight,
            epubHorizontalMargin = backup.epubHorizontalMargin,
            enableTranslation = backup.enableTranslation,
            translationSourceLanguage = backup.translationSourceLanguage,
            ocrLanguage = backup.ocrLanguage.gsonSafe(""),
            translationTargetLanguage = backup.translationTargetLanguage,
            translationLensStyle = backup.translationLensStyle,
            enableOcr = backup.enableOcr,
            ocrDefaultFontSize = backup.ocrDefaultFontSize.gsonSafe(current.ocrDefaultFontSize),
            ocrDefaultFontFamily = backup.ocrDefaultFontFamily.gsonSafe(current.ocrDefaultFontFamily),
            ocrEngineType = backup.ocrEngineType.gsonSafe(current.ocrEngineType),
            paddleOcrModel = backup.paddleOcrModel.gsonSafe(current.paddleOcrModel),
            defaultSortMode = safeParseSortMode(backup.defaultSortMode.gsonSafe(current.defaultSortMode.name)),
            slideshowInterval = backup.slideshowInterval,
            enableSlideshowBackgroundMusic = backup.enableSlideshowBackgroundMusic,
            playToEndInSlideshow = backup.playToEndInSlideshow,
            skipVideosInSlideshow = backup.skipVideosInSlideshow,
            allowRename = backup.allowRename,
            allowDelete = backup.allowDelete,
            useTrash = backup.useTrash,
            enableFileDoOperations = backup.enableFileDoOperations,
            confirmDelete = backup.confirmDelete,
            confirmMove = backup.confirmMove,
            defaultGridMode = backup.defaultGridMode,
            hideGridActionButtons = backup.hideGridActionButtons,
            fileOpsInOverflowMenu = backup.fileOpsInOverflowMenu,
            fileOpsOverflowMenuHintShown = backup.fileOpsOverflowMenuHintShown,
            hideSystemUiInFullscreen = backup.hideSystemUiInFullscreen,
            defaultIconSize = backup.defaultIconSize,
            defaultShowCommandPanel = backup.defaultShowCommandPanel,
            openVideoInFullscreen = backup.openVideoInFullscreen,
            showDetailedErrors = backup.showDetailedErrors,
            showPlayerHintOnFirstRun = backup.showPlayerHintOnFirstRun,
            alwaysShowTouchZonesOverlay = backup.alwaysShowTouchZonesOverlay,
            nineZoneGridEnabled = backup.nineZoneGridEnabled,
            showVideoThumbnails = backup.showVideoThumbnails,
            enablePlayerWarmup = backup.enablePlayerWarmup,
            rendererMigrationEnabled = backup.rendererMigrationEnabled,
            enableSafeMode = backup.enableSafeMode,
            enableScheduledOperations = backup.enableScheduledOperations,
            enableCopying = backup.enableCopying,
            goToNextAfterCopy = backup.goToNextAfterCopy,
            overwriteOnCopy = backup.overwriteOnCopy,
            enableMoving = backup.enableMoving,
            overwriteOnMove = backup.overwriteOnMove,
            enableUndo = backup.enableUndo,
            maxRecipients = backup.maxRecipients,
            disableCameraCapture = backup.disableCameraCapture,
            skipCameraFilenameDialog = backup.skipCameraFilenameDialog,
            cameraCaptureOpenForEditing = backup.cameraCaptureOpenForEditing,
            cameraCaptureCopyToClipboard = backup.cameraCaptureCopyToClipboard,
            copyPanelCollapsed = backup.copyPanelCollapsed,
            movePanelCollapsed = backup.movePanelCollapsed,
            resourceTypeTabCollapsed = backup.resourceTypeTabCollapsed,
            enablePictureInPicture = backup.enablePictureInPicture,
            defaultRememberFileList = backup.defaultRememberFileList,
            dynamicBackgroundExtension = backup.dynamicBackgroundExtension,
            letterboxHalo = LetterboxHaloSettings(
                enabled = backup.letterboxHaloEnabled,
                growth = backup.letterboxHaloGrowth,
                speed = LetterboxFillMath.normalizeSpeed(backup.letterboxHaloSpeed),
            ),
            enableThumbnailPreload = backup.enableThumbnailPreload,
            thumbnailPreloadWifiOnly = backup.thumbnailPreloadWifiOnly,
            videoSnapshotResourceId = backup.videoSnapshotResourceId,
            videoSnapshotFormat = backup.videoSnapshotFormat,
            videoFrameCopyToClipboard = backup.videoFrameCopyToClipboard,
            // S0003: null in older backups -> keep current setting (don't reset master toggle)
            linkAutoDownloadEnabled = backup.linkAutoDownloadEnabled.orCurrent(current.linkAutoDownloadEnabled),
            linkAutoDownloadResourceId = backup.linkAutoDownloadResourceId,
            linkDownloadWithoutAsking = backup.linkDownloadWithoutAsking.orCurrent(current.linkDownloadWithoutAsking),
            linkDownloadSuppressSuccessNotification = backup.linkDownloadSuppressSuccessNotification
                .orCurrent(current.linkDownloadSuppressSuccessNotification),
            // S1346: see resolveOpenInPlayer KDoc - pre-v6 backups cannot be trusted here.
            linkAutoDownloadOpenInPlayer = resolveOpenInPlayer(
                backup.linkAutoDownloadOpenInPlayer,
                current.linkAutoDownloadOpenInPlayer,
                payloadVersion
            ),
            // S0116: null in older backups -> preserve current setting
            linkDownloadMaxResolution = backup.linkDownloadMaxResolution.orCurrent(current.linkDownloadMaxResolution),
            linkDownloadAudioOnly = backup.linkDownloadAudioOnly.orCurrent(current.linkDownloadAudioOnly),
            linkDownloadLoginWallHeuristicEnabled = backup.linkDownloadLoginWallHeuristicEnabled
                .orCurrent(current.linkDownloadLoginWallHeuristicEnabled),
            // null in older backup files → preserve current setting
            vrAutoImmersive = backup.vrAutoImmersive ?: current.vrAutoImmersive,
            // null in older backup files → preserve current setting (don't force to false on restore)
            disable3dVr = backup.disable3dVr ?: current.disable3dVr,
            // S0326: null in older backup files → preserve current setting
            stereoAutoDetectEnabled = backup.stereoAutoDetectEnabled ?: current.stereoAutoDetectEnabled,
            stereoTrustFilename = backup.stereoTrustFilename ?: current.stereoTrustFilename,
            stereoTrustMetadata = backup.stereoTrustMetadata ?: current.stereoTrustMetadata,
            stereoTrustAspectRatio = backup.stereoTrustAspectRatio ?: current.stereoTrustAspectRatio,
            stereoAmbiguityBestGuess = backup.stereoAmbiguityBestGuess ?: current.stereoAmbiguityBestGuess,
            stereoDefaultLayout = backup.stereoDefaultLayout
                ?.let { StereoMode.fromKey(it) }
                ?.takeIf { it != StereoMode.AUTO && it != StereoMode.UNKNOWN }
                ?: current.stereoDefaultLayout,
            stereoDefaultProjection = backup.stereoDefaultProjection
                ?.let { StereoMode.fromKey(it) }
                ?.takeIf { it != StereoMode.AUTO && it != StereoMode.UNKNOWN }
                ?: current.stereoDefaultProjection,
            launcher = restoreLauncherSettings(backup, current),
            programs = current.programs.copy(
                embeddedGameEnabled = backup.embeddedGameEnabled,
                frontFlashlightEnabled = backup.frontFlashlightEnabled,
                frontFlashlightColor = backup.frontFlashlightColor,
                waterFlashlightEnabled = backup.waterFlashlightEnabled,
                enableFavorites = backup.enableFavorites,
            ),
        )
        // S2648: the eight grouped blocks apply on top of the flat copy above. A group the file does not
        // carry leaves its settings untouched, which is what lets a backup written before these groups
        // existed restore without resetting any of the 124 settings it never held.
        return BackupSettingsGroupMapper.applyGroups(flatRestored, backup)
    }

    /**
     * S2632: split out of [toAppSettings] so that function stays under the cyclomatic-complexity ceiling -
     * adding two more null-coalescing restores pushed it to 21 against a limit of 20. The mapping itself is
     * unchanged by the move; only its address is.
     */
    private fun restoreLauncherSettings(backup: BackupSettings, current: AppSettings): LauncherSettings {
        return current.launcher.copy(
            densityFactor = backup.launcherDensityFactor,
            taskbarPlacement = backup.launcherTaskbarPlacement.gsonSafe(current.launcherTaskbarPlacement),
            taskbarShowRecents = backup.launcherTaskbarShowRecents,
            taskbarShowPinned = backup.launcherTaskbarShowPinned,
            taskbarShowTray = backup.launcherTaskbarShowTray,
            replaceSystemStatusArea = backup.launcherReplaceSystemStatusArea,
            topStatusStripMode = backup.launcherTopStatusStripMode,
            foreignNotificationsEnabled = backup.launcherForeignNotificationsEnabled,
            trayShowClock = backup.launcherTrayShowClock,
            trayShowBluetooth = backup.launcherTrayShowBluetooth,
            trayShowTethering = backup.launcherTrayShowTethering,
            trayShowSim1 = backup.launcherTrayShowSim1,
            trayShowSim2 = backup.launcherTrayShowSim2,
            trayShowNetwork = backup.launcherTrayShowNetwork,
            trayShowBattery = backup.launcherTrayShowBattery,
            rotationHintShown = backup.launcherRotationHintShown,
            desktopLocked = backup.launcherDesktopLocked,
            // null in older backup files → preserve current setting, so the gesture stays enabled by default
            desktopDoubleTapLockEnabled = backup.launcherDesktopDoubleTapLockEnabled
                ?: current.launcherDesktopDoubleTapLockEnabled,
            wallpaperMode = backup.launcherWallpaperMode.gsonSafe(current.launcherWallpaperMode),
            wallpaperImagePath = backup.launcherWallpaperImagePath.gsonSafe(current.launcherWallpaperImagePath),
            wallpaperCameraId = backup.launcherWallpaperCameraId.gsonSafe(current.launcherWallpaperCameraId),
            allAppsSortOrder = backup.allAppsSortOrder.gsonSafe(current.allAppsSortOrder),
            allAppsSortDescending = backup.allAppsSortDescending,
            screenBlackoutTimeoutSeconds = backup.launcherScreenBlackoutTimeoutSeconds,
            screenBlackoutTimeoutOnChargeSeconds = backup.launcherScreenBlackoutTimeoutOnChargeSeconds,
            // null in a backup written before S2632 - preserve what the device already has.
            trayShowSpeed = backup.launcherTrayShowSpeed ?: current.launcherTrayShowSpeed,
            animationPalette = backup.launcherAnimationPalette ?: current.launcherAnimationPalette,
        )
    }

    fun toMediaResource(backup: BackupResource): MediaResource {
        return MediaResource(
            name = backup.name.gsonSafe(""),
            path = backup.path.gsonSafe(""),
            type = safeParseResourceType(backup.type.gsonSafe("LOCAL")),
            cloudProvider = backup.cloudProvider?.let { safeParseCloudProvider(it) },
            cloudFolderId = backup.cloudFolderId,
            accountId = backup.accountId,
            credentialsId = backup.credentialsId,
            displayMode = safeParseDisplayMode(backup.displayMode.gsonSafe("LIST")),
            sortMode = safeParseSortMode(backup.sortMode.gsonSafe("NAME_ASC")),
            displayOrder = backup.displayOrder,
            isDestination = backup.isDestination,
            destinationColor = backup.destinationColor,
            destinationOrder = backup.destinationOrder,
            isWritable = backup.isWritable,
            isReadOnly = backup.isReadOnly,
            isAvailable = false, // Mark as unavailable until verified
            scanSubdirectories = backup.scanSubdirectories,
            disableThumbnails = backup.disableThumbnails,
            allFiles = backup.allFiles,
            showHiddenFiles = backup.showHiddenFiles,
            showSubfoldersAsItems = backup.showSubfoldersAsItems,
            supportedMediaTypes = backup.supportedMediaTypes.gsonSafeList()
                .mapNotNull { safeParseMediaType(it) }
                .toSet(),
            profile = safeParseResourceProfile(backup.profile.gsonSafe("NONE")),
            accessPin = null,
            readSpeedMbps = backup.readSpeedMbps,
            writeSpeedMbps = backup.writeSpeedMbps,
            recommendedThreads = backup.recommendedThreads,
            slideshowInterval = backup.slideshowInterval,
            rememberFileList = backup.rememberFileList,
            comment = backup.comment,
            showCommandPanel = backup.showCommandPanel,
            hostKeyFingerprint = backup.hostKeyFingerprint,
            altAccessPaths = backup.altAccessPaths.orEmpty()
                .filter { it.host.isNotBlank() && it.port > 0 }
                .map { HostPort(it.host, it.port) },
            exchangeAccount = backup.exchangeAccount,
            exchangeResourceId = backup.exchangeResourceId,
            exchangeDeviceName = backup.exchangeDeviceName,
            // S5117: the PIN of an older copy is never read; its presence alone keeps the source locked.
            pinRequired = backup.pinRequired == true || !backup.accessPin.isNullOrBlank()
        )
    }

    // Guards against Gson bypassing Kotlin non-null guarantees when fields are absent
    // in older backup JSON. Gson uses reflection and can set non-nullable fields to null.
    // Using `as?` triggers a null-returning cast rather than a Kotlin smart-cast no-op.
    private fun String.gsonSafe(fallback: String): String = (this as? String) ?: fallback
    private fun <T> List<T>.gsonSafeList(): List<T> = (this as? List<T>) ?: emptyList()
    private fun <T> T?.orCurrent(current: T): T = this ?: current

    // Safe enum parsers - fall back to defaults for forward compatibility
    private fun safeParseSortMode(value: String): com.sza.fastmediasorter.domain.model.SortMode {
        return try {
            com.sza.fastmediasorter.domain.model.SortMode.valueOf(value)
        } catch (_: Exception) { com.sza.fastmediasorter.domain.model.SortMode.NAME_ASC }
    }
    private fun safeParseResourceType(value: String): com.sza.fastmediasorter.domain.model.ResourceType {
        return try {
            com.sza.fastmediasorter.domain.model.ResourceType.valueOf(value)
        } catch (_: Exception) { com.sza.fastmediasorter.domain.model.ResourceType.LOCAL }
    }
    private fun safeParseCloudProvider(value: String): com.sza.fastmediasorter.data.cloud.CloudProvider {
        return try {
            com.sza.fastmediasorter.data.cloud.CloudProvider.valueOf(value)
        } catch (_: Exception) { com.sza.fastmediasorter.data.cloud.CloudProvider.GOOGLE_DRIVE }
    }
    private fun safeParseDisplayMode(value: String): com.sza.fastmediasorter.domain.model.DisplayMode {
        return try {
            com.sza.fastmediasorter.domain.model.DisplayMode.valueOf(value)
        } catch (_: Exception) { com.sza.fastmediasorter.domain.model.DisplayMode.LIST }
    }
    private fun safeParseMediaType(value: String): MediaType? {
        return try { MediaType.valueOf(value) } catch (_: Exception) { null }
    }
    private fun safeParseResourceProfile(value: String): com.sza.fastmediasorter.domain.model.ResourceProfile {
        return try {
            com.sza.fastmediasorter.domain.model.ResourceProfile.valueOf(value)
        } catch (_: Exception) { com.sza.fastmediasorter.domain.model.ResourceProfile.NONE }
    }

    // S5117: a credential travels without its password and key; the restore keeps the ones already stored.
    fun toBackupNetworkCredential(entity: NetworkCredentialsEntity): BackupNetworkCredential {
        return BackupNetworkCredential(
            credentialId = entity.credentialId,
            type = entity.type,
            server = entity.server,
            port = entity.port,
            username = entity.username,
            domain = entity.domain,
            shareName = entity.shareName,
            accountId = entity.accountId
        )
    }

    fun toNetworkCredentialsEntity(backup: BackupNetworkCredential): NetworkCredentialsEntity {
        return NetworkCredentialsEntity.create(
            credentialId = backup.credentialId.gsonSafe("").ifBlank { java.util.UUID.randomUUID().toString() },
            type = backup.type.gsonSafe("SMB"),
            server = backup.server.gsonSafe(""),
            port = backup.port,
            username = backup.username.gsonSafe(""),
            plaintextPassword = "",
            domain = backup.domain.gsonSafe(""),
            shareName = backup.shareName?.takeIf { it.isNotBlank() },
            sshPrivateKey = null,
            accountId = backup.accountId.gsonSafe("")
        )
    }

    // S1740: Launcher cell mapping (desktop shortcuts, gadgets, section headers).
    fun toBackupLauncherCell(entity: LauncherCellEntity): BackupLauncherCell {
        return BackupLauncherCell(
            orientation = entity.orientation,
            rowIndex = entity.rowIndex,
            colIndex = entity.colIndex,
            spanW = entity.spanW,
            spanH = entity.spanH,
            kind = entity.kind,
            target = entity.target,
            labelOverride = entity.labelOverride,
            addedAt = entity.addedAt,
            origin = entity.origin,
        )
    }

    fun toLauncherCellEntity(backup: BackupLauncherCell): LauncherCellEntity {
        return LauncherCellEntity(
            id = 0L,
            orientation = backup.orientation.gsonSafe("PORTRAIT"),
            rowIndex = backup.rowIndex,
            colIndex = backup.colIndex,
            spanW = backup.spanW,
            spanH = backup.spanH,
            kind = backup.kind.gsonSafe("SHORTCUT"),
            target = backup.target.gsonSafe(""),
            labelOverride = backup.labelOverride,
            addedAt = backup.addedAt,
            origin = backup.origin.gsonSafe("USER"),
        )
    }

    fun toBackupLauncherRecents(
        journal: List<LauncherJournalEntity>,
        stats: List<LauncherLaunchStatsEntity>
    ): List<BackupLauncherRecent> {
        val statsByTarget = stats.associateBy { it.target }
        return journal.map { row ->
            BackupLauncherRecent(
                target = row.target,
                lastLaunchedAt = row.launchedAt,
                launchCount = statsByTarget[row.target]?.launchCount ?: 0
            )
        }
    }

    /**
     * S3836: what a restore writes for launcher recents. Local rows are never lost: a journal row is
     * written only where the backup is newer, and each counter keeps the larger of the two sides, so a
     * restore onto a device that kept launching since the export does not roll it back.
     */
    fun mergeLauncherRecents(
        backup: List<BackupLauncherRecent>,
        localJournal: List<LauncherJournalEntity>,
        localStats: List<LauncherLaunchStatsEntity>
    ): LauncherRecentsMerge {
        val journalByTarget = localJournal.associateBy { it.target }
        val statsByTarget = localStats.associateBy { it.target }
        val valid = backup.filter { it.target.isNotBlank() }
        val journal = valid
            .filter { entry ->
                (journalByTarget[entry.target]?.launchedAt ?: Long.MIN_VALUE) < entry.lastLaunchedAt
            }
            .map { LauncherJournalEntity(target = it.target, launchedAt = it.lastLaunchedAt) }
        val stats = valid.mapNotNull { entry ->
            val local = statsByTarget[entry.target]
            val merged = LauncherLaunchStatsEntity(
                target = entry.target,
                launchCount = maxOf(entry.launchCount, local?.launchCount ?: 0),
                lastLaunchedAt = maxOf(entry.lastLaunchedAt, local?.lastLaunchedAt ?: 0L)
            )
            merged.takeIf { it != local }
        }
        return LauncherRecentsMerge(journal, stats)
    }

    fun toBackupFavorites(
        favorites: List<FavoritesEntity>,
        resourceLookup: Map<Long, MediaResource>
    ): List<BackupFavorite> {
        return favorites.map { entity ->
            val resource = resourceLookup[entity.resourceId]
            BackupFavorite(
                uri = entity.uri,
                resourceName = resource?.name ?: "",
                resourcePath = resource?.path ?: "",
                displayName = entity.displayName,
                mediaType = entity.mediaType,
                size = entity.size,
                lastKnownPath = entity.lastKnownPath,
                dateModified = entity.dateModified,
                addedTimestamp = entity.addedTimestamp
            )
        }
    }

    fun toFavoritesEntity(
        backup: BackupFavorite,
        resolvedResourceId: Long
    ): FavoritesEntity {
        return FavoritesEntity(
            uri = backup.uri,
            resourceId = resolvedResourceId,
            displayName = backup.displayName,
            mediaType = backup.mediaType,
            size = backup.size,
            lastKnownPath = backup.lastKnownPath,
            dateModified = backup.dateModified,
            addedTimestamp = backup.addedTimestamp
        )
    }
}
