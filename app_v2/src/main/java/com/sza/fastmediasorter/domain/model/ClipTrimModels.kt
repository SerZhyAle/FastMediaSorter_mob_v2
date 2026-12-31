package com.sza.fastmediasorter.domain.model

import java.io.File
import java.util.Locale

enum class ClipMediaKind {
    VIDEO,
    AUDIO,
}

enum class ClipTrimMode {
    LOSSLESS,
    RE_ENCODE,
}

enum class ClipUnavailableReason {
    LIVE_STREAM,
    TOO_SHORT,
    UNREADABLE,
}

data class ClipTrimMetadata(
    val durationMs: Long,
    val supportsLosslessContainer: Boolean,
    val keyframePositionsMs: List<Long>,
    val videoMimeType: String? = null,
    val audioMimeType: String? = null,
    val outputExtension: String,
    val hasSubtitleTracks: Boolean = false,
)

data class ClipTrimSource(
    val sourcePath: String,
    val displayName: String,
    val mediaKind: ClipMediaKind,
    val fileSize: Long = 0L,
    val isLiveStream: Boolean = false,
    val resourceId: Long? = null,
    val canTrashOriginal: Boolean = false,
)

data class ResolvedClipSource(
    val localFile: File,
    val isTempCopy: Boolean,
    val metadata: ClipTrimMetadata,
)

data class ClipTrimRequest(
    val sourceFile: File,
    val outputFile: File,
    val startMs: Long,
    val endMs: Long,
    val mediaKind: ClipMediaKind,
)

data class ClipSaveDestination(
    val folderPath: String,
    val displayLabel: String,
    val isRemoteOrCloud: Boolean,
)

sealed class ClipTrimProgress {
    data class Preparing(val percent: Int) : ClipTrimProgress()
    data class Trimming(
        val mode: ClipTrimMode,
        val percent: Int,
        val fallbackNotice: Boolean = false,
    ) : ClipTrimProgress()

    data object Uploading : ClipTrimProgress()
    data class Completed(val outcome: ClipTrimOutcome) : ClipTrimProgress()
    data class Failed(val errorMessage: String? = null) : ClipTrimProgress()
}

sealed class ClipTrimOutcome {
    data class Saved(
        val savedName: String,
        val destinationLabel: String,
        // Android removed the original itself, so it is not in the trash.
        val originalDeletedForGood: Boolean = false,
        val originalInSystemTrash: Boolean = false,
        // Set when the original left its place: the screen that showed it has to open this file instead.
        val replacementPath: String? = null,
    ) : ClipTrimOutcome()

    data class SavedOriginalTrashFailed(
        val savedName: String,
        val destinationLabel: String,
    ) : ClipTrimOutcome()

    data class Failed(val errorMessage: String? = null) : ClipTrimOutcome()
}

object ClipTrimDefaults {
    const val MIN_CLIP_DURATION_MS = 1000L
    const val LOSSLESS_KEYFRAME_TOLERANCE_MS = 500L
    const val MAX_PROGRESS_PERCENT = 100
    const val DEFAULT_SUFFIX = "_trim"
    private const val MS_PER_SECOND = 1000L
    private const val SECONDS_PER_MINUTE = 60L
    private const val SECONDS_PER_HOUR = 3600L

    fun buildDefaultTrimName(sourceName: String, preferredExtension: String): String {
        val cleanName = sourceName.trim().ifEmpty { "clip" }
        val dotIndex = cleanName.lastIndexOf('.')
        val base = if (dotIndex > 0) cleanName.substring(0, dotIndex) else cleanName
        val existingExt = if (dotIndex > 0 && dotIndex < cleanName.lastIndex) {
            cleanName.substring(dotIndex + 1).lowercase(Locale.ROOT)
        } else {
            ""
        }
        val normalizedExt = preferredExtension.trimStart('.').lowercase(Locale.ROOT)
            .ifEmpty { existingExt.ifEmpty { "mp4" } }
        val finalBase = if (base.endsWith(DEFAULT_SUFFIX)) base else "$base$DEFAULT_SUFFIX"
        return "$finalBase.$normalizedExt"
    }

    fun formatTrimDuration(durationMs: Long): String {
        val safeMs = durationMs.coerceAtLeast(0L)
        val totalSeconds = safeMs / MS_PER_SECOND
        val hours = totalSeconds / SECONDS_PER_HOUR
        val minutes = (totalSeconds % SECONDS_PER_HOUR) / SECONDS_PER_MINUTE
        val seconds = totalSeconds % SECONDS_PER_MINUTE
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }
}
