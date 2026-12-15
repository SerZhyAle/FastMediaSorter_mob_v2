package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.model.ClipMediaKind
import com.sza.fastmediasorter.domain.model.ClipTrimDefaults
import com.sza.fastmediasorter.domain.model.ClipTrimMode
import com.sza.fastmediasorter.domain.model.ClipTrimProgress
import com.sza.fastmediasorter.domain.model.ClipTrimRequest
import com.sza.fastmediasorter.domain.model.ResolvedClipSource
import com.sza.fastmediasorter.domain.trim.ClipSourceResolver
import com.sza.fastmediasorter.domain.trim.MediaClipTrimmer
import timber.log.Timber
import java.io.File
import java.io.IOException
import javax.inject.Inject

/** Cuts the selected range using lossless muxing when possible and re-encoding fallback otherwise. */
class TrimMediaClipUseCase @Inject constructor(
    private val sourceResolver: ClipSourceResolver,
    private val trimmer: MediaClipTrimmer,
) {
    data class TrimOutput(
        val outputFile: File,
        val usedMode: ClipTrimMode,
    )

    suspend operator fun invoke(
        resolved: ResolvedClipSource,
        startMs: Long,
        endMs: Long,
        mediaKind: ClipMediaKind,
        onProgress: (ClipTrimProgress) -> Unit,
    ): Result<TrimOutput> {
        if (endMs - startMs < ClipTrimDefaults.MIN_CLIP_DURATION_MS) {
            return Result.failure(IllegalArgumentException("Clip duration below 1 second"))
        }

        val initialMode = trimmer.decideMode(resolved.metadata, startMs, mediaKind)
        val outputFile = sourceResolver.createTempOutputFile(resolved.metadata.outputExtension)
        val request = ClipTrimRequest(
            sourceFile = resolved.localFile,
            outputFile = outputFile,
            startMs = startMs,
            endMs = endMs,
            mediaKind = mediaKind,
        )

        return try {
            executeWithFallback(request, initialMode, outputFile, onProgress)
        } catch (e: IOException) {
            e.rethrowIfCancellation()
            sourceResolver.cleanupTempFile(outputFile)
            Result.failure(e)
        } catch (e: IllegalStateException) {
            e.rethrowIfCancellation()
            sourceResolver.cleanupTempFile(outputFile)
            Result.failure(e)
        }
    }

    private suspend fun executeWithFallback(
        request: ClipTrimRequest,
        initialMode: ClipTrimMode,
        outputFile: File,
        onProgress: (ClipTrimProgress) -> Unit,
    ): Result<TrimOutput> {
        val fallbackInitially = initialMode == ClipTrimMode.RE_ENCODE
        onProgress(ClipTrimProgress.Trimming(initialMode, 0, fallbackNotice = fallbackInitially))
        val firstAttempt = trimmer.trim(request, initialMode) { percent ->
            onProgress(ClipTrimProgress.Trimming(initialMode, percent, fallbackNotice = fallbackInitially))
        }
        return if (firstAttempt.isSuccess) {
            Result.success(TrimOutput(outputFile, firstAttempt.getOrDefault(initialMode)))
        } else if (initialMode == ClipTrimMode.LOSSLESS) {
            Timber.w(firstAttempt.exceptionOrNull(), "TrimMediaClip: lossless failed, falling back to re-encode")
            outputFile.delete()
            onProgress(ClipTrimProgress.Trimming(ClipTrimMode.RE_ENCODE, 0, fallbackNotice = true))
            val fallback = trimmer.trim(request, ClipTrimMode.RE_ENCODE) { percent ->
                onProgress(ClipTrimProgress.Trimming(ClipTrimMode.RE_ENCODE, percent, fallbackNotice = true))
            }
            fallback.fold(
                onSuccess = { used -> Result.success(TrimOutput(outputFile, used)) },
                onFailure = { error ->
                    sourceResolver.cleanupTempFile(outputFile)
                    Result.failure(error)
                },
            )
        } else {
            sourceResolver.cleanupTempFile(outputFile)
            Result.failure(firstAttempt.exceptionOrNull() ?: IllegalStateException("Trim failed"))
        }
    }
}
