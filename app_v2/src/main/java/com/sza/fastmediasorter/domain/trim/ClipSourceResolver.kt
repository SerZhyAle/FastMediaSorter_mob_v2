package com.sza.fastmediasorter.domain.trim

import com.sza.fastmediasorter.domain.model.ResolvedClipSource
import java.io.File

/** Domain contract for staging remote/content sources locally and saving finished local clips. */
interface ClipSourceResolver {
    suspend fun resolveToLocalFile(
        sourcePath: String,
        displayName: String,
        fileSize: Long,
        onProgress: (Int) -> Unit,
    ): Result<LocalResolvedFile>

    fun createTempOutputFile(extension: String): File

    suspend fun saveToLocalFolder(
        tempOutputFile: File,
        folderPath: String,
        fileName: String,
    ): Result<String>

    fun cleanupTempFile(file: File?)

    fun resolveSameFolderPath(sourcePath: String): String?
}

data class LocalResolvedFile(
    val file: File,
    val isTempCopy: Boolean,
)

fun LocalResolvedFile.withMetadata(
    metadata: com.sza.fastmediasorter.domain.model.ClipTrimMetadata,
): ResolvedClipSource = ResolvedClipSource(
    localFile = file,
    isTempCopy = isTempCopy,
    metadata = metadata,
)
