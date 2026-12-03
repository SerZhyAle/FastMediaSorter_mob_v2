package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.data.capture.SaveResult
import java.io.File
import javax.inject.Inject

/**
 * Puts what the mirror captures where the capture screen would have put it (strategic S1924 6.1, owner
 * decision 2026-09-05), through the same [SaveCapturedMediaUseCase] chain, so a selfie taken here is
 * not hunted for somewhere else. The mirror carries no transfer backend: uploads stay off, and a
 * network destination is reported as unavailable.
 */
class SaveMirrorCaptureUseCase @Inject constructor(
    private val saveCapturedMedia: SaveCapturedMediaUseCase,
) {

    suspend operator fun invoke(tempFile: File, isVideo: Boolean): MirrorSaveOutcome {
        val saved = saveCapturedMedia(tempFile, isVideo, allowUpload = false)
        return MirrorSaveOutcome(saved = saved.result is SaveResult.Success, fallback = saved.fallback)
    }
}

/** How a mirror capture ended; [fallback] is set when it was saved somewhere other than the first choice. */
data class MirrorSaveOutcome(val saved: Boolean, val fallback: CaptureSaveFallback? = null)
