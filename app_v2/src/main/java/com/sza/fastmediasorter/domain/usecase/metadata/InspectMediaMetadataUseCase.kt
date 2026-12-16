package com.sza.fastmediasorter.domain.usecase.metadata

import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MetadataBatchInspection
import com.sza.fastmediasorter.domain.repository.MediaMetadataRepository
import javax.inject.Inject

class InspectMediaMetadataUseCase @Inject constructor(
    private val repository: MediaMetadataRepository,
) {
    suspend operator fun invoke(
        files: List<MediaFile>,
        isResourceReadOnly: Boolean,
    ): MetadataBatchInspection = repository.inspectBatch(files, isResourceReadOnly)
}
