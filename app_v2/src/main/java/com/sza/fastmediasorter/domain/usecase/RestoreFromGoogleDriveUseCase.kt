package com.sza.fastmediasorter.domain.usecase

import android.content.Context
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.cloud.CloudFile
import com.sza.fastmediasorter.data.cloud.CloudResult
import com.sza.fastmediasorter.data.cloud.GoogleDriveRestClient
import com.sza.fastmediasorter.domain.model.SettingsBackupDocument
import com.sza.fastmediasorter.domain.model.SettingsRestoreMode
import com.sza.fastmediasorter.domain.model.SettingsRestorePreview
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.ByteArrayOutputStream
import javax.inject.Inject

/**
 * Restores settings and resources from Google Drive backup.
 * Delegates the actual apply to the shared [ApplyBackupPayloadUseCase] (S0406) so the local-file
 * and Drive restore paths behave identically.
 */
class RestoreFromGoogleDriveUseCase @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val googleDriveClient: GoogleDriveRestClient,
    private val applyBackupPayloadUseCase: ApplyBackupPayloadUseCase
) {
    companion object {
        private const val FOLDER_NAME = "FastMediaSorter"
        private const val FILE_NAME_PREFIX = "backup_"
    }

    /** Result of a restore operation. */
    data class RestoreResult(
        val settingsRestored: Boolean,
        val resourcesAdded: Int,
        val resourcesSkipped: Int,
        val resourcesNeedingAuth: Int,
        val favoritesAdded: Int = 0,
        val favoritesSkipped: Int = 0
    )

    /**
     * Downloads and checks the latest backup and says what it holds, for the confirmation dialog.
     */
    suspend fun getBackupInfo(): Result<SettingsRestorePreview> = withContext(Dispatchers.IO) {
        try {
            if (!googleDriveClient.isAuthenticated()) {
                return@withContext Result.failure(Exception("Not authenticated with Google Drive"))
            }

            val document = downloadAndParseBackup()
                ?: return@withContext Result.failure(Exception("No backup found"))

            Result.success(applyBackupPayloadUseCase.preview(document))
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "Failed to get backup info")
            Result.failure(e)
        }
    }

    /**
     * Performs the full restore: settings per [mode], resources appended with dedup.
     */
    suspend operator fun invoke(
        mode: SettingsRestoreMode = SettingsRestoreMode.REPLACE
    ): Result<RestoreResult> = withContext(Dispatchers.IO) {
        try {
            if (!googleDriveClient.isAuthenticated()) {
                return@withContext Result.failure(Exception("Not authenticated with Google Drive"))
            }

            val document = downloadAndParseBackup()
                ?: return@withContext Result.failure(Exception("No backup found"))

            // Shared applier owns version check, settings/resources/favorites/scheduled-ops merge,
            // plus the new secret sections (network credentials, saved site authorizations).
            val summary = applyBackupPayloadUseCase(document, mode)

            Timber.i(
                "RestoreGDrive complete: %d added, %d updated, %d need auth, %d favorites",
                summary.resourcesAdded,
                summary.resourcesUpdated,
                summary.resourcesNeedingAuth,
                summary.favoritesAdded
            )

            Result.success(
                RestoreResult(
                    settingsRestored = summary.settingsRestored,
                    resourcesAdded = summary.resourcesAdded,
                    resourcesSkipped = summary.resourcesUpdated,
                    resourcesNeedingAuth = summary.resourcesNeedingAuth,
                    favoritesAdded = summary.favoritesAdded,
                    favoritesSkipped = summary.favoritesSkipped
                )
            )
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "Restore from Google Drive failed")
            Result.failure(e)
        }
    }

    private suspend fun downloadAndParseBackup(): SettingsBackupDocument? {
        val folderResult = googleDriveClient.findFolderByName(FOLDER_NAME)
        val folderId = (folderResult as? CloudResult.Success)?.data?.id
        val file = folderId?.let { id ->
            listAllFiles(id)
                .filter { it.name.startsWith(FILE_NAME_PREFIX) && it.name.endsWith(".json") }
                .maxByOrNull { it.modifiedDate }
        }
        return file?.let { downloadBackupFile(it) }
    }

    private suspend fun downloadBackupFile(file: CloudFile): SettingsBackupDocument? {
        BackupPayloadReader.requireSize(file.size)
        val outputStream = ByteArrayOutputStream()
        return when (val downloadResult = googleDriveClient.downloadFile(file.id, outputStream, null)) {
            is CloudResult.Success -> {
                val bytes = outputStream.toByteArray()
                BackupPayloadReader.requireSize(bytes.size.toLong())
                val json = SharedSettingsBackupCodec.decodeUtf8Strict(bytes)
                BackupPayloadReader.parseDocument(json)
            }
            is CloudResult.Error -> {
                Timber.e("Download failed: ${downloadResult.message}")
                null
            }
        }
    }

    /**
     * S3665: every page of the folder. The listing is ordered by name ascending and backup names
     * sort by date, so reading page one alone hides the newest backups once the folder passes a page.
     * A failed page ends the walk and keeps the pages already read.
     */
    private suspend fun listAllFiles(folderId: String): List<CloudFile> {
        val files = mutableListOf<CloudFile>()
        var pageToken: String? = null
        do {
            pageToken = when (val page = googleDriveClient.listFiles(folderId, pageToken)) {
                is CloudResult.Success -> {
                    files += page.data.first
                    page.data.second
                }
                is CloudResult.Error -> {
                    Timber.w("Backup folder listing failed: %s", page.message)
                    null
                }
            }
        } while (pageToken != null)
        return files
    }
}
