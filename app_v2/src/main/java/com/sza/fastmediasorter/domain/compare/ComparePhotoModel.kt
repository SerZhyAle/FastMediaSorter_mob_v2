package com.sza.fastmediasorter.domain.compare

import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType

enum class ComparePaneSlot {
    FIRST,
    SECOND,
}

data class ComparePhotoItem(
    val path: String,
    val name: String,
    val type: MediaType,
    val size: Long,
    val createdDate: Long,
    val exifDateTime: Long? = null,
    val width: Int? = null,
    val height: Int? = null,
    val resourceId: Long? = null,
    val thumbnailUrl: String? = null,
    val isFavorite: Boolean = false,
) {
    val displayTimestamp: Long
        get() = exifDateTime?.takeIf { it > 0L } ?: createdDate

    fun toMediaFile(): MediaFile = MediaFile(
        name = name,
        path = path,
        type = type,
        size = size,
        createdDate = createdDate,
        width = width,
        height = height,
        exifDateTime = exifDateTime,
        thumbnailUrl = thumbnailUrl,
        isFavorite = isFavorite,
        resourceId = resourceId,
    )

    companion object {
        fun fromMediaFile(file: MediaFile, fallbackResourceId: Long? = null): ComparePhotoItem =
            ComparePhotoItem(
                path = file.path,
                name = file.name,
                type = file.type,
                size = file.size,
                createdDate = file.createdDate,
                exifDateTime = file.exifDateTime,
                width = file.width,
                height = file.height,
                resourceId = file.resourceId ?: fallbackResourceId,
                thumbnailUrl = file.thumbnailUrl,
                isFavorite = file.isFavorite,
            )
    }
}

/** The pixel size of a picture as the viewer shows it, the EXIF turn applied. */
data class ImagePixelSize(val width: Int, val height: Int) {
    companion object {
        private const val HALF_TURN_DEGREES = 180

        /** Null when the header gave no size. */
        fun displayed(storedWidth: Int, storedHeight: Int, rotationDegrees: Int): ImagePixelSize? {
            if (storedWidth <= 0 || storedHeight <= 0) return null
            return if (rotationDegrees % HALF_TURN_DEGREES == 0) {
                ImagePixelSize(storedWidth, storedHeight)
            } else {
                ImagePixelSize(storedHeight, storedWidth)
            }
        }
    }
}

data class CompareImageRequest(
    val glideModel: Any,
    val cacheKey: String,
    val fallbackThumbnailModel: Any? = null,
    val isGif: Boolean = false,
    val isRemote: Boolean = false,
)

object ComparePhotoPolicy {
    private const val REQUIRED_COMPARE_COUNT = 2

    fun isComparableImage(file: MediaFile): Boolean =
        !file.isDirectory && (file.type == MediaType.IMAGE || file.type == MediaType.GIF)

    fun selectBrowsePair(
        mediaFiles: List<MediaFile>,
        selectedPaths: Set<String>,
    ): Pair<MediaFile, MediaFile>? {
        val selectedFiles = if (selectedPaths.size == REQUIRED_COMPARE_COUNT) {
            mediaFiles.filter { it.path in selectedPaths }
        } else {
            emptyList()
        }
        return if (selectedFiles.size == REQUIRED_COMPARE_COUNT && selectedFiles.all(::isComparableImage)) {
            selectedFiles[0] to selectedFiles[1]
        } else {
            null
        }
    }

    fun findNextComparableImage(
        files: List<MediaFile>,
        currentIndex: Int,
    ): MediaFile? = if (currentIndex in 0 until files.lastIndex) {
        files.subList(currentIndex + 1, files.size).firstOrNull(::isComparableImage)
    } else {
        null
    }

    fun selectDuplicatePair(
        groupFiles: List<MediaFile>,
        selectedPaths: Set<String>,
    ): Pair<MediaFile, MediaFile>? {
        val comparableFiles = groupFiles.filter(::isComparableImage)
        if (comparableFiles.size < REQUIRED_COMPARE_COUNT) return null
        val selectedInGroup = comparableFiles.filter { it.path in selectedPaths }
        return if (selectedInGroup.size == REQUIRED_COMPARE_COUNT) {
            selectedInGroup[0] to selectedInGroup[1]
        } else {
            comparableFiles[0] to comparableFiles[1]
        }
    }
}
