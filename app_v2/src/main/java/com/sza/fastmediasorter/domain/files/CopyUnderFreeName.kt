package com.sza.fastmediasorter.domain.files

import com.sza.fastmediasorter.domain.usecase.FileOperation
import com.sza.fastmediasorter.domain.usecase.FileOperationResult
import com.sza.fastmediasorter.domain.usecase.FileOperationUseCase
import com.sza.fastmediasorter.util.CaptureFileNamer
import java.io.File
import java.io.IOException

private const val MAX_NAME_ATTEMPTS = 100

/** @property file the source after its last rename; its name is the one written when [isCopied]. */
data class FreeNameCopy(val file: File, val result: FileOperationResult) {
    val isCopied: Boolean get() = result is FileOperationResult.Success && result.skippedCount == 0
}

/**
 * S5124: copies [source] into [destinationDir] under [requestedName], or under the first CAPTURE-OUTPUT
 * ordinal the destination does not hold yet. With overwrite off a taken name comes back as a skipped
 * Success, which a caller reading only the result type would take for a written file.
 * [source] is renamed on disk to each attempted name.
 */
suspend fun FileOperationUseCase.copyUnderFreeName(
    source: File,
    destinationDir: File,
    requestedName: String,
    credentialsId: String? = null,
): FreeNameCopy {
    suspend fun attempt(file: File): FreeNameCopy {
        val operation = FileOperation.Copy(
            sources = listOf(file),
            destination = destinationDir,
            overwrite = false,
            sourceCredentialsId = credentialsId,
        )
        return FreeNameCopy(file, execute(operation))
    }

    val taken = mutableSetOf<String>()
    var copy = attempt(source.renamedWithin(requestedName))
    while (copy.isNameTaken() && taken.size < MAX_NAME_ATTEMPTS) {
        taken += copy.file.name
        val next = CaptureFileNamer.nextFreeName(requestedName) { it in taken }
        copy = attempt(copy.file.renamedWithin(next))
    }
    return copy
}

private fun FreeNameCopy.isNameTaken(): Boolean =
    result is FileOperationResult.Success && result.skippedCount > 0

private fun File.renamedWithin(newName: String): File {
    if (name == newName) return this
    val target = File(parentFile, newName)
    if (!renameTo(target)) throw IOException("Cannot rename $path to $newName")
    return target
}
