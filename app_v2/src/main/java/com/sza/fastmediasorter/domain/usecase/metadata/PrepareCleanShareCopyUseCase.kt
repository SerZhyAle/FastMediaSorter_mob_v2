package com.sza.fastmediasorter.domain.usecase.metadata

import com.sza.fastmediasorter.core.share.ShareableContent
import com.sza.fastmediasorter.domain.repository.MediaMetadataRepository
import javax.inject.Inject

class PrepareCleanShareCopyUseCase @Inject constructor(
    private val repository: MediaMetadataRepository,
) {
    suspend operator fun invoke(content: ShareableContent): Result<ShareableContent> =
        repository.prepareCleanShareCopy(content)
}
