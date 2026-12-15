package com.sza.fastmediasorter.domain.usecase.autosort

import com.sza.fastmediasorter.domain.model.allowsWriteOperations
import com.sza.fastmediasorter.domain.model.autosort.AutoSortAction
import com.sza.fastmediasorter.domain.model.autosort.AutoSortMediaFlags
import com.sza.fastmediasorter.domain.model.autosort.AutoSortNameMatchMode
import com.sza.fastmediasorter.domain.model.autosort.AutoSortRule
import com.sza.fastmediasorter.domain.model.autosort.AutoSortStarterTemplate
import com.sza.fastmediasorter.domain.model.autosort.AutoSortSubfolderMode
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import javax.inject.Inject

/** Creates starter auto-sort rules from the three one-tap templates on an empty folder. */
class ApplyAutoSortStarterTemplateUseCase @Inject constructor(
    private val saveAutoSortRuleUseCase: SaveAutoSortRuleUseCase,
    private val resourceRepository: ResourceRepository,
) {
    suspend operator fun invoke(
        sourceResourceId: Long,
        template: AutoSortStarterTemplate,
        labels: TemplateRuleLabels,
    ) {
        when (template) {
            AutoSortStarterTemplate.SORT_BY_MEDIA_TYPE -> {
                saveRule(sourceResourceId, labels.photosRuleName, AutoSortMediaFlags.PHOTOS, "Photos")
                saveRule(sourceResourceId, labels.videosRuleName, AutoSortMediaFlags.VIDEOS, "Videos")
                saveRule(sourceResourceId, labels.audioRuleName, AutoSortMediaFlags.AUDIO, "Audio")
                saveRule(sourceResourceId, labels.documentsRuleName, AutoSortMediaFlags.DOCUMENTS, "Documents")
            }
            AutoSortStarterTemplate.SORT_PHOTOS_BY_YEAR_MONTH -> {
                saveAutoSortRuleUseCase(
                    AutoSortRule(
                        name = labels.photosByDateRuleName,
                        sourceResourceId = sourceResourceId,
                        mediaTypesMask = AutoSortMediaFlags.PHOTOS,
                        action = AutoSortAction.MOVE,
                        targetResourceId = sourceResourceId,
                        subfolderMode = AutoSortSubfolderMode.YEAR_MONTH,
                    )
                )
            }
            AutoSortStarterTemplate.SEPARATE_SCREENSHOTS -> {
                val picturesTargetId = findPicturesTargetId(sourceResourceId)
                saveAutoSortRuleUseCase(
                    AutoSortRule(
                        name = labels.screenshotsRuleName,
                        sourceResourceId = sourceResourceId,
                        mediaTypesMask = AutoSortMediaFlags.PHOTOS,
                        namePattern = "Screenshot",
                        nameMatchMode = AutoSortNameMatchMode.CONTAINS,
                        action = AutoSortAction.MOVE,
                        targetResourceId = picturesTargetId,
                        targetSubfolder = "Screenshots",
                    )
                )
            }
        }
    }

    private suspend fun saveRule(
        sourceResourceId: Long,
        name: String,
        mediaMask: Int,
        subfolder: String,
    ) {
        saveAutoSortRuleUseCase(
            AutoSortRule(
                name = name,
                sourceResourceId = sourceResourceId,
                mediaTypesMask = mediaMask,
                action = AutoSortAction.MOVE,
                targetResourceId = sourceResourceId,
                targetSubfolder = subfolder,
            )
        )
    }

    private suspend fun findPicturesTargetId(fallbackId: Long): Long {
        val resources = resourceRepository.getAllResourcesSync()
        val pictures = resources.firstOrNull { res ->
            val matchesPathOrName = res.path.endsWith("/Pictures", ignoreCase = true) ||
                res.name.equals("Pictures", ignoreCase = true)
            res.allowsWriteOperations() && matchesPathOrName
        }
        return pictures?.id ?: fallbackId
    }

    data class TemplateRuleLabels(
        val photosRuleName: String,
        val videosRuleName: String,
        val audioRuleName: String,
        val documentsRuleName: String,
        val photosByDateRuleName: String,
        val screenshotsRuleName: String,
    )
}
