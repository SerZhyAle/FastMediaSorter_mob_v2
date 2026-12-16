package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.model.ClipTrimDefaults
import com.sza.fastmediasorter.domain.model.ClipTrimSource
import com.sza.fastmediasorter.domain.model.ClipUnavailableReason
import com.sza.fastmediasorter.domain.model.ResolvedClipSource
import com.sza.fastmediasorter.domain.trim.ClipSourceResolver
import com.sza.fastmediasorter.domain.trim.LocalResolvedFile
import com.sza.fastmediasorter.domain.trim.MediaClipTrimmer
import com.sza.fastmediasorter.domain.trim.withMetadata
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject

/** Validates trim eligibility, downloads remote sources if needed, and inspects media tracks. */
class PrepareClipTrimSourceUseCase @Inject constructor(
    private val sourceResolver: ClipSourceResolver,
    private val trimmer: MediaClipTrimmer,
) {
    sealed class Result {
        data class Ready(val resolved: ResolvedClipSource) : Result()
        data class Unavailable(val reason: ClipUnavailableReason) : Result()
    }

    suspend operator fun invoke(
        source: ClipTrimSource,
        onDownloadProgress: (Int) -> Unit,
    ): Result {
        if (source.isLiveStream) {
            return Result.Unavailable(ClipUnavailableReason.LIVE_STREAM)
        }
        var staged: LocalResolvedFile? = null
        return try {
            val resolvedFile = sourceResolver.resolveToLocalFile(
                sourcePath = source.sourcePath,
                displayName = source.displayName,
                fileSize = source.fileSize,
                onProgress = onDownloadProgress,
            ).getOrNull()
            staged = resolvedFile
            if (resolvedFile == null) {
                Timber.w("PrepareClipTrimSource: failed to stage %s", source.sourcePath)
                Result.Unavailable(ClipUnavailableReason.UNREADABLE)
            } else {
                inspectStaged(resolvedFile, source.mediaKind)
            }
        } catch (e: IOException) {
            e.rethrowIfCancellation()
            staged?.let(::cleanupIfTemp)
            Timber.e(e, "PrepareClipTrimSource: IO failure staging %s", source.sourcePath)
            Result.Unavailable(ClipUnavailableReason.UNREADABLE)
        } catch (e: IllegalStateException) {
            e.rethrowIfCancellation()
            staged?.let(::cleanupIfTemp)
            Timber.e(e, "PrepareClipTrimSource: invalid state inspecting %s", source.sourcePath)
            Result.Unavailable(ClipUnavailableReason.UNREADABLE)
        }
    }

    private suspend fun inspectStaged(
        resolvedFile: LocalResolvedFile,
        mediaKind: com.sza.fastmediasorter.domain.model.ClipMediaKind,
    ): Result {
        val metadata = trimmer.inspect(resolvedFile.file, mediaKind).getOrNull()
        return when {
            metadata == null -> {
                Timber.w("PrepareClipTrimSource: inspect failed for %s", resolvedFile.file.name)
                cleanupIfTemp(resolvedFile)
                Result.Unavailable(ClipUnavailableReason.UNREADABLE)
            }
            metadata.durationMs < ClipTrimDefaults.MIN_CLIP_DURATION_MS -> {
                cleanupIfTemp(resolvedFile)
                Result.Unavailable(ClipUnavailableReason.TOO_SHORT)
            }
            else -> Result.Ready(resolvedFile.withMetadata(metadata))
        }
    }

    private fun cleanupIfTemp(staged: LocalResolvedFile) {
        if (staged.isTempCopy) {
            sourceResolver.cleanupTempFile(staged.file)
        }
    }
}
