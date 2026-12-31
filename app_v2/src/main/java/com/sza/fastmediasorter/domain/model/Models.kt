package com.sza.fastmediasorter.domain.model

import com.google.gson.annotations.SerializedName

/**
 * Resource type enum matching specification
 */
enum class ResourceType {
    LOCAL,
    SMB,
    SFTP,
    FTP,
    CLOUD,

    // S0565: internet streams. Routed by URI scheme in determineResourceType() before the LOCAL
    // fallback. Excluded from isNetworkResource - public streams carry no SMB-style credentials.
    HTTP_STREAM,
    RTSP_STREAM,

    // S1861: the paired watch, reachable only over the Wear Data Layer bridge. Deliberately outside
    // isNetworkResource - it carries no SMB-style credentials and never travels the phone's network,
    // so the credential prompts and reachability probes that key off that flag must not fire for it.
    WEAR_WATCH;

    val isNetworkResource: Boolean
        get() = this in listOf(SMB, SFTP, FTP, CLOUD)

    companion object {
        /**
         * S2641: the constant names this app may put into a watch-bound source payload. The watch
         * parses them back in `ImportNetworkSourcesUseCase.parseType`, which is the other half of the
         * agreement - it has no client for anything outside this set, and an unparsed name is dropped
         * at import with no message the owner ever sees. The two halves are compared by
         * `scripts/quality/assert-wear-wire-vocabulary-parity.ps1`, so widening this set without
         * adding the matching branch there fails that gate instead of losing a source on the watch.
         */
        val WATCH_TRANSFERABLE: Set<ResourceType> = setOf(SMB, FTP, SFTP)
    }
}

/**
 * Media type enum matching specification
 */
// S1661: rides in every cached file list row as MediaFile.type, so a blob written by one release is read
// back by the next one. Gson takes the written value from the constant itself, so neither MediaFile's
// @SerializedName fields nor its keep rule reaches these names - they are pinned here instead. The wire
// names deliberately repeat the constant names so cache blobs written before this change keep parsing.
enum class MediaType {
    @SerializedName("IMAGE")
    IMAGE,

    @SerializedName("VIDEO")
    VIDEO,

    @SerializedName("AUDIO")
    AUDIO,

    @SerializedName("GIF")
    GIF,

    @SerializedName("TEXT")
    TEXT,

    @SerializedName("PDF")
    PDF,

    @SerializedName("EPUB")
    EPUB,

    // Binary file types (Task 6)
    @SerializedName("BINARY_ARCHIVE")
    BINARY_ARCHIVE, // ZIP, RAR, 7z, TAR, GZ

    @SerializedName("BINARY_DISK")
    BINARY_DISK, // ISO, DMG, IMG

    @SerializedName("BINARY_EXECUTABLE")
    BINARY_EXECUTABLE, // APK, EXE, DLL, SO

    @SerializedName("BINARY_OTHER")
    BINARY_OTHER, // Other binary files

    @SerializedName("OFFICE_DOCUMENT")
    OFFICE_DOCUMENT; // DOC, DOCX, RTF, ODT files opened through an external viewer

    /**
     * Check if this is a binary file type
     */
    fun isBinaryFile(): Boolean {
        return this in listOf(
            BINARY_ARCHIVE,
            BINARY_DISK,
            BINARY_EXECUTABLE,
            BINARY_OTHER
        )
    }

    fun isDocumentFile(): Boolean {
        return this in listOf(TEXT, PDF, EPUB, OFFICE_DOCUMENT)
    }
}

/**
 * Sort mode enum matching specification
 */
enum class SortMode {
    RANDOM, // Random order (useful for slideshows) - first in sort menu
    NAME_ASC,
    NAME_DESC,
    DATE_ASC,
    DATE_DESC,
    SIZE_ASC,
    SIZE_DESC,
    MANUAL, // Manual ordering by displayOrder - placed after SIZE per UX requirement
    ARTIST_ASC,
    ARTIST_DESC,
    TITLE_ASC,
    TITLE_DESC,
    DURATION_ASC,
    DURATION_DESC,
    TYPE_ASC, // Placed below DURATION per UX requirement
    TYPE_DESC,
    DATE_TAKEN_ASC,
    DATE_TAKEN_DESC,
}

/**
 * Display mode enum
 */
enum class DisplayMode {
    LIST,
    GRID
}

/**
 * Resource profile enum - quick-setup presets that apply media type and flag defaults.
 * The selected profile is persisted in the resource entity for informational purposes.
 */
enum class ResourceProfile {
    NONE, // No preset - manual configuration
    AUDIO_LIBRARY, // Audio only + rememberFileList recommended
    VIDEO_LIBRARY, // Video + Audio
    PHOTO_STORAGE, // Image + GIF
    DOCUMENTS, // Text + PDF + EPUB + Office documents
    ALL_FILES // allFiles flag enabled (show everything)
}

/**
 * Media-type set and flags implied by a [ResourceProfile]. Single source of truth reused by the
 * resource form ([ResourceFormData.applyProfile]) and companion-config import (S1002) so the
 * "audio library" preset never drifts between the two call sites.
 *
 * A `null` field means "leave the caller's current value unchanged": [supportedMediaTypes] is null
 * for NONE/ALL_FILES (they do not narrow the type set), and [rememberFileList] is null for every
 * profile except AUDIO_LIBRARY (only that one opts into DB persistence).
 */
data class ProfileMediaPreset(
    val supportedMediaTypes: Set<MediaType>?,
    val allFiles: Boolean,
    val rememberFileList: Boolean?
)

/** The preset a [ResourceProfile] applies. Mirrors the historical [ResourceFormData.applyProfile] branches. */
fun ResourceProfile.mediaPreset(): ProfileMediaPreset = when (this) {
    ResourceProfile.NONE ->
        ProfileMediaPreset(supportedMediaTypes = null, allFiles = false, rememberFileList = null)
    ResourceProfile.AUDIO_LIBRARY ->
        ProfileMediaPreset(setOf(MediaType.AUDIO), allFiles = false, rememberFileList = true)
    ResourceProfile.VIDEO_LIBRARY ->
        ProfileMediaPreset(setOf(MediaType.VIDEO, MediaType.AUDIO), allFiles = false, rememberFileList = null)
    ResourceProfile.PHOTO_STORAGE ->
        ProfileMediaPreset(setOf(MediaType.IMAGE, MediaType.GIF), allFiles = false, rememberFileList = null)
    ResourceProfile.DOCUMENTS ->
        ProfileMediaPreset(
            setOf(MediaType.TEXT, MediaType.PDF, MediaType.EPUB, MediaType.OFFICE_DOCUMENT),
            allFiles = false,
            rememberFileList = null
        )
    ResourceProfile.ALL_FILES ->
        ProfileMediaPreset(supportedMediaTypes = null, allFiles = true, rememberFileList = null)
}

/**
 * Filter criteria for media files
 * According to specification: filename (case-insensitive), creation date (>=Date;<=Date), file size (>=Mb;<=Mb)
 */
data class FileFilter(
    val nameContains: String? = null,
    val minDate: Long? = null,
    val maxDate: Long? = null,
    val minSizeMb: Float? = null,
    val maxSizeMb: Float? = null,
    val mediaTypes: Set<MediaType>? = null,
    val showSystemFolders: Boolean = false
) : java.io.Serializable {
    fun isEmpty(): Boolean =
        nameContains.isNullOrBlank() &&
            minDate == null &&
            maxDate == null &&
            minSizeMb == null &&
            maxSizeMb == null &&
            mediaTypes == null &&
            !showSystemFolders

    /**
     * Count active filter criteria for badge display
     */
    fun activeFilterCount(): Int {
        var count = 0
        if (!nameContains.isNullOrBlank()) {
            count++
        }
        if (minDate != null || maxDate != null) {
            count++
        }
        if (minSizeMb != null || maxSizeMb != null) {
            count++
        }
        if (!mediaTypes.isNullOrEmpty()) {
            count++
        }
        if (showSystemFolders) {
            count++
        }
        return count
    }

    /** Returns true when [file] satisfies all active criteria in this filter. */
    fun matches(file: MediaFile): Boolean {
        if (!showSystemFolders && SystemFolderPolicy.isSystemFolder(file)) {
            return false
        }
        val matchesName = nameContains.isNullOrBlank() ||
            file.name.contains(nameContains, ignoreCase = true)
        val matchesMinDate = minDate == null || file.createdDate >= minDate
        val matchesMaxDate = maxDate == null || file.createdDate <= maxDate
        val fileSizeMb = file.size / BYTES_PER_MB
        val matchesMinSize = minSizeMb == null || fileSizeMb >= minSizeMb
        val matchesMaxSize = maxSizeMb == null || fileSizeMb <= maxSizeMb
        val matchesType = mediaTypes == null || mediaTypes.contains(file.type)
        return matchesName && matchesMinDate && matchesMaxDate && matchesMinSize && matchesMaxSize && matchesType
    }

    companion object {
        private const val BYTES_PER_MB = 1024f * 1024f
    }
}

/**
 * Domain model for Resource (Folder)
 * Represents a folder that can contain media files
 */
/** S1006: one SFTP endpoint candidate. The ordered list on [MediaResource] drives reachable-endpoint fallback. */
data class HostPort(val host: String, val port: Int)

data class MediaResource(
    val id: Long = 0,
    val name: String,
    val path: String,
    val type: ResourceType,
    val credentialsId: String? = null,
    val cloudProvider: com.sza.fastmediasorter.data.cloud.CloudProvider? = null,
    val cloudFolderId: String? = null,
    val accountId: String? = null,
    val supportedMediaTypes: Set<MediaType> = setOf(MediaType.IMAGE, MediaType.VIDEO),
    val sortMode: SortMode = SortMode.NAME_ASC,
    val displayMode: DisplayMode = DisplayMode.LIST,
    val lastViewedFile: String? = null,
    val lastScrollPosition: Int = 0, // First visible item position in RecyclerView
    val fileCount: Int = 0,
    val subfolderCount: Int = 0, // Number of subfolders in resource root (from last testConnection)
    val lastAccessedDate: Long = System.currentTimeMillis(),
    val slideshowInterval: Int = 10,
    val isDestination: Boolean = false,
    val destinationOrder: Int? = null,
    val destinationColor: Int = 0xFF4CAF50.toInt(), // Default green color
    val isWritable: Boolean = false,
    val isReadOnly: Boolean = false, // Read-only mode: prevents file operations
    val isAvailable: Boolean = true, // Resource availability indicator
    val showCommandPanel: Boolean? = null, // User preference: null = use global default, true/false = override
    val createdDate: Long = System.currentTimeMillis(),
    val lastBrowseDate: Long? = null, // Last time resource was opened in BrowseActivity
    val lastSyncDate: Long? = null, // Last time network resource was synced (for SMB/SFTP/FTP only)
    val displayOrder: Int = 0, // Order for display in resource list
    val scanSubdirectories: Boolean = false, // Scan subdirectories for media files (default: disabled, user selects during resource creation)
    val disableThumbnails: Boolean = false, // Disable thumbnail loading (use extension icons only). Auto-enabled for >10000 files.
    val allFiles: Boolean = false, // Show all files regardless of type (when true, overrides supportedMediaTypes filter)
    val showHiddenFiles: Boolean = false, // Show hidden files and folders (those starting with a dot). Depends on allFiles being ON.
    val showSubfoldersAsItems: Boolean = false, // Show subfolders as separate clickable items in Browse. Only works when scanSubdirectories is enabled.
    val rememberFileList: Boolean = false, // Persist file list in DB for faster subsequent loads
    val accessPin: String? = null, // PIN code to access the resource (null = no PIN protection)
    val comment: String? = null, // User comment for the resource
    val profile: ResourceProfile = ResourceProfile.NONE, // Quick-setup profile (preset applied during creation)

    // Network speed test results
    val readSpeedMbps: Double? = null,
    val writeSpeedMbps: Double? = null,
    val recommendedThreads: Int? = null,
    val lastSpeedTestDate: Long? = null,

    val iconId: String? = null, // Format: ico-XX-NNN; null until S0034 backfill assigns one
    val hostKeyFingerprint: String? = null, // S0046: SHA256 fingerprint of expected SFTP host key; null = permissive (no pinning)
    val needsSignIn: Boolean = false, // S0200: Drive resource requires fresh primary sign-in (set by S0200AuthStateWipe; cleared on sign-in)
    val altAccessPaths: List<HostPort> = emptyList(), // S1006: reachable-endpoint fallback candidates (companion LAN + WAN); empty = single-path
    // S1014: imported companion reachability snapshot, stored at share time; null = none.
    // S4698: never shown as failure text (the note states the opposite of the failure and ignores the locale).
    val accessNote: String? = null,
    val isHidden: Boolean = false, // S1009: resource hidden from visible surfaces (FK-only)
    val storageVolumeId: String? = null, // S1378: StorageVolumeInfo.id this resource lives on; null = unbound
    // Contract DEVICE-EXCHANGE 9.2: the store a resource was attached from (an entry identity or "drive") and the
    // producer's resourceId. Both null = not attached from a directory; an edit must carry them through.
    val exchangeAccount: String? = null,
    val exchangeResourceId: String? = null,
    val exchangeDeviceName: String? = null,
    // The producer closed this folder or left the account, as opposed to being offline. Read-only overlay from the
    // peer store: never written back to the database.
    val isExchangeWithdrawn: Boolean = false,
    // S5115, SOURCE-PIN 0.1 rule 3: the protected state, kept apart from the PIN so that a record
    // which lost its PIN stays locked instead of reading as open.
    val pinRequired: Boolean = false,
) {
    /** True when opening, listing or playing this resource must be preceded by its PIN. */
    val isPinProtected: Boolean get() = pinRequired || !accessPin.isNullOrBlank()

    /** Protected, but the PIN to compare with is gone: nothing may open it. */
    val isPinMissing: Boolean get() = pinRequired && accessPin.isNullOrBlank()

    /**
     * Whether this resource came from a companion PC config or an exchange attach, so shared-device
     * wording describes it. A hand-added share carries none of the three fields; the type alone cannot tell them apart.
     */
    val isCompanionOrigin: Boolean get() = accessNote != null || altAccessPaths.isNotEmpty() || exchangeAccount != null

    /** True only for a resource imported from a PC Share Manager config (not an exchange or phone QR attach). */
    val isPcCompanionOrigin: Boolean get() = accessNote != null

    /** True when this resource is a remote drive or folder attached from another device via exchange. */
    val isExchangeRemoteResource: Boolean
        get() = exchangeAccount != null || !exchangeDeviceName.isNullOrBlank()

    /**
     * This imported copy with the PIN state it may impose on [existing] (SOURCE-PIN 0.1 rule 2): a
     * protected record keeps its own, and an open one is never locked without receiving a PIN.
     */
    fun withPinKeptFrom(existing: MediaResource): MediaResource = when {
        existing.isPinProtected -> copy(accessPin = existing.accessPin, pinRequired = true)
        accessPin.isNullOrBlank() -> copy(accessPin = existing.accessPin, pinRequired = false)
        else -> this
    }

    fun isAudioOnly(): Boolean {
        return !allFiles && supportedMediaTypes.size == 1 && supportedMediaTypes.contains(MediaType.AUDIO)
    }

    fun isOnlyImage(): Boolean {
        return !allFiles && supportedMediaTypes.size == 1 && supportedMediaTypes.contains(MediaType.IMAGE)
    }

    /** True only for a video-only library (single type, not allFiles). */
    fun isVideoOnly(): Boolean {
        return !allFiles && supportedMediaTypes.size == 1 && supportedMediaTypes.contains(MediaType.VIDEO)
    }

    /**
     * True when the resource is documents-flavored - content may include any document type
     * or the catch-all `allFiles` mode is enabled. Used to gate document-authoring entry points (e.g. S0189
     * "Create text note") so they do not appear in audio/video/photo-only libraries where a freshly created
     * `.txt`/`.pdf`/`.epub` would not be listed anyway.
     */
    fun supportsDocuments(): Boolean {
        if (allFiles) return true
        return supportedMediaTypes.any { it.isDocumentFile() }
    }

    /**
     * True when the resource can surface static image files in Browse.
     *
     * S0191 uses the same gate for "Create drawing" so the action only appears in
     * libraries where the newly-created `.jpg` will actually show up afterwards.
     */
    fun supportsImages(): Boolean {
        if (allFiles) return true
        return MediaType.IMAGE in supportedMediaTypes
    }

    /**
     * True when the resource can surface audio files in Browse or background playback
     * (either `MediaType.AUDIO` is enabled or the catch-all `allFiles` mode is enabled).
     */
    fun supportsAudio(): Boolean {
        if (allFiles) return true
        return MediaType.AUDIO in supportedMediaTypes
    }
}

/**
 * True for the single predefined "All files" resource. Profile [ResourceProfile.ALL_FILES] is assigned
 * only by its provisioning use case (which also sets [MediaResource.allFiles]); the combined check stays
 * robust even if the profile is later reachable from the resource form.
 */
val MediaResource.isAllFilesPredefined: Boolean
    get() = profile == ResourceProfile.ALL_FILES && allFiles

/**
 * True when a zero [MediaResource.fileCount] means "never counted" rather than "empty". The count is a
 * persisted column with no separate "counted" flag: the pinned All files entry is never counted until it
 * is opened, and a network or cloud resource only gets a [MediaResource.lastSyncDate] together with its
 * first count, so a missing sync date on a zero count is the one reliable "not counted yet" signal.
 * Presentation-only - it changes no scan, schema or persistence behaviour.
 */
val MediaResource.isFileCountUnknown: Boolean
    get() = fileCount == 0 && (
        isAllFilesPredefined ||
            (lastSyncDate == null && type in COUNTED_ON_SYNC_TYPES)
        )

private val COUNTED_ON_SYNC_TYPES = setOf(
    ResourceType.SMB,
    ResourceType.SFTP,
    ResourceType.FTP,
    ResourceType.CLOUD,
)

/**
 * Sentinel [MediaResource.id] values for synthetic resources that exist only at runtime and have no
 * database row. The player and browse layers branch on the raw id to materialize the matching synthetic
 * resource, so these values MUST stay numerically distinct: a shared value silently routes one concept
 * into the other. S0591 - a stream launch equalled the Favorites id and only avoided loading the
 * favorites list because an unrelated branch happened to run first.
 */
object SyntheticResourceIds {
    /** Favorites virtual resource - aggregates user-starred files across real resources. */
    const val FAVORITES = -100L

    /** Single-item internet-stream launch (Трансляции screen -> fullscreen player). */
    const val STREAM = -200L
}

// S1660: rides inside the cached file list as MediaFile.attributes, so it survives an app update and
// must survive a new R8 mapping with it. MediaFile's own keep rule names that one class by hand and
// does not reach this nested type, so the field names are pinned here instead - the same fix S1638 and
// S1657 applied to the other two persisted models of this shape.
data class FileAttributes(
    @SerializedName("readOnly") val readOnly: Boolean = false,
    @SerializedName("hidden") val hidden: Boolean = false,
    @SerializedName("system") val system: Boolean = false
)

/**
 * Domain model for Media File
 */
data class MediaFile(
    val name: String,
    val path: String,
    val type: MediaType,
    val size: Long,
    val createdDate: Long,
    val contentUri: String? = null, // MediaStore content:// URI for local file access (Android 11+)
    val duration: Long? = null,
    val width: Int? = null,
    val height: Int? = null,
    // EXIF metadata fields (for IMAGE type)
    val exifOrientation: Int? = null, // ExifInterface.TAG_ORIENTATION value (1-8)
    val exifDateTime: Long? = null, // Photo capture timestamp from EXIF (milliseconds)
    val exifLatitude: Double? = null, // GPS latitude from EXIF
    val exifLongitude: Double? = null, // GPS longitude from EXIF
    // Video metadata fields (for VIDEO type)
    val videoCodec: String? = null, // Video codec name (e.g., "avc1", "vp9", "hevc")
    val videoBitrate: Int? = null, // Video bitrate in bits per second
    val videoFrameRate: Float? = null, // Video frame rate (fps)
    val videoRotation: Int? = null, // Video rotation angle (0, 90, 180, 270 degrees)
    // Audio metadata fields
    val artist: String? = null,
    val album: String? = null,
    val title: String? = null,
    // Cloud storage fields (for CLOUD resources)
    val thumbnailUrl: String? = null, // Cloud thumbnail URL
    val webViewUrl: String? = null, // Cloud web view URL
    val isFavorite: Boolean = false, // True if file is marked as favorite
    val resourceId: Long? = null, // ID of the resource this file belongs to (null for legacy/unknown)
    // Directory support for subfolder navigation
    val isDirectory: Boolean = false, // True if this is a folder (for subfolder navigation)
    val childCount: Int? = null, // Number of children in directory (files + folders), null for files
    val lastModified: Long = 0L, // File last modified timestamp (ms); 0 if unavailable
    // Cloud display metadata (for CLOUD resources)
    val cloudDisplayPath: String? = null, // Human-readable cloud path (folders + file name)
    val cloudItemId: String? = null, // Provider-specific internal file/folder ID
    val attributes: FileAttributes? = null, // Read-only/hidden attributes (where the source reports them)
    // S0248 Phase 3: per-file metadata enrichment state. Default COMPLETE keeps legacy
    // callers source-compatible - only scanners aware of the enrichment lifecycle
    // (currently SmbMediaScanner) override the default.
    val metadataState: MetadataState = MetadataState.COMPLETE
)

/**
 * File operation type for undo functionality
 */
// S1661: reaches disk as BrowseFileTransferRequest.operationType, which a @HiltWorker reads back after the
// process that wrote it is gone. Gson takes the written value from the constant itself, so the request
// model's @SerializedName fields do not reach these names - they are pinned here instead. The wire names
// deliberately repeat the constant names so a request parked by an earlier release keeps parsing.
enum class FileOperationType {
    @SerializedName("COPY")
    COPY,

    @SerializedName("MOVE")
    MOVE,

    @SerializedName("RENAME")
    RENAME,

    @SerializedName("DELETE")
    DELETE,

    // Destination-picker-only mode: the dialog captures the picked folder and hands it back
    // to the caller via onDestinationSelected, without running any copy/move operation.
    @SerializedName("ARCHIVE")
    ARCHIVE
}

/**
 * File operation record for undo functionality
 * According to specification: store operation details to enable undo
 */
data class UndoOperation(
    val type: FileOperationType,
    val sourceFiles: List<String>, // Original file paths
    val destinationFolder: String? = null, // For COPY/MOVE operations
    val copiedFiles: List<String>? = null, // Destination paths for copied/moved files
    val oldNames: List<Pair<String, String>>? = null, // (currentPathAfterRename, originalDisplayName) for RENAME
    val timestamp: Long = System.currentTimeMillis(),
    /**
     * S1326: original parent-relative paths of whole folders moved or copied, index-aligned with
     * [copiedDirectories].
     */
    val sourceDirectories: List<String> = emptyList(),
    /** S1326: where each entry of [sourceDirectories] landed, same index. */
    val copiedDirectories: List<String> = emptyList()
)
