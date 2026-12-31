package com.sza.fastmediasorter.domain.usecase

import android.content.Context
import android.os.Build
import android.os.Environment
import androidx.room.withTransaction
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.util.LocaleHelper
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.cloud.CloudProvider
import com.sza.fastmediasorter.data.local.db.AppDatabase
import com.sza.fastmediasorter.data.repository.settings.TextRecognitionSettingsStore
import com.sza.fastmediasorter.domain.files.SettingsBackupFileLocator
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.DisplayMode
import com.sza.fastmediasorter.domain.model.FileTypeFlags
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.ScheduledOpType
import com.sza.fastmediasorter.domain.model.ScheduledOperation
import com.sza.fastmediasorter.domain.model.SettingsBackupDocument
import com.sza.fastmediasorter.domain.model.SettingsRestoreMode
import com.sza.fastmediasorter.domain.model.SettingsRestorePreview
import com.sza.fastmediasorter.domain.model.SortMode
import com.sza.fastmediasorter.domain.model.TimeFilter
import com.sza.fastmediasorter.domain.model.programs.ProgramsSettings
import com.sza.fastmediasorter.domain.repository.RawSettingsRepository
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.ScheduledOperationRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.worker.WorkManagerScheduler
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import timber.log.Timber
import java.io.FileNotFoundException
import java.io.InputStream
import javax.inject.Inject

/**
 * UseCase for importing all app settings and resources from XML file
 * File location: Downloads/FastMediaSorter_export.xml
 */
// The legacy XML path writes every section itself, so it holds one collaborator per section plus the
// dispatcher its blocking reads run on; a holder object would hide the Hilt wiring without reducing it.
@Suppress("LongParameterList")
class ImportSettingsUseCase @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val appDatabase: AppDatabase,
    private val settingsRepository: SettingsRepository,
    private val rawSettingsRepository: RawSettingsRepository,
    private val resourceRepository: ResourceRepository,
    private val credentialsRepository: com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository,
    private val scheduledOperationRepository: ScheduledOperationRepository,
    private val workManagerScheduler: WorkManagerScheduler,
    private val applyBackupPayloadUseCase: ApplyBackupPayloadUseCase,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher
) {
    /**
     * S2631: an export written before Office support existed carries no `supportOfficeDocuments` tag, so
     * the flag is inferred from the document tags that are there - a file that deliberately turned every
     * document type off must not come back with Office on. Only when the export names none of the three
     * is there nothing to infer from, and the fresh-install default applies; that last branch is the fix,
     * since the literal `false` it replaces disagreed with [AppSettings].
     */
    private fun legacyOfficeSupport(data: Map<String, String>): Boolean {
        val documentTags = listOfNotNull(data["supportText"], data["supportPdf"], data["supportEpub"])
        if (documentTags.isEmpty()) {
            return AppSettings.DEFAULTS.supportOfficeDocuments
        }
        return documentTags.any { it.toBoolean() }
    }

    /** A backup that was read and checked and is ready to apply; [preview] is null for the legacy XML format. */
    class PreparedImport internal constructor(
        val preview: SettingsRestorePreview?,
        internal val document: SettingsBackupDocument?,
        internal val legacyXml: String
    )

    /** Imports the backup at [exportUri], or the one found in Downloads, replacing the current settings. */
    suspend operator fun invoke(exportUri: String? = null): Result<Unit> =
        prepare(
            exportUri
        ).fold(onSuccess = { apply(it, SettingsRestoreMode.REPLACE) }, onFailure = { Result.failure(it) })

    suspend fun hasPreviousSettings(): Boolean = rawSettingsRepository.hasSavedSnapshot()

    /** Saves the settings a partial reset is about to change; throws when they cannot be saved. */
    suspend fun savePreviousSettings() {
        rawSettingsRepository.saveSnapshot()
    }

    /** Returns the settings held before the last restore or reset. */
    suspend fun restorePreviousSettings(): Result<Unit> = try {
        check(rawSettingsRepository.swapWithSavedSnapshot()) { "No saved settings to return to" }
        Result.success(Unit)
    } catch (e: Exception) {
        e.rethrowIfCancellation()
        Timber.e(e, "Failed to return the previous settings")
        Result.failure(e)
    }

    /**
     * Reads and checks a backup without changing anything.
     * @param exportUri Optional content URI from a previous export. If provided, uses it directly.
     *                  If null, attempts to find file by name in Downloads folder.
     */
    suspend fun prepare(exportUri: String? = null): Result<PreparedImport> = withContext(ioDispatcher) {
        // S0727: blocking IO (MediaStore query, stream reads) runs on the caller's dispatcher
        // (Main.immediate from the settings fragment) without this wrapper.
        try {
            val importText = openImport(exportUri).use(BackupPayloadReader::readText)
            // S0406/S5207: read once, then dispatch explicitly: XML (<) or strict JSON envelope/legacy payload.
            val trimmedText = importText.trimStart('\uFEFF', ' ', '\n', '\r', '\t')
            val document = if (trimmedText.startsWith("<")) {
                null
            } else {
                BackupPayloadReader.parseDocument(trimmedText)
            }
            Result.success(
                PreparedImport(
                    preview = document?.let { applyBackupPayloadUseCase.preview(it) },
                    document = document,
                    legacyXml = if (document == null) importText else ""
                )
            )
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "Failed to read the settings backup")
            Result.failure(e)
        }
    }

    suspend fun apply(prepared: PreparedImport, mode: SettingsRestoreMode): Result<Unit> {
        val document = prepared.document ?: return importFromXml(prepared.legacyXml)
        return try {
            applyBackupPayloadUseCase(document, mode)
            val formatInfo = when (document) {
                is SettingsBackupDocument.SharedEnvelope ->
                    "sza-settings-backup ${document.envelope.versionMajor}.${document.envelope.versionMinor}"
                is SettingsBackupDocument.LegacyNative -> "legacy v${document.payload.version}"
            }
            Timber.i("Settings imported from JSON backup (%s), mode %s", formatInfo, mode)
            Result.success(Unit)
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "Failed to import JSON backup")
            Result.failure(e)
        }
    }

    private fun openImport(exportUri: String?): InputStream {
        val inputStream = if (exportUri != null && exportUri.startsWith("content://")) {
            // Use provided URI directly (from recent export)
            try {
                context.contentResolver.openInputStream(android.net.Uri.parse(exportUri))
            } catch (e: Exception) {
                Timber.e(e, "ImportSettings: Failed to open provided URI: $exportUri")
                null
            }
        } else {
            // Auto lookup: prefer the unified JSON backup, fall back to legacy XML.
            SettingsBackupFileLocator(context).open()
        }
        return inputStream ?: throw FileNotFoundException(missingFileMessage())
    }

    private fun missingFileMessage(): String {
        val downloadsPath = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "MediaStore Downloads collection"
        } else {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).absolutePath
        }
        return """File not found: FastMediaSorter_backup.json (or legacy FastMediaSorter_export.xml)
            |Searched in: $downloadsPath
            |Android version: ${Build.VERSION.SDK_INT} (${Build.VERSION.RELEASE})
            |Please ensure the file exists in your Downloads folder
        """.trimMargin()
    }

    // One branch per section and one assignment per field of the legacy format, which no longer grows.
    @Suppress("LongMethod", "CyclomaticComplexMethod")
    private suspend fun importFromXml(importText: String): Result<Unit> = withContext(ioDispatcher) {
        try {
            // Legacy XML path (back-compat) - parse from the text already read.
            java.io.ByteArrayInputStream(importText.toByteArray(Charsets.UTF_8)).use { stream ->
                // Parse XML
                val factory = XmlPullParserFactory.newInstance()
                val parser = factory.newPullParser()
                parser.setInput(stream, "UTF-8")

                var settings: AppSettings? = null
                // S2571: the language is not part of AppSettings any more - LocaleHelper owns it - so it
                // travels beside the snapshot and is applied last, after every section is written.
                var importedLanguage: String? = null
                val resources = mutableListOf<MediaResource>()
                val credentials = mutableListOf<com.sza.fastmediasorter.data.local.db.NetworkCredentialsEntity>()
                val scheduledOps = mutableListOf<MutableMap<String, String>>()
                var backupVersion = 0 // parsed from root element attribute

                var eventType = parser.eventType
                var currentSection: String? = null
                var currentResource: MutableMap<String, String>? = null
                var currentTag: String? = null

                while (eventType != XmlPullParser.END_DOCUMENT) {
                    when (eventType) {
                        XmlPullParser.START_TAG -> {
                            val tagName = parser.name
                            when (tagName) {
                                "FastMediaSorterBackup" -> {
                                    val versionAttr = parser.getAttributeValue(null, "version")
                                    backupVersion = versionAttr?.substringBefore(".")?.toIntOrNull() ?: 0
                                }
                                "Settings" -> currentSection = "Settings"
                                "NetworkCredentials" -> currentSection = "NetworkCredentials"
                                "Credential" -> currentResource = mutableMapOf()
                                "Resources" -> currentSection = "Resources"
                                "Resource" -> currentResource = mutableMapOf()
                                "ScheduledOperations" -> {
                                    if (backupVersion >= 3) currentSection = "ScheduledOperations"
                                }
                                "ScheduledOperation" -> {
                                    if (currentSection == "ScheduledOperations") currentResource = mutableMapOf()
                                }
                                else -> currentTag = tagName
                            }
                        }
                        XmlPullParser.TEXT -> {
                            val text = parser.text.trim()
                            if (text.isNotEmpty() && currentTag != null) {
                                when (currentSection) {
                                    "Settings" -> {
                                        // Store for later processing
                                        if (currentResource == null) {
                                            currentResource = mutableMapOf()
                                        }
                                        currentResource[currentTag] = text
                                    }
                                    "NetworkCredentials" -> {
                                        currentResource?.set(currentTag, text)
                                    }
                                    "Resources" -> {
                                        currentResource?.set(currentTag, text)
                                    }
                                    "ScheduledOperations" -> {
                                        currentResource?.set(currentTag, text)
                                    }
                                }
                            }
                        }
                        XmlPullParser.END_TAG -> {
                            val tagName = parser.name
                            when (tagName) {
                                "Settings" -> {
                                    // Build AppSettings from collected data
                                    currentResource?.let { data ->
                                        importedLanguage = data["language"]
                                        settings = AppSettings(
                                            isResourceGridMode = data["isResourceGridMode"]?.toBoolean() ?: false,
                                            resourceGridCellSize = com.sza.fastmediasorter.domain.model
                                                .ResourceGridCellSize.fromName(data["resourceGridCellSize"]),

                                            preventSleep = data["preventSleep"]?.toBoolean() ?: true,
                                            showSmallControls = data["showSmallControls"]?.toBoolean() ?: false,
                                            defaultUser = data["defaultUser"] ?: "",
                                            networkParallelism = data["networkParallelism"]?.toInt() ?: 4,
                                            cacheSizeMb = data["cacheSizeMb"]?.toInt() ?: 2048,
                                            isCacheSizeUserModified = data["isCacheSizeUserModified"]?.toBoolean()
                                                ?: false,
                                            // S2631: a tag missing from a pre-S0406 export must fall back to
                                            // the value a fresh install uses, so the fallbacks below read
                                            // AppSettings.DEFAULTS instead of restating a literal that drifts.
                                            enableBackgroundSync = data["enableBackgroundSync"]?.toBoolean()
                                                ?: AppSettings.DEFAULTS.enableBackgroundSync,
                                            backgroundSyncIntervalHours = data["backgroundSyncIntervalHours"]?.toInt()
                                                ?: 4,

                                            allFiles = data["allFiles"]?.toBoolean() ?: false,
                                            showHiddenFiles = data["showHiddenFiles"]?.toBoolean() ?: false,
                                            showSubfoldersAsItems = data["showSubfoldersAsItems"]?.toBoolean() ?: false,

                                            supportImages = data["supportImages"]?.toBoolean() ?: true,
                                            imageSizeMin = data["imageSizeMin"]?.toLong() ?: 1024L,
                                            imageSizeMax = data["imageSizeMax"]?.toLong() ?: 10485760L,
                                            loadFullSizeImages = data["loadFullSizeImages"]?.toBoolean()
                                                ?: AppSettings.DEFAULTS.loadFullSizeImages,
                                            supportGifs = data["supportGifs"]?.toBoolean() ?: true,
                                            supportVideos = data["supportVideos"]?.toBoolean() ?: true,
                                            videoSizeMin = data["videoSizeMin"]?.toLong()
                                                ?: AppSettings.DEFAULT_VIDEO_SIZE_MIN,
                                            videoSizeMax = data["videoSizeMax"]?.toLong() ?: 107374182400L,
                                            supportAudio = data["supportAudio"]?.toBoolean() ?: true,
                                            audioSizeMin = data["audioSizeMin"]?.toLong()
                                                ?: AppSettings.DEFAULTS.audioSizeMin,
                                            audioSizeMax = data["audioSizeMax"]?.toLong()
                                                ?: AppSettings.DEFAULTS.audioSizeMax,
                                            searchAudioCoversOnline = data["searchAudioCoversOnline"]?.toBoolean()
                                                ?: false,
                                            searchAudioCoversOnlyOnWifi = data["searchAudioCoversOnlyOnWifi"]?.toBoolean() ?: true,
                                            saveAudioMetadataLocally = data["saveAudioMetadataLocally"]?.toBoolean() ?: true,
                                            enablePhotosDuringAudio = data["enablePhotosDuringAudio"]?.toBoolean()
                                                ?: false,
                                            audioBackgroundPhotosResourceId = data["audioBackgroundPhotosResourceId"],

                                            // Document support
                                            supportText = data["supportText"]?.toBoolean()
                                                ?: AppSettings.DEFAULTS.supportText,
                                            supportPdf = data["supportPdf"]?.toBoolean()
                                                ?: AppSettings.DEFAULTS.supportPdf,
                                            supportEpub = data["supportEpub"]?.toBoolean()
                                                ?: AppSettings.DEFAULTS.supportEpub,
                                            supportOfficeDocuments = data["supportOfficeDocuments"]?.toBoolean()
                                                ?: legacyOfficeSupport(data),
                                            showPdfThumbnails = data["showPdfThumbnails"]?.toBoolean() ?: false,
                                            textSizeMax = data["textSizeMax"]?.toLong() ?: 104857600L,
                                            showTextLineNumbers = data["showTextLineNumbers"]?.toBoolean() ?: false,

                                            // Translation
                                            enableTranslation = data["enableTranslation"]?.toBoolean() ?: false,
                                            translationSourceLanguage = data["translationSourceLanguage"] ?: "auto",
                                            ocrLanguage = data["ocrLanguage"] ?: "",
                                            translationTargetLanguage = data["translationTargetLanguage"] ?: "ru",
                                            translationLensStyle = data["translationLensStyle"]?.toBoolean()
                                                ?: AppSettings.DEFAULTS.translationLensStyle,
                                            enableOcr = data["enableOcr"]?.toBoolean() ?: false,
                                            ocrDefaultFontSize = data["ocrDefaultFontSize"] ?: "AUTO",
                                            ocrDefaultFontFamily = data["ocrDefaultFontFamily"] ?: "DEFAULT",
                                            // S1703: a backup can carry the withdrawn engine long after the
                                            // code that understood it is gone - normalise on the way in.
                                            ocrEngineType = TextRecognitionSettingsStore
                                                .normaliseEngine(data["ocrEngineType"]),
                                            paddleOcrModel = data["paddleOcrModel"] ?: "CYRILLIC",

                                            defaultSortMode = SortMode.valueOf(data["defaultSortMode"] ?: "NAME_ASC"),
                                            slideshowInterval = data["slideshowInterval"]?.toInt() ?: 10,
                                            enableSlideshowBackgroundMusic = data["enableSlideshowBackgroundMusic"]?.toBoolean() ?: false,
                                            slideshowMusicResourceId = data["slideshowMusicResourceId"]?.toLongOrNull(),

                                            playToEndInSlideshow = data["playToEndInSlideshow"]?.toBoolean()
                                                ?: AppSettings.DEFAULTS.playToEndInSlideshow,
                                            skipVideosInSlideshow = data["skipVideosInSlideshow"]?.toBoolean()
                                                ?: AppSettings.DEFAULTS.skipVideosInSlideshow,
                                            allowRename = data["allowRename"]?.toBoolean() ?: true,
                                            allowDelete = data["allowDelete"]?.toBoolean() ?: true,
                                            useTrash = data["useTrash"]?.toBoolean()
                                                ?: AppSettings.DEFAULTS.useTrash,
                                            confirmDelete = data["confirmDelete"]?.toBoolean() ?: true,
                                            defaultGridMode = data["defaultGridMode"]?.toBoolean() ?: false,
                                            hideGridActionButtons = data["hideGridActionButtons"]?.toBoolean()
                                                ?: AppSettings.DEFAULTS.hideGridActionButtons,
                                            fileOpsInOverflowMenu = data["fileOpsInOverflowMenu"]?.toBoolean() ?: true,
                                            fileOpsOverflowMenuHintShown = data["fileOpsOverflowMenuHintShown"]?.toBoolean() ?: false,
                                            defaultIconSize = data["defaultIconSize"]?.toInt() ?: 96,
                                            defaultShowCommandPanel = data["defaultShowCommandPanel"]?.toBoolean()
                                                ?: true,
                                            openVideoInFullscreen = data["openVideoInFullscreen"]?.toBoolean() ?: true,
                                            showDetailedErrors = data["showDetailedErrors"]?.toBoolean() ?: false,
                                            showPlayerHintOnFirstRun = data["showPlayerHintOnFirstRun"]?.toBoolean() ?: true,
                                            alwaysShowTouchZonesOverlay = data["alwaysShowTouchZonesOverlay"]?.toBoolean() ?: false,
                                            nineZoneGridEnabled = data["nineZoneGridEnabled"]?.toBoolean()
                                                ?: AppSettings.DEFAULTS.nineZoneGridEnabled,
                                            showVideoThumbnails = data["showVideoThumbnails"]?.toBoolean()
                                                ?: AppSettings.DEFAULTS.showVideoThumbnails,
                                            enablePlayerWarmup = data["enablePlayerWarmup"]?.toBoolean() ?: false,
                                            rendererMigrationEnabled = data["rendererMigrationEnabled"]?.toBoolean() ?: false,
                                            enableSafeMode = data["enableSafeMode"]?.toBoolean() ?: true,
                                            disableCameraCapture = data["disableCameraCapture"]?.toBoolean() ?: false,
                                            skipCameraFilenameDialog = data["skipCameraFilenameDialog"]?.toBoolean() ?: false,
                                            cameraCaptureOpenForEditing = data["cameraCaptureOpenForEditing"]?.toBoolean() ?: false,
                                            cameraCaptureCopyToClipboard = data["cameraCaptureCopyToClipboard"]?.toBoolean() ?: false,
                                            enableScheduledOperations = data["enableScheduledOperations"]?.toBoolean() ?: true,
                                            enableCopying = data["enableCopying"]?.toBoolean() ?: true,
                                            goToNextAfterCopy = data["goToNextAfterCopy"]?.toBoolean() ?: true,
                                            overwriteOnCopy = data["overwriteOnCopy"]?.toBoolean() ?: false,
                                            enableMoving = data["enableMoving"]?.toBoolean() ?: true,
                                            overwriteOnMove = data["overwriteOnMove"]?.toBoolean() ?: false,
                                            confirmMove = data["confirmMove"]?.toBoolean() ?: false,
                                            enableUndo = data["enableUndo"]?.toBoolean() ?: true,
                                            maxRecipients = data["maxRecipients"]?.toInt() ?: 10,
                                            copyPanelCollapsed = data["copyPanelCollapsed"]?.toBoolean() ?: false,
                                            movePanelCollapsed = data["movePanelCollapsed"]?.toBoolean() ?: false,
                                            resourceTypeTabCollapsed = data["resourceTypeTabCollapsed"]?.toBoolean() ?: false,

                                            lastUsedResourceId = data["lastUsedResourceId"]?.toLong() ?: -1L,
                                            enableThumbnailPreload = data["enableThumbnailPreload"]?.toBoolean()
                                                ?: false,
                                            thumbnailPreloadWifiOnly = data["thumbnailPreloadWifiOnly"]?.toBoolean() ?: true,
                                            videoSnapshotResourceId = data["videoSnapshotResourceId"]?.toLongOrNull(),
                                            // S2631: an absent tag takes the fresh-install default; a
                                            // tag that IS present keeps the whitelist that was already
                                            // here, so an export naming PNG still imports as PNG. The
                                            // two cannot share one `takeIf`, whose null result cannot
                                            // say which of the two happened.
                                            videoSnapshotFormat = data["videoSnapshotFormat"]
                                                ?.let { if (it == "JPG") "JPG" else "PNG" }
                                                ?: AppSettings.DEFAULTS.videoSnapshotFormat,
                                            videoFrameCopyToClipboard = data["videoFrameCopyToClipboard"]?.toBoolean() ?: false,
                                            programs = ProgramsSettings(
                                                embeddedGameEnabled = data["embeddedGameEnabled"]?.toBoolean() ?: false,
                                                frontFlashlightEnabled =
                                                data["frontFlashlightEnabled"]?.toBoolean() ?: false,
                                                frontFlashlightColor = data["frontFlashlightColor"]?.toIntOrNull()
                                                    ?: AppSettings.FRONT_FLASHLIGHT_DEFAULT_COLOR,
                                                waterFlashlightEnabled =
                                                data["waterFlashlightEnabled"]?.toBoolean() ?: false,
                                                enableFavorites = data["enableFavorites"]?.toBoolean()
                                                    ?: AppSettings.DEFAULTS.enableFavorites,
                                            ),
                                        )
                                    }
                                    currentResource = null
                                    currentSection = null
                                }
                                "Resource" -> {
                                    currentResource?.let { data ->
                                        // Parse supported media types
                                        val supportedTypesString = data["supportedMediaTypes"]
                                        val supportedTypes = if (!supportedTypesString.isNullOrBlank()) {
                                            supportedTypesString.split(",")
                                                .mapNotNull {
                                                    try {
                                                        com.sza.fastmediasorter.domain.model.MediaType.valueOf(it)
                                                    } catch (e: Exception) {
                                                        null
                                                    }
                                                }
                                                .toSet()
                                        } else {
                                            setOf(
                                                com.sza.fastmediasorter.domain.model.MediaType.IMAGE,
                                                com.sza.fastmediasorter.domain.model.MediaType.VIDEO
                                            )
                                        }

                                        val resource = MediaResource(
                                            id = 0, // Will be set to existing ID if found, or 0 (auto-gen) for new
                                            name = data["name"] ?: "",
                                            type = ResourceType.valueOf(data["type"] ?: "LOCAL"),
                                            path = data["path"] ?: "",
                                            isDestination = data["isDestination"]?.toBoolean() ?: false,
                                            destinationOrder = data["destinationOrder"]?.toIntOrNull(),
                                            destinationColor = data["destinationColor"]?.toIntOrNull() ?: 0xFF4CAF50.toInt(),
                                            isReadOnly = data["isReadOnly"]?.toBoolean() ?: false,
                                            displayOrder = data["displayOrder"]?.toInt() ?: 0,
                                            fileCount = 0, // Will be updated on next scan
                                            createdDate = System.currentTimeMillis(),
                                            lastBrowseDate = null,
                                            sortMode = SortMode.valueOf(data["sortMode"] ?: "NAME_ASC"),
                                            displayMode = DisplayMode.valueOf(data["displayMode"] ?: "LIST"),

                                            supportedMediaTypes = supportedTypes,
                                            scanSubdirectories = data["scanSubdirectories"]?.toBoolean() ?: false,
                                            disableThumbnails = data["disableThumbnails"]?.toBoolean() ?: false,
                                            allFiles = data["allFiles"]?.toBoolean() ?: false,
                                            showHiddenFiles = data["showHiddenFiles"]?.toBoolean() ?: false,
                                            // S5117: an XML PIN is never read; its presence keeps the source locked.
                                            accessPin = null,
                                            pinRequired = !data["accessPin"].isNullOrBlank() ||
                                                data["pinRequired"] == "true",
                                            showCommandPanel = data["showCommandPanel"]?.toBoolean(),

                                            readSpeedMbps = data["readSpeedMbps"]?.toDoubleOrNull(),
                                            writeSpeedMbps = data["writeSpeedMbps"]?.toDoubleOrNull(),
                                            recommendedThreads = data["recommendedThreads"]?.toIntOrNull(),
                                            lastSpeedTestDate = data["lastSpeedTestDate"]?.toLongOrNull(),

                                            credentialsId = data["credentialsId"],
                                            cloudProvider = data["cloudProvider"]?.let { CloudProvider.valueOf(it) },
                                            cloudFolderId = data["cloudFolderId"],
                                            comment = data["comment"]
                                        )
                                        resources.add(resource)
                                    }
                                    currentResource = null
                                }
                                "Credential" -> {
                                    currentResource?.let { data ->
                                        val credential = com.sza.fastmediasorter.data.local.db.NetworkCredentialsEntity(
                                            id = 0, // Will be auto-generated or merged? For now, we always append/overwrite credentials since they are small
                                            credentialId = data["credentialId"]
                                                ?: java.util.UUID.randomUUID().toString(),
                                            type = data["type"] ?: "SMB",
                                            server = data["server"] ?: "",
                                            port = data["port"]?.toIntOrNull() ?: 445,
                                            username = data["username"] ?: "",
                                            encryptedPassword = "", // Password NOT imported - user must re-enter
                                            domain = data["domain"] ?: "",
                                            shareName = data["shareName"]?.takeIf { it.isNotBlank() }
                                        )
                                        credentials.add(credential)
                                    }
                                    currentResource = null
                                }
                                "NetworkCredentials" -> {
                                    currentSection = null
                                }
                                "Resources" -> {
                                    currentSection = null
                                }
                                "ScheduledOperation" -> {
                                    currentResource?.let { scheduledOps.add(it) }
                                    currentResource = null
                                }
                                "ScheduledOperations" -> {
                                    currentSection = null
                                }
                                else -> currentTag = null
                            }
                        }
                    }
                    eventType = parser.next()
                }

                applyLegacyXmlSections(settings, resources, credentials, scheduledOps, backupVersion, importedLanguage)

                Result.success(Unit)
            } // End of inputStream.use block
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "Failed to import settings")
            Result.failure(e)
        }
    }

    /**
     * S0732: apply the parsed legacy-XML sections atomically. Settings live in DataStore and are
     * applied outside the transaction, under a snapshot that returns them when it fails; the Room sections
     * (credentials, resources, scheduled-op rows) commit all-or-nothing in one transaction so a kill
     * mid-restore no longer leaves a partial DB.
     * WorkManager scheduling is deferred to after commit - it must not run inside the DB transaction.
     */
    private suspend fun applyLegacyXmlSections(
        settings: AppSettings?,
        resources: List<MediaResource>,
        credentials: List<com.sza.fastmediasorter.data.local.db.NetworkCredentialsEntity>,
        scheduledOps: List<Map<String, String>>,
        backupVersion: Int,
        importedLanguage: String?
    ) {
        val enabledScheduledOpIds = mutableListOf<Long>()
        rawSettingsRepository.withSettingsRollback {
            settings?.let { imported ->
                // S5117: a settings XML never sets the default network password; the device's one stays.
                settingsRepository.updateSettings { current ->
                    imported.copy(defaultPassword = current.defaultPassword)
                }
                Timber.d("Settings imported successfully")
            }
            appDatabase.withTransaction {
                if (credentials.isNotEmpty()) mergeCredentials(credentials, resources)
                if (resources.isNotEmpty()) mergeResources(resources)
                if (backupVersion >= 3 && scheduledOps.isNotEmpty()) {
                    upsertScheduledOps(scheduledOps, enabledScheduledOpIds)
                }
            }
        }

        // Reschedule enabled operations after the transaction commits (WorkManager runs outside the tx).
        // The imported settings (and so a paused scheduler) are already written, so a pause keeps these
        // rows stored without queueing a run that would fire under "Pause all".
        enabledScheduledOpIds.forEach { id ->
            scheduledOperationRepository.getById(id)?.let { workManagerScheduler.scheduleOperationUnlessPaused(it) }
        }

        // S2571: last action of the import - applyLanguageLive re-creates the activity stack, which
        // can cancel this coroutine, so anything after it would be lost. Skipped when the imported language
        // already matches the effective one, so an ordinary import re-creates nothing.
        applyImportedLanguage(importedLanguage)
    }

    /**
     * S2571: applies an imported interface language through its single owner, [LocaleHelper].
     * The value no longer rides in [AppSettings], which the repository derives rather than stores.
     */
    private fun applyImportedLanguage(importedLanguage: String?) {
        val language = importedLanguage?.trim().orEmpty()
        if (language.isEmpty() || language == LocaleHelper.getLanguage(context)) return
        Timber.d("Import: applying interface language %s", language)
        LocaleHelper.applyLanguageLive(context, language)
    }

    /**
     * S0732: merge legacy-XML network credentials by credentialId. XML exports never carry passwords,
     * so an existing row keeps its stored password (and id) while metadata is taken from the import.
     */
    private suspend fun mergeCredentials(
        credentials: List<com.sza.fastmediasorter.data.local.db.NetworkCredentialsEntity>,
        resources: List<MediaResource>
    ) {
        // Legacy exports may omit shareName on the credential node while the linked SMB resource still has it in path.
        val importedSmbShareNames = resources
            .asSequence()
            .filter { it.type == ResourceType.SMB && !it.credentialsId.isNullOrBlank() }
            .mapNotNull { resource ->
                val credentialId = resource.credentialsId ?: return@mapNotNull null
                val shareName = com.sza.fastmediasorter.utils.SmbPathUtils.extractShare(resource.path)
                    ?.takeIf { it.isNotBlank() }
                shareName?.let { credentialId to it }
            }
            .toMap()

        val existingCredMap = credentialsRepository.getAllCredentials().first().associateBy { it.credentialId }

        credentials.forEach { credential ->
            val normalizedCredential = if (credential.type.equals("SMB", ignoreCase = true)) {
                credential.copy(
                    shareName = credential.shareName?.takeIf { it.isNotBlank() }
                        ?: importedSmbShareNames[credential.credentialId]
                )
            } else {
                credential
            }

            val existing = existingCredMap[normalizedCredential.credentialId]
            if (existing != null) {
                val merged = normalizedCredential.copy(
                    id = existing.id,
                    encryptedPassword = existing.encryptedPassword,
                    shareName = normalizedCredential.shareName?.takeIf { it.isNotBlank() }
                        ?: existing.shareName
                )
                credentialsRepository.update(merged)
            } else {
                credentialsRepository.insert(normalizedCredential)
            }
        }
        Timber.d("Imported ${credentials.size} network credentials")
    }

    /**
     * S0732: merge legacy-XML resources by path+type, keeping the existing id on a match (update),
     * otherwise inserting a new row. S5115: a matched protected row keeps its PIN. S5149: the rest of a
     * matched row survives too - see [mergeLegacyXmlResource].
     */
    private suspend fun mergeResources(resources: List<MediaResource>) {
        val existingMap = resourceRepository.getAllResourcesSync().associateBy { "${it.path}|${it.type}" }
        resources.forEach { importedResource ->
            val existing = existingMap["${importedResource.path}|${importedResource.type}"]
            if (existing != null) {
                resourceRepository.updateResource(mergeLegacyXmlResource(existing, importedResource))
                Timber.d("Updated existing resource: ${importedResource.name}")
            } else {
                resourceRepository.addResource(importedResource)
                Timber.d("Added new resource: ${importedResource.name}")
            }
        }
        Timber.d("Processed import of ${resources.size} resources (Merge Mode)")
    }

    /**
     * S0732: upsert legacy-XML scheduled operations (version 3+) and collect the ids of enabled ops
     * into [enabledScheduledOpIds] so the caller can reschedule them after the transaction commits.
     */
    private suspend fun upsertScheduledOps(
        scheduledOps: List<Map<String, String>>,
        enabledScheduledOpIds: MutableList<Long>
    ) {
        // Build path+type -> id lookup from current DB state (sees the resource merge above).
        val resourceLookup = resourceRepository.getAllResourcesSync()
            .associateBy { "${it.path}|${it.type.name}" }

        scheduledOps.forEach { data ->
            val op = buildScheduledOp(data, resourceLookup) ?: return@forEach
            val newId = scheduledOperationRepository.upsert(op)
            if (op.isEnabled) enabledScheduledOpIds.add(newId)
        }
        Timber.d("Imported ${scheduledOps.size} scheduled operations")
    }

    /**
     * S0732: resolve a single legacy-XML scheduled-operation row against [resourceLookup]. Returns
     * null (skipping the row) when the source - or a non-DELETE target - cannot be resolved.
     */
    private fun buildScheduledOp(
        data: Map<String, String>,
        resourceLookup: Map<String, MediaResource>
    ): ScheduledOperation? {
        val srcKey = "${data["sourceResourcePath"]}|${data["sourceResourceType"]}"
        val srcResource = resourceLookup[srcKey]

        val dstPath = data["targetResourcePath"]
        val dstType = data["targetResourceType"]
        val dstResource = if (dstPath != null && dstType != null) resourceLookup["$dstPath|$dstType"] else null

        val opType = runCatching { ScheduledOpType.valueOf(data["operationType"] ?: "") }
            .getOrElse { ScheduledOpType.COPY }

        // Skip rows whose source - or non-DELETE target - cannot be resolved.
        if (srcResource == null || (opType != ScheduledOpType.DELETE && dstResource == null)) {
            val reason = if (srcResource == null) "source not found: $srcKey" else "target not found for $opType"
            Timber.w("ImportSettings: ScheduledOp skipped - $reason")
            return null
        }

        return ScheduledOperation(
            id = 0,
            isEnabled = data["isEnabled"]?.toBoolean() ?: true,
            sourceResourceId = srcResource.id,
            operationType = opType,
            targetResourceId = dstResource?.id,
            fileTypeMask = data["fileTypeMask"]?.toIntOrNull()
                ?: FileTypeFlags.fromLegacyName(data["fileTypeFilter"] ?: ""),
            timeFilter = runCatching { TimeFilter.valueOf(data["timeFilter"] ?: "") }
                .getOrElse { TimeFilter.ALL },
            startTimeHour = data["startTimeHour"]?.toIntOrNull() ?: 0,
            startTimeMinute = data["startTimeMinute"]?.toIntOrNull() ?: 0,
            intervalHours = data["intervalHours"]?.toIntOrNull() ?: 1,
            intervalMinutes = data["intervalMinutes"]?.toIntOrNull() ?: 0,
            overwrite = data["overwrite"]?.toBoolean() ?: false,
            silentMode = data["silentMode"]?.toBoolean() ?: false
        )
    }
}

/**
 * S5149: a legacy XML carries only the fields [ImportSettingsUseCase] parses from it. Every other field of the
 * matched row is that row's own state - device-local values, the Exchange binding, the pinned host key and the
 * runtime counters - and survives the merge. The JSON path keeps a narrower set in
 * `ApplyBackupPayloadUseCase.keepKnownExchangeState` (S4238) because a backup carries most of these fields.
 * The PIN state goes through [MediaResource.withPinKeptFrom] (S5115).
 */
internal fun mergeLegacyXmlResource(existing: MediaResource, imported: MediaResource): MediaResource =
    imported.withPinKeptFrom(existing).copy(
        id = existing.id,
        accountId = existing.accountId,
        fileCount = existing.fileCount,
        subfolderCount = existing.subfolderCount,
        lastViewedFile = existing.lastViewedFile,
        lastScrollPosition = existing.lastScrollPosition,
        lastAccessedDate = existing.lastAccessedDate,
        createdDate = existing.createdDate,
        lastBrowseDate = existing.lastBrowseDate,
        lastSyncDate = existing.lastSyncDate,
        slideshowInterval = existing.slideshowInterval,
        showSubfoldersAsItems = existing.showSubfoldersAsItems,
        rememberFileList = existing.rememberFileList,
        profile = existing.profile,
        isWritable = existing.isWritable,
        isAvailable = existing.isAvailable,
        iconId = existing.iconId,
        hostKeyFingerprint = existing.hostKeyFingerprint,
        needsSignIn = existing.needsSignIn,
        altAccessPaths = existing.altAccessPaths,
        accessNote = existing.accessNote,
        isHidden = existing.isHidden,
        storageVolumeId = existing.storageVolumeId,
        exchangeAccount = existing.exchangeAccount,
        exchangeResourceId = existing.exchangeResourceId,
        exchangeDeviceName = existing.exchangeDeviceName,
    )
