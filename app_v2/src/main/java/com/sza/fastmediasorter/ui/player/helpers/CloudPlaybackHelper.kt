package com.sza.fastmediasorter.ui.player.helpers

import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.exoplayer.ExoPlayer
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.PathUtils
import com.sza.fastmediasorter.data.common.MediaTypeUtils
import com.sza.fastmediasorter.data.network.datasource.TsPacketFormat
import com.sza.fastmediasorter.domain.usecase.PrepareCloudPlaybackStreamUseCase.CloudPlaybackStreamResult
import com.sza.fastmediasorter.ui.player.VideoPlayerManager
import timber.log.Timber

/**
 * Cloud (Google Drive / OneDrive / Dropbox) network-stream playback.
 *
 * Extension function on [VideoPlayerManager] - extracted to a separate file to reduce
 * per-file CFG complexity for the Kotlin compiler (avoids GC overhead during parallel
 * flavor compilation of the original 1 700-line VideoPlayerManager.kt).
 *
 * Cloud buffer tuning: larger min/max buffers than local/SMB because cloud throughput
 * is variable and HTTP HEAD/redirect latency is higher on first request.
 */
internal suspend fun VideoPlayerManager.playCloudVideo(path: String, playWhenReady: Boolean) {
    val fileId = path.substringAfterLast("/")
    val isAudio = path.substringAfterLast('.', "").lowercase() in MediaTypeUtils.AUDIO_EXTENSIONS
    if (fileId.isEmpty() || fileId == path) {
        Timber.e("VideoPlayerManager: Invalid cloud path, no fileId")
        playerCallback.showError(context.getString(R.string.error_invalid_path))
        return
    }

    Timber.d("VideoPlayerManager: Playing cloud video - fileId=$fileId")
    // Setup runs inside the tracked load; cancelling it here would abort the replacement.
    releasePlayer(cancelPendingLoad = false)

    // FMSAND-5674: the account of the file is acquired here, on a coroutine, because ExoPlayer reopens the
    // stream on its own thread and the data source may only look up a client that is already signed in.
    Timber.d("FMSAND-5674: playback pin named=${prepareCloudPlaybackStream.hasNamedAccount(path)}")
    val dataSourceFactory = when (val prepared = prepareCloudPlaybackStream(path)) {
        is CloudPlaybackStreamResult.Ready -> prepared.dataSourceFactory
        is CloudPlaybackStreamResult.AuthRequired -> {
            playerCallback.showError(
                context.getString(R.string.cloud_auth_required, prepared.providerDisplayName)
            )
            return
        }
    }

    val loadControl = PrefetchLoadControlFactory.build(
        plan = activePrefetchPlan,
        useCloudDefaults = !isAudio,
        isAudio = isAudio,
        useNetworkAudioDefaults = isAudio,
        tag = if (isAudio) "cloud-audio" else "cloud",
        multiplier = prefetchCacheMultiplier
    )

    val audioAttributes = AudioAttributes.Builder()
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .setUsage(C.USAGE_MEDIA)
        .build()

    val cloudUri = PathUtils.safeParseUri(path)
    val routeHint = NetworkPlaybackContainerHint.fromPath(path)
    Timber.d("VideoPlayerManager: Cloud routeHint=$routeHint path=$path")
    val tsFormat: TsPacketFormat = if (routeHint == NetworkPlaybackContainerHint.M2TS_TS_CANDIDATE) {
        dataSourceFactory.detectTsFormatSuspend(cloudUri)
    } else {
        TsPacketFormat.STANDARD_188
    }

    // S0865: detectTsFormatSuspend above may have let a concurrent playVideo() call race through
    // releasePlayer()+assignment while this coroutine was suspended - release any such orphan
    // before this call overwrites the field.
    releaseIfRacedPlayer()

    exoPlayer = ExoPlayer.Builder(context)
        .setRenderersFactory(createPlaybackRenderersFactory(context))
        .setMediaSourceFactory(
            dataSourceFactory.buildBdTsMediaSourceFactory(tsFormat)
        )
        .setLoadControl(loadControl)
        .setAudioAttributes(audioAttributes, true)
        .build()

    exoPlayer?.addListener(loadControl)
    activeExtraPlayerListener = loadControl
    exoPlayer?.addListener(playerListener)
    currentPlayerView?.player = exoPlayer

    val mediaItem = createMediaItem(cloudUri.toString(), path)
    exoPlayer?.setMediaItem(mediaItem)
    exoPlayer?.prepare()
    exoPlayer?.playWhenReady = playWhenReady

    Timber.i("VideoPlayerManager: Cloud video setup complete - fileId=$fileId")
}
