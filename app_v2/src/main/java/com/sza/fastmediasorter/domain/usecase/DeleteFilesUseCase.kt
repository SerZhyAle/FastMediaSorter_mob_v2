package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.domain.repository.SettingsRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.File
import javax.inject.Inject

class DeleteFilesUseCase @Inject constructor(
    private val settingsRepository: SettingsRepository,
    private val fileOperationUseCase: FileOperationUseCase
) {
    fun observeUseTrash(): Flow<Boolean> =
        settingsRepository.getSettings()
            .map { it.useTrash }
            .distinctUntilChanged()

    /** [toTrash] null follows the user's setting. */
    suspend operator fun invoke(files: List<File>, toTrash: Boolean? = null): FileOperationResult {
        val useTrash = toTrash ?: settingsRepository.getSettings().first().useTrash

        val canUseSoftDeleteForAllFiles = DeletePathPolicy.canUseSoftDelete(
            files.map { it.absolutePath }
        )
        val effectiveSoftDelete = useTrash && canUseSoftDeleteForAllFiles
        
        return fileOperationUseCase.execute(
            FileOperation.Delete(files, softDelete = effectiveSoftDelete)
        )
    }
}
