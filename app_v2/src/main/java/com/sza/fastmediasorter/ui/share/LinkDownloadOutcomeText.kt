package com.sza.fastmediasorter.ui.share

import android.content.Context
import androidx.annotation.StringRes
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.link.QualityFallback
import com.sza.fastmediasorter.domain.usecase.link.LinkAutoDownloadCoordinator
import com.sza.fastmediasorter.domain.usecase.link.streaming.StreamRefusal

// Shared by the in-app result toast and the result notification of the download worker.

@get:StringRes
internal val StreamRefusal.messageRes: Int
    get() = when (this) {
        StreamRefusal.LIVE -> R.string.link_autodownload_error_live_stream
        StreamRefusal.TOO_LONG -> R.string.link_autodownload_error_stream_too_long
        StreamRefusal.TIME_LIMIT -> R.string.link_autodownload_error_timeout
        StreamRefusal.NO_SPACE -> R.string.offload_insufficient_storage
    }

/** The notice that a saved stream differs from the requested quality, or null when it does not. */
internal fun LinkAutoDownloadCoordinator.Result.qualityFallbackText(context: Context): String? {
    val fallback = when (this) {
        is LinkAutoDownloadCoordinator.Result.Saved -> qualityFallback
        is LinkAutoDownloadCoordinator.Result.FellBackToDownloads -> qualityFallback
        is LinkAutoDownloadCoordinator.Result.BatchCompleted -> summary.qualityFallback
        is LinkAutoDownloadCoordinator.Result.Failed -> null
    }
    return when (fallback) {
        is QualityFallback.LargerVideo ->
            context.getString(R.string.link_download_quality_larger_video, fallback.shortSidePx)
        QualityFallback.VideoKept -> context.getString(R.string.link_download_quality_video_kept)
        null -> null
    }
}
