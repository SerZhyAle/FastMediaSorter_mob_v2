package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.data.local.staging.LocalStagingRegistry
import com.sza.fastmediasorter.domain.files.FileNameConflictResolver
import com.sza.fastmediasorter.domain.files.FreeNameCopy
import com.sza.fastmediasorter.domain.files.copyUnderFreeName
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.stats.EditKind
import com.sza.fastmediasorter.domain.stats.StatsEvent
import com.sza.fastmediasorter.domain.stats.StatsSink
import timber.log.Timber
import java.io.File
import javax.inject.Inject

/**
 * S0189: commits an edited text note to its final destination.
 *
 * - LOCAL note (not in staging registry): write content directly to [currentLocalFile] parent,
 *   applying conflict resolution if needed.
 * - NETWORK-STAGED note (found in staging registry): rewrite the local staging file, then
 *   issue a [FileOperation.Copy] to upload it via the [FileOperationUseCase] pipeline.
 *   On remote failure, the local staging file is preserved so the user can retry.
 *   The registry entry survives the upload; only the file this session uploaded is overwritten.
 */
class SaveTextNoteUseCase @Inject constructor(
    private val fileOperationUseCase: FileOperationUseCase,
    private val stagingRegistry: LocalStagingRegistry,
    private val resourceRepository: ResourceRepository,
    // S0473: usage-statistics sink. Fire-and-forget; no-ops when collection is disabled.
    private val statsSink: StatsSink
) {

    data class SaveOutcome(
        val finalName: String,
        val renamedDueToConflict: Boolean,
        val isLocalSaveOnly: Boolean,
        val remoteFailureMessage: String? = null,
        val finalPath: String,
        // Network note only: the staging path the editor stays bound to, so the next Save uploads again.
        val editableLocalPath: String? = null,
    )

    suspend operator fun invoke(
        currentLocalFile: File,
        intendedName: String,
        content: String
    ): Result<SaveOutcome> {
        val result = saveInternal(currentLocalFile, intendedName, content)
        // S0473: one text note saved. A network save that fell back to local-only still produced a
        // saved file (Result.success), so it counts.
        if (result.isSuccess) statsSink.record(StatsEvent.Edit(EditKind.NOTE))
        return result
    }

    private suspend fun saveInternal(
        currentLocalFile: File,
        intendedName: String,
        content: String
    ): Result<SaveOutcome> {
        return try {
            val stagedNote = stagingRegistry.lookup(currentLocalFile)

            // S0189: LOCAL_DEFERRED = file was never created on disk; write directly to the
            // intended target inside the LOCAL resource directory, then drop the registry entry.
            if (stagedNote != null && stagedNote.location == LocalStagingRegistry.Location.LOCAL_DEFERRED) {
                val parentDir = File(stagedNote.targetParentPath)
                val (finalName, renamed) = FileNameConflictResolver.resolveLocal(parentDir, intendedName)
                val targetFile = File(parentDir, finalName)
                targetFile.writeText(content, Charsets.UTF_8)
                stagingRegistry.unregister(currentLocalFile)

                val outcome = SaveOutcome(
                    finalName = finalName,
                    renamedDueToConflict = renamed,
                    isLocalSaveOnly = true,
                    finalPath = targetFile.absolutePath
                )
                return Result.success(outcome)
            }

            if (stagedNote == null) {
                // Pure-local save: overwrite in place or resolve conflict in parent dir
                val parentDir = currentLocalFile.parentFile
                    ?: return Result.failure(IllegalStateException("Parent dir is null for ${currentLocalFile.absolutePath}"))

                // CAPTURE-OUTPUT rule 8: saving a note under its own name overwrites it in place;
                // only a different, already-taken name gets an ordinal.
                val (finalName, renamed) = if (intendedName == currentLocalFile.name) {
                    Pair(intendedName, false)
                } else {
                    FileNameConflictResolver.resolveLocal(parentDir, intendedName)
                }
                val targetFile = File(parentDir, finalName)

                targetFile.writeText(content, Charsets.UTF_8)
                // Delete old file if the name changed
                if (currentLocalFile.name != finalName && currentLocalFile.exists()) {
                    currentLocalFile.delete()
                }

                val outcome = SaveOutcome(
                    finalName = finalName,
                    renamedDueToConflict = renamed,
                    isLocalSaveOnly = true,
                    finalPath = targetFile.absolutePath
                )
                Result.success(outcome)

            } else {
                Result.success(saveNetworkStagedNote(currentLocalFile, intendedName, content, stagedNote))
            }
        } catch (e: Exception) {
            Timber.e(e, "SaveTextNoteUseCase failed")
            Result.failure(e)
        }
    }

    private suspend fun saveNetworkStagedNote(
        currentLocalFile: File,
        intendedName: String,
        content: String,
        stagedNote: LocalStagingRegistry.StagedEntry,
    ): SaveOutcome {
        val stagingDir = checkNotNull(currentLocalFile.parentFile) { "Staging dir is null" }
        // The staging file may be absent: creation is deferred and a successful upload deletes it.
        // writeText below creates it before the upload step.
        val stagingFile = if (currentLocalFile.name != intendedName) {
            File(stagingDir, intendedName).also { currentLocalFile.renameTo(it) }
        } else {
            currentLocalFile
        }
        stagingFile.writeText(content, Charsets.UTF_8)

        val upload = upload(stagingFile, intendedName, stagedNote)
        val writtenFile = upload.file
        val writtenName = writtenFile.name
        if (upload.isCopied) writtenFile.delete()

        // The entry follows the file under both results: without it the next Save of this session
        // reads as a plain local file and never reaches the server.
        stagingRegistry.unregister(currentLocalFile)
        stagingRegistry.register(
            file = writtenFile,
            targetResourceId = stagedNote.targetResourceId,
            targetParentPath = stagedNote.targetParentPath,
            intendedName = if (upload.isCopied) writtenName else intendedName,
            kind = stagedNote.kind,
            location = stagedNote.location,
            uploadedName = if (upload.isCopied) writtenName else stagedNote.uploadedName,
        )

        return SaveOutcome(
            finalName = writtenName,
            renamedDueToConflict = upload.isCopied && writtenName != intendedName,
            isLocalSaveOnly = !upload.isCopied,
            remoteFailureMessage = if (upload.isCopied) null else upload.result.toString(),
            finalPath = if (upload.isCopied) {
                "${stagedNote.targetParentPath}/$writtenName"
            } else {
                writtenFile.absolutePath
            },
            editableLocalPath = writtenFile.absolutePath,
        )
    }

    // Only the file this session uploaded itself may be replaced; any other one keeps its name.
    private suspend fun upload(
        stagingFile: File,
        name: String,
        stagedNote: LocalStagingRegistry.StagedEntry,
    ): FreeNameCopy {
        val credentialsId = resourceRepository.getResourceById(stagedNote.targetResourceId)?.credentialsId
        val destination = File(stagedNote.targetParentPath)
        if (stagedNote.uploadedName != name) {
            return fileOperationUseCase.copyUnderFreeName(stagingFile, destination, name, credentialsId)
        }
        val replaceOp = FileOperation.Copy(
            sources = listOf(stagingFile),
            destination = destination,
            overwrite = true,
            sourceCredentialsId = credentialsId,
        )
        return FreeNameCopy(stagingFile, fileOperationUseCase.execute(replaceOp))
    }
}
