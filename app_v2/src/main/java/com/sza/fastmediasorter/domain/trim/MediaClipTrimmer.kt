package com.sza.fastmediasorter.domain.trim

import android.graphics.Bitmap
import com.sza.fastmediasorter.domain.model.ClipMediaKind
import com.sza.fastmediasorter.domain.model.ClipTrimMetadata
import com.sza.fastmediasorter.domain.model.ClipTrimMode
import com.sza.fastmediasorter.domain.model.ClipTrimRequest
import java.io.File

/** Domain contract for inspecting media files, extracting timeline previews, and cutting clips. */
interface MediaClipTrimmer {
    suspend fun inspect(localFile: File, mediaKind: ClipMediaKind): Result<ClipTrimMetadata>

    fun decideMode(metadata: ClipTrimMetadata, startMs: Long, mediaKind: ClipMediaKind): ClipTrimMode

    suspend fun trim(
        request: ClipTrimRequest,
        mode: ClipTrimMode,
        onProgress: (Int) -> Unit,
    ): Result<ClipTrimMode>

    fun cancel()

    suspend fun extractVideoThumbnails(
        localFile: File,
        count: Int,
        widthPx: Int,
        heightPx: Int,
    ): List<Bitmap>

    suspend fun extractAudioAmplitudes(localFile: File, bucketCount: Int): FloatArray
}
