package com.sza.fastmediasorter.domain.usecase

import android.app.PendingIntent
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.files.copyUnderFreeName
import com.sza.fastmediasorter.domain.model.ClipSaveDestination
import com.sza.fastmediasorter.domain.model.ClipTrimOutcome
import com.sza.fastmediasorter.domain.trim.ClipSourceResolver
import timber.log.Timber
import java.io.File
import java.io.IOException
import javax.inject.Inject

/** Saves a trimmed clip temp file to local, network, or cloud destinations without replacing the original. */
class SaveTrimmedClipUseCase @Inject constructor(
    private val sourceResolver: ClipSourceResolver,
    private val fileOperationUseCase: FileOperationUseCase,
) {
    suspend operator fun invoke(
        tempOutputFile: File,
        requestedFileName: String,
        destination: ClipSaveDestination,
        moveOriginalToTrash: Boolean,
        originalPath: String?,
        askConsent: suspend (PendingIntent) -> Boolean = { false },
    ): ClipTrimOutcome {
        return try {
            val savedName = if (destination.isRemoteOrCloud) {
                saveToRemoteDestination(tempOutputFile, destination.folderPath, requestedFileName)
            } else {
                sourceResolver.saveToLocalFolder(tempOutputFile, destination.folderPath, requestedFileName)
                    .getOrElse { error ->
                        Timber.e(error, "SaveTrimmedClip: local save failed")
                        null
                    }
            }
            buildOutcome(savedName, destination, originalPath.takeIf { moveOriginalToTrash }, askConsent)
        } catch (e: IOException) {
            e.rethrowIfCancellation()
            Timber.e(e, "SaveTrimmedClip: IO failure saving clip")
            ClipTrimOutcome.Failed(e.message)
        } catch (e: IllegalStateException) {
            e.rethrowIfCancellation()
            Timber.e(e, "SaveTrimmedClip: invalid state saving clip")
            ClipTrimOutcome.Failed(e.message)
        } finally {
            sourceResolver.cleanupTempFile(tempOutputFile)
        }
    }

    private suspend fun buildOutcome(
        savedName: String?,
        destination: ClipSaveDestination,
        pathToTrash: String?,
        askConsent: suspend (PendingIntent) -> Boolean,
    ): ClipTrimOutcome = when {
        savedName == null -> ClipTrimOutcome.Failed()
        pathToTrash.isNullOrBlank() -> ClipTrimOutcome.Saved(savedName, destination.displayLabel)
        else -> trashOriginal(savedName, destination, pathToTrash, askConsent)
    }

    private suspend fun saveToRemoteDestination(
        tempOutputFile: File,
        folderPath: String,
        requestedFileName: String,
    ): String? {
        val copy = fileOperationUseCase.copyUnderFreeName(
            source = tempOutputFile,
            destinationDir = File(folderPath),
            requestedName = requestedFileName,
        )
        return when (val result = copy.result) {
            is FileOperationResult.Success -> if (copy.isCopied) copy.file.name else null
            is FileOperationResult.Failure -> {
                Timber.e("SaveTrimmedClip: remote copy failed: %s", result.error)
                null
            }
            is FileOperationResult.AuthenticationRequired -> {
                Timber.w("SaveTrimmedClip: auth required for %s", result.provider)
                null
            }
            else -> null
        }
    }

    private suspend fun trashOriginal(
        savedName: String,
        destination: ClipSaveDestination,
        originalPath: String,
        askConsent: suspend (PendingIntent) -> Boolean,
    ): ClipTrimOutcome {
        val destinationLabel = destination.displayLabel
        // A document tree has no path a player could open.
        val savedPath = "${destination.folderPath.trimEnd('/')}/$savedName"
            .takeUnless { destination.folderPath.startsWith("content:") }
        val operation = FileOperation.Delete(files = listOf(File(originalPath)), softDelete = true)
        return when (val result = fileOperationUseCase.executeWithConsent(operation, askConsent)) {
            is FileOperationResult.Success -> ClipTrimOutcome.Saved(
                savedName,
                destinationLabel,
                originalDeletedForGood = result.softDeleteFallbackPaths.isNotEmpty(),
                originalInSystemTrash = result.systemTrashPaths.isNotEmpty(),
                replacementPath = savedPath,
            )
            is FileOperationResult.PartialSuccess -> ClipTrimOutcome.Saved(savedName, destinationLabel)
            else -> ClipTrimOutcome.SavedOriginalTrashFailed(savedName, destinationLabel)
        }
    }
}
