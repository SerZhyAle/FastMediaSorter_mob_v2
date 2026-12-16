package com.sza.fastmediasorter.domain.usecase.metadata

import com.sza.fastmediasorter.domain.model.AudioTagEditSpec
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MetadataEditBatchOutcome
import com.sza.fastmediasorter.domain.model.MetadataSaveOptions
import com.sza.fastmediasorter.domain.repository.MediaMetadataRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import kotlinx.coroutines.flow.first
import javax.inject.Inject

class ApplyAudioTagsEditUseCase @Inject constructor(
    private val repository: MediaMetadataRepository,
    private val settingsRepository: SettingsRepository,
) {
    suspend operator fun invoke(
        files: List<MediaFile>,
        spec: AudioTagEditSpec,
        options: MetadataSaveOptions,
    ): MetadataEditBatchOutcome {
        val useTrash = settingsRepository.getSettings().first().useTrash
        return repository.applyAudioTags(files, spec, options.copy(useTrash = useTrash))
    }
}
