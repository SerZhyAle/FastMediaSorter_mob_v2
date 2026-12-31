package com.sza.fastmediasorter.domain.usecase.search

import android.app.PendingIntent
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.data.repository.CachedFileListRepository
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.search.UnifiedSearchResultItem
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.FileOperation
import com.sza.fastmediasorter.domain.usecase.FileOperationResult
import com.sza.fastmediasorter.domain.usecase.FileOperationUseCase
import com.sza.fastmediasorter.domain.usecase.executeWithConsent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

/**
 * Executes file deletion and cache patching for Unified Search results, and supplies resource
 * and settings snapshots so the Search UI/ViewModel never imports repositories directly.
 */
class DeleteSearchResultFileUseCase @Inject constructor(
    private val fileOperationUseCase: FileOperationUseCase,
    private val cachedFileListRepository: CachedFileListRepository,
    private val resourceRepository: ResourceRepository,
    private val settingsRepository: SettingsRepository,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    suspend fun deleteFile(
        item: UnifiedSearchResultItem,
        softDelete: Boolean = true,
        askConsent: suspend (PendingIntent) -> Boolean = { false },
    ): FileOperationResult = withContext(ioDispatcher) {
        val operation = FileOperation.Delete(files = listOf(File(item.file.path)), softDelete = softDelete)
        val result = fileOperationUseCase.executeWithConsent(operation, askConsent)
        if (result is FileOperationResult.Success || result is FileOperationResult.PartialSuccess) {
            cachedFileListRepository.deleteFile(item.resourceId, item.file.path)
        }
        result
    }

    suspend fun removeFromCacheAfterMove(resourceId: Long, filePath: String) =
        withContext(ioDispatcher) {
            cachedFileListRepository.deleteFile(resourceId, filePath)
        }

    suspend fun getResourceForItem(resourceId: Long): MediaResource? =
        withContext(ioDispatcher) {
            resourceRepository.getResourceById(resourceId)
        }

    suspend fun getSettingsSnapshot(): AppSettings =
        withContext(ioDispatcher) {
            settingsRepository.getSettings().first()
        }
}
