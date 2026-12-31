package com.sza.fastmediasorter.data.wear

import com.sza.fastmediasorter.data.common.MediaTypeUtils
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.WearWatchFilesItem
import com.sza.fastmediasorter.domain.transfer.WatchFilePath
import com.sza.fastmediasorter.domain.usecase.SizeFilter

/**
 * One listed watch file as the browse screen shows it, or null when the resource does not show its kind,
 * its size or a hidden name. The same rules as every other scanner, applied here because the watch
 * lists what it has and knows nothing of this resource's settings.
 */
internal fun WearWatchFilesItem.toMediaFile(
    supportedTypes: Set<MediaType>,
    sizeFilter: SizeFilter?,
    showHiddenFiles: Boolean
): MediaFile? {
    val type = MediaTypeUtils.getBrowsableMediaTypeForAllFiles(
        mimeType,
        name,
        MediaTypeUtils.isAllFilesTypeSet(supportedTypes)
    )?.takeIf { it in supportedTypes }
    val isShown = type != null &&
        (showHiddenFiles || !name.startsWith('.')) &&
        (sizeFilter == null || MediaTypeUtils.isFileSizeInRange(sizeBytes, type, sizeFilter))
    return if (type != null && isShown) {
        MediaFile(
            name = name,
            path = WatchFilePath.build(token, name),
            type = type,
            size = sizeBytes,
            createdDate = modifiedAtMillis,
            lastModified = modifiedAtMillis
        )
    } else {
        null
    }
}
