package com.sza.fastmediasorter.domain.usecase.metadata

import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MetadataEditBatchOutcome
import com.sza.fastmediasorter.domain.model.MetadataSaveOptions
import com.sza.fastmediasorter.domain.model.PhotoMetadataEditSpec
import com.sza.fastmediasorter.domain.repository.MediaMetadataRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.stats.EditKind
import com.sza.fastmediasorter.domain.stats.StatsEvent
import com.sza.fastmediasorter.domain.stats.StatsSink
import kotlinx.coroutines.flow.first
import javax.inject.Inject

class ApplyPhotoMetadataEditUseCase @Inject constructor(
    private val repository: MediaMetadataRepository,
    private val settingsRepository: SettingsRepository,
    private val statsSink: StatsSink,
) {
    suspend operator fun invoke(
        files: List<MediaFile>,
        spec: PhotoMetadataEditSpec,
        options: MetadataSaveOptions,
    ): MetadataEditBatchOutcome {
        val useTrash = settingsRepository.getSettings().first().useTrash
        val outcome = repository.applyPhotoEdit(files, spec, options.copy(useTrash = useTrash))
        if (outcome.succeeded > 0) {
            statsSink.record(StatsEvent.Edit(EditKind.IMAGE_EDIT))
        }
        return outcome
    }
}
