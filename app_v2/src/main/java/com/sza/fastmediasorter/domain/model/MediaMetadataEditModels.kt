package com.sza.fastmediasorter.domain.model

data class PhotoMetadataSummary(
    val hasLocation: Boolean = false,
    val hasCameraInfo: Boolean = false,
    val hasSoftwareInfo: Boolean = false,
    val hasDateTime: Boolean = false,
    val hasDescription: Boolean = false,
    val dateTimeOriginalMillis: Long? = null,
    val description: String? = null,
    val isWritableFormat: Boolean = false,
) {
    val hasAnyRemovable: Boolean
        get() = hasLocation || hasCameraInfo || hasSoftwareInfo || hasDateTime || hasDescription
}

data class PhotoMetadataEditSpec(
    val stripLocation: Boolean = false,
    val stripCameraInfo: Boolean = false,
    val stripSoftware: Boolean = false,
    val stripDateTime: Boolean = false,
    val stripAllRemovable: Boolean = false,
    val setDateTimeMillis: Long? = null,
    val shiftDateTimeMillis: Long? = null,
    val setDescription: String? = null,
) {
    val isNoOp: Boolean
        get() = !stripLocation &&
            !stripCameraInfo &&
            !stripSoftware &&
            !stripDateTime &&
            !stripAllRemovable &&
            setDateTimeMillis == null &&
            (shiftDateTimeMillis == null || shiftDateTimeMillis == 0L) &&
            setDescription == null

    companion object {
        val CLEAN_SHARE = PhotoMetadataEditSpec(
            stripLocation = true,
            stripCameraInfo = true,
            stripSoftware = true,
        )
    }
}

data class AudioTagValues(
    val artist: String? = null,
    val title: String? = null,
    val album: String? = null,
    val isWritableFormat: Boolean = false,
)

data class AudioTagEditSpec(
    val artist: String? = null,
    val title: String? = null,
    val album: String? = null,
    val updateArtist: Boolean = false,
    val updateTitle: Boolean = false,
    val updateAlbum: Boolean = false,
) {
    val isNoOp: Boolean
        get() = !updateArtist && !updateTitle && !updateAlbum
}

enum class MetadataSaveMode {
    IN_PLACE_WITH_TRASH,
    SAVE_AS_COPY,
    SAVE_COPY_TO_FOLDER,
}

data class MetadataSaveOptions(
    val saveMode: MetadataSaveMode = MetadataSaveMode.IN_PLACE_WITH_TRASH,
    val destinationDirPath: String? = null,
    val useTrash: Boolean = false,
    val isResourceReadOnly: Boolean = false,
)

enum class MetadataEditFailureReason {
    READ_ONLY,
    UNSUPPORTED_FORMAT,
    NO_PRIVATE_DETAILS,
    MALFORMED_HEADER,
    IO_ERROR,
}

enum class MetadataEditTargetType {
    PHOTO,
    AUDIO,
    UNSUPPORTED,
}

enum class MetadataReadOnlyReason {
    NONE,
    PERMISSION_MISSING,
    SCOPED_STORAGE_RESTRICTED,
    READ_ONLY_SOURCE,
}

data class WritableMetadataDestination(
    val name: String,
    val path: String,
)

data class MetadataBatchInspection(
    val targetType: MetadataEditTargetType,
    val totalSelected: Int,
    val eligibleCount: Int,
    val skippedCount: Int,
    val writableCount: Int,
    val readOnlyCount: Int,
    val unsupportedFormatCount: Int,
    val locationCount: Int,
    val cameraInfoCount: Int,
    val dateTimeCount: Int,
    val descriptionCount: Int,
    val anyRemovableCount: Int,
    val singlePhotoDateTimeMillis: Long? = null,
    val singlePhotoDescription: String? = null,
    val audioArtist: String? = null,
    val audioTitle: String? = null,
    val audioAlbum: String? = null,
    val isReadOnlySource: Boolean = false,
    val readOnlyReason: MetadataReadOnlyReason = MetadataReadOnlyReason.NONE,
)

data class MetadataEditItemOutcome(
    val sourcePath: String,
    val outputPath: String? = null,
    val success: Boolean,
    val trashedOriginal: Boolean = false,
    val failureReason: MetadataEditFailureReason? = null,
    val detail: String? = null,
)

data class MetadataEditBatchOutcome(
    val succeeded: Int,
    val failed: Int,
    val skipped: Int,
    val trashedCount: Int,
    val savedCopyPaths: List<String> = emptyList(),
    val primaryFailure: MetadataEditFailureReason? = null,
    val items: List<MetadataEditItemOutcome> = emptyList(),
)
