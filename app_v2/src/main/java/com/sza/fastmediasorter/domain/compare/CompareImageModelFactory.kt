package com.sza.fastmediasorter.domain.compare

import com.sza.fastmediasorter.domain.model.MediaResource

interface CompareImageModelFactory {
    suspend fun buildRequest(item: ComparePhotoItem, resource: MediaResource?): CompareImageRequest

    /** The file's own size from its header, never that of a decoded bitmap; null when unreadable. */
    suspend fun readPixelSize(request: CompareImageRequest): ImagePixelSize?
}
