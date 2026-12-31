package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.domain.compare.CompareImageModelFactory
import com.sza.fastmediasorter.domain.compare.CompareImageRequest
import com.sza.fastmediasorter.domain.compare.ComparePhotoItem
import com.sza.fastmediasorter.domain.compare.ImagePixelSize
import javax.inject.Inject

class ResolveCompareImageRequestUseCase @Inject constructor(
    private val compareImageModelFactory: CompareImageModelFactory,
    private val getResourcesUseCase: GetResourcesUseCase,
) {
    suspend operator fun invoke(item: ComparePhotoItem): CompareImageRequest {
        val resource = item.resourceId?.let { getResourcesUseCase.getById(it) }
        return compareImageModelFactory.buildRequest(item, resource)
    }

    suspend fun readPixelSize(request: CompareImageRequest): ImagePixelSize? =
        compareImageModelFactory.readPixelSize(request)
}
