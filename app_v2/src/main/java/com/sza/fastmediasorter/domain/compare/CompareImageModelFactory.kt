package com.sza.fastmediasorter.domain.compare

import com.sza.fastmediasorter.domain.model.MediaResource

interface CompareImageModelFactory {
    suspend fun buildRequest(item: ComparePhotoItem, resource: MediaResource?): CompareImageRequest
}
