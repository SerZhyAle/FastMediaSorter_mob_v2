package com.sza.fastmediasorter.domain.usecase.metadata

import com.sza.fastmediasorter.domain.model.WritableMetadataDestination
import com.sza.fastmediasorter.domain.repository.MediaMetadataRepository
import javax.inject.Inject

class GetWritableMetadataDestinationsUseCase @Inject constructor(
    private val repository: MediaMetadataRepository,
) {
    suspend operator fun invoke(): List<WritableMetadataDestination> =
        repository.listWritableDestinationFolders()
}
