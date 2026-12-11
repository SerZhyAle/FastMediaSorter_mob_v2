package com.sza.fastmediasorter.domain.usecase

import android.content.Context
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.util.PathUtils
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.network.FtpFileOperationHandler
import com.sza.fastmediasorter.data.network.SftpFileOperationHandler
import com.sza.fastmediasorter.data.network.SmbFileOperationHandler
import com.sza.fastmediasorter.domain.model.ImageEditPlan
import com.sza.fastmediasorter.domain.stats.EditKind
import com.sza.fastmediasorter.domain.stats.StatsEvent
import com.sza.fastmediasorter.domain.stats.StatsSink
import com.sza.fastmediasorter.util.image.SafImageDocumentTransport
import com.sza.fastmediasorter.utils.SafHelper
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import javax.inject.Inject

/**
 * Use case for editing network images (SMB/S/FTP) and document-tree images (`content://` of a folder
 * added through the system picker, S5334).
 * Downloads image to temp folder, applies transformation, uploads back
 *
 * Supports:
 * - Rotate (via RotateImageUseCase)
 * - Flip (via FlipImageUseCase)
 * - Filters: Grayscale, Sepia, Negative (via ApplyImageFilterUseCase)
 * - Adjustments: Brightness, Contrast, Saturation (via AdjustImageUseCase)
 * - A whole edit plan in one pass (via ApplyImageEditPlanUseCase)
 */
// LongParameterList: DI aggregator - one collaborator per transport and per transform, plus the injected
// dispatcher (S3844); a params object would hide the wiring without reducing real coupling.
@Suppress("LongParameterList")
class NetworkImageEditUseCase @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val rotateImageUseCase: RotateImageUseCase,
    private val flipImageUseCase: FlipImageUseCase,
    private val applyImageFilterUseCase: ApplyImageFilterUseCase,
    private val adjustImageUseCase: AdjustImageUseCase,
    private val smbFileOperationHandler: SmbFileOperationHandler,
    private val sftpFileOperationHandler: SftpFileOperationHandler,
    private val ftpFileOperationHandler: FtpFileOperationHandler,
    // S0482: usage-statistics sink. Fire-and-forget; no-ops when collection is disabled.
    private val statsSink: StatsSink,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    private val documents = SafImageDocumentTransport(context)

    // Built here, not injected: the constructor is already past the detekt parameter ceiling, and this
    // pass records no stats.
    private val applyImageEditPlanUseCase = ApplyImageEditPlanUseCase(context, statsSink, ioDispatcher)

    sealed class EditOperation {
        data class Rotate(val angle: Float) : EditOperation()
        data class Flip(val direction: FlipImageUseCase.FlipDirection) : EditOperation()
        data class Filter(val filterType: ApplyImageFilterUseCase.FilterType) : EditOperation()
        data class Adjust(val adjustments: AdjustImageUseCase.Adjustments) : EditOperation()
        data class Plan(val plan: ImageEditPlan) : EditOperation()
    }

    sealed class EditProgress {
        object Downloading : EditProgress()
        data class Downloaded(val tempFilePath: String) : EditProgress()
        object Editing : EditProgress()
        object Uploading : EditProgress()
        object Completed : EditProgress()

        /** A copy was written beside a document-tree original; [path] is its real URI, a provider may rename. */
        data class CopySaved(val path: String) : EditProgress()
        data class Error(val message: String, val exception: Throwable? = null) : EditProgress()
    }

    /**
     * Edit network image with specified operation
     * @param networkPath full network path (smb://, sftp://, ftp://)
     * @param operation edit operation (rotate or flip)
     * @param progressCallback callback for progress updates (optional)
     * @param copyName name for the result beside the original; null replaces the original
     * @return Result with success/failure
     */
    suspend fun execute(
        networkPath: String,
        operation: EditOperation,
        progressCallback: ((EditProgress) -> Unit)? = null,
        copyName: String? = null,
    ): Result<Unit> = withContext(ioDispatcher) {
        var tempFile: File? = null
        var copyFile: File? = null

        try {
            // Validate network path
            if (!isEditableSource(networkPath)) {
                return@withContext Result.failure(
                    IllegalArgumentException("Not a network path: $networkPath")
                )
            }

            Timber.d("NetworkImageEdit: Starting edit for $networkPath")

            // Step 1: Download to temp folder
            progressCallback?.invoke(EditProgress.Downloading)
            tempFile = downloadToTemp(networkPath)

            if (tempFile == null || !tempFile.exists()) {
                return@withContext Result.failure(
                    Exception("Failed to download network image to temp")
                )
            }

            Timber.d("NetworkImageEdit: Downloaded to ${tempFile.absolutePath}")
            progressCallback?.invoke(EditProgress.Downloaded(tempFile.absolutePath))

            // Step 2: Apply transformation.
            // S0482: suppress the leaf use-case's metric here - the edit only counts once the
            // upload lands below, otherwise a failed upload would over-count a save that never happened.
            progressCallback?.invoke(EditProgress.Editing)
            copyFile = if (copyName != null) File(tempFile.parentFile, copyName) else null
            val copyPath = copyFile?.absolutePath
            val editResult = when (operation) {
                is EditOperation.Rotate -> {
                    rotateImageUseCase.execute(tempFile.absolutePath, operation.angle, false, copyPath)
                }
                is EditOperation.Flip -> {
                    flipImageUseCase.execute(tempFile.absolutePath, operation.direction, false, copyPath)
                }
                is EditOperation.Filter -> {
                    applyImageFilterUseCase.execute(tempFile.absolutePath, operation.filterType, false, copyPath)
                }
                is EditOperation.Adjust -> {
                    adjustImageUseCase.execute(tempFile.absolutePath, operation.adjustments, false, copyPath)
                }
                is EditOperation.Plan -> {
                    applyImageEditPlanUseCase.execute(tempFile.absolutePath, operation.plan, false, copyPath)
                }
            }

            if (editResult.isFailure) {
                return@withContext Result.failure(
                    editResult.exceptionOrNull() ?: Exception("Edit operation failed")
                )
            }

            Timber.d("NetworkImageEdit: Edit operation completed")

            // Step 3: Upload back to network location
            progressCallback?.invoke(EditProgress.Uploading)
            val uploadSuccess = writeBack(copyFile ?: tempFile, networkPath, copyFile == null, progressCallback)

            if (!uploadSuccess) {
                return@withContext Result.failure(
                    Exception("Failed to upload edited image back to network")
                )
            }

            Timber.i("NetworkImageEdit: Successfully edited and uploaded $networkPath")
            // S0482: the remote save landed - count exactly one image edit.
            statsSink.record(StatsEvent.Edit(EditKind.IMAGE_EDIT))
            progressCallback?.invoke(EditProgress.Completed)

            Result.success(Unit)
        } catch (e: Exception) {
            Timber.e(e, "NetworkImageEdit: Failed to edit $networkPath")
            progressCallback?.invoke(EditProgress.Error(e.message ?: "Unknown error", e))
            Result.failure(e)
        } finally {
            // Step 4: Cleanup temp file
            listOfNotNull(tempFile, copyFile).forEach { file ->
                if (file.exists()) {
                    try {
                        file.delete()
                        Timber.d("NetworkImageEdit: Cleaned up temp file ${file.absolutePath}")
                    } catch (e: Exception) {
                        Timber.w(e, "NetworkImageEdit: Failed to delete temp file")
                    }
                }
            }
        }
    }

    // S1028: cloud excluded - this use case handles only SMB/SFTP/FTP downloads/uploads.
    private fun isNetworkPath(path: String): Boolean =
        PathUtils.isNetworkPath(path, includeCloud = false)

    private fun isEditableSource(path: String): Boolean = isNetworkPath(path) || SafHelper.isContentUri(path)

    private suspend fun writeBack(
        edited: File,
        sourcePath: String,
        overwrite: Boolean,
        progressCallback: ((EditProgress) -> Unit)?,
    ): Boolean = if (SafHelper.isContentUri(sourcePath)) {
        saveToDocument(edited, sourcePath, overwrite, progressCallback)
    } else {
        uploadFromTemp(edited, sourcePath, overwrite)
    }

    private suspend fun downloadToTemp(networkPath: String): File? {
        // Create temp directory in app cache
        val tempDir = File(context.cacheDir, "network_image_edit")
        if (!tempDir.exists()) {
            tempDir.mkdirs()
        }

        // Use original filename (handlers will create file with this name in tempDir). A document URI ends
        // in an encoded document id, so its name comes from the provider; the extension steers the encoder.
        val isDocument = SafHelper.isContentUri(networkPath)
        val fileName = if (isDocument) documents.displayName(networkPath) else networkPath.substringAfterLast('/')
        val tempFile = File(tempDir, fileName)

        return try {
            when {
                isDocument -> {
                    documents.stage(networkPath, tempFile)
                    tempFile
                }
                networkPath.startsWith("smb://") -> {
                    // Use SMB handler to download
                    val sourceFile = object : File(networkPath) {
                        override fun getAbsolutePath(): String = networkPath
                        override fun getPath(): String = networkPath
                    }

                    val copyOperation = FileOperation.Copy(
                        sources = listOf(sourceFile),
                        destination = tempDir,
                        overwrite = true
                    )

                    when (smbFileOperationHandler.executeCopy(copyOperation)) {
                        is FileOperationResult.Success -> tempFile
                        else -> {
                            Timber.e("SMB download failed for $networkPath")
                            null
                        }
                    }
                }
                networkPath.startsWith("sftp://") -> {
                    // Use SFTP handler to download
                    val sourceFile = object : File(networkPath) {
                        override fun getAbsolutePath(): String = networkPath
                        override fun getPath(): String = networkPath
                    }

                    val copyOperation = FileOperation.Copy(
                        sources = listOf(sourceFile),
                        destination = tempDir,
                        overwrite = true
                    )

                    when (sftpFileOperationHandler.executeCopy(copyOperation)) {
                        is FileOperationResult.Success -> tempFile
                        else -> {
                            Timber.e("SFTP download failed for $networkPath")
                            null
                        }
                    }
                }
                networkPath.startsWith("ftp://") -> {
                    // Use FTP handler to download
                    val sourceFile = object : File(networkPath) {
                        override fun getAbsolutePath(): String = networkPath
                        override fun getPath(): String = networkPath
                    }

                    val copyOperation = FileOperation.Copy(
                        sources = listOf(sourceFile),
                        destination = tempDir,
                        overwrite = true
                    )

                    when (ftpFileOperationHandler.executeCopy(copyOperation)) {
                        is FileOperationResult.Success -> tempFile
                        else -> {
                            Timber.e("FTP download failed for $networkPath")
                            null
                        }
                    }
                }
                else -> {
                    Timber.e("Unsupported network protocol: $networkPath")
                    null
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "Failed to download network image: $networkPath")
            null
        }
    }

    /** Overwrites the document, or places the copy beside it and reports the copy's real URI. */
    private suspend fun saveToDocument(
        edited: File,
        documentPath: String,
        overwrite: Boolean,
        progressCallback: ((EditProgress) -> Unit)?,
    ): Boolean = try {
        if (overwrite) {
            documents.overwrite(documentPath, edited)
        } else {
            progressCallback?.invoke(EditProgress.CopySaved(documents.placeBeside(documentPath, edited, edited.name)))
        }
        true
    } catch (e: Exception) {
        e.rethrowIfCancellation()
        Timber.e(e, "Failed to save the edited image into the document: $documentPath")
        false
    }

    private suspend fun uploadFromTemp(tempFile: File, networkPath: String, overwrite: Boolean): Boolean {
        return try {
            // Extract destination directory from network path
            val networkDir = networkPath.substringBeforeLast('/')
            val destinationFolder = object : File(networkDir) {
                override fun getAbsolutePath(): String = networkDir
                override fun getPath(): String = networkDir
            }
            val copyOperation = FileOperation.Copy(
                sources = listOf(tempFile),
                destination = destinationFolder,
                overwrite = overwrite
            )
            val result = when {
                networkPath.startsWith("smb://") -> smbFileOperationHandler.executeCopy(copyOperation)
                networkPath.startsWith("sftp://") -> sftpFileOperationHandler.executeCopy(copyOperation)
                networkPath.startsWith("ftp://") -> ftpFileOperationHandler.executeCopy(copyOperation)
                else -> null
            }
            // A taken copy name is reported as a success with one skipped file.
            val uploaded = result is FileOperationResult.Success && result.skippedCount == 0
            if (!uploaded) Timber.e("Upload of the edited image failed for $networkPath")
            uploaded
        } catch (e: Exception) {
            Timber.e(e, "Failed to upload edited image: $networkPath")
            false
        }
    }
}
