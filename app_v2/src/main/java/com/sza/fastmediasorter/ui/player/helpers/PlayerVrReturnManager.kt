package com.sza.fastmediasorter.ui.player.helpers

import androidx.core.view.isVisible
import androidx.media3.common.C
import com.github.chrisbanes.photoview.PhotoView
import com.google.android.material.snackbar.Snackbar
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.xr.PlayerStateSnapshot
import com.sza.fastmediasorter.core.xr.VrLaunchInput
import com.sza.fastmediasorter.core.xr.VrLaunchPayloadHolder
import com.sza.fastmediasorter.core.xr.VrLaunchResult
import com.sza.fastmediasorter.core.xr.VrPanelReturnTarget
import com.sza.fastmediasorter.ui.player.PlayerActivity
import com.sza.fastmediasorter.ui.player.PlayerViewModel
import timber.log.Timber

/**
 * Puts the flat player back where an immersive session ended.
 *
 * Each piece waits for the moment it can hold. The screen mode needs only the file to be current. The
 * position needs a built player, and it has to come after the seek to the stored position that every
 * start makes. The zoom needs the picture on screen, because PhotoView drops it with every new drawable.
 */
internal class PlayerVrReturnManager(
    private val activity: PlayerActivity,
    private val viewModel: PlayerViewModel,
    private val payloadHolder: VrLaunchPayloadHolder,
    private val onRetry: () -> Unit,
) {
    private var pendingScreen: Pair<VrPanelReturnTarget.Player, VrLaunchResult>? = null
    private var pendingVideo: VrPanelReturnTarget.Player? = null
    private var pendingPhoto: VrPanelReturnTarget.Player? = null

    /** Set once the returned file has been on screen, so that leaving it ends the restore. */
    private var arrivedPath: String? = null

    /** The file the headset session was showing, when this player is the way back from one. */
    var returnedFilePath: String? = null
        private set

    fun consumeReturnIntent() {
        val intent = activity.intent
        val result = payloadHolder.consume<VrLaunchResult>(
            intent.getStringExtra(VrLaunchInput.EXTRA_LAUNCH_RESULT_TOKEN)
        )
        val target = payloadHolder.consume<VrPanelReturnTarget>(
            intent.getStringExtra(VrLaunchInput.EXTRA_RETURN_TARGET_TOKEN)
        ) as? VrPanelReturnTarget.Player
        intent.removeExtra(VrLaunchInput.EXTRA_LAUNCH_RESULT_TOKEN)
        intent.removeExtra(VrLaunchInput.EXTRA_RETURN_TARGET_TOKEN)
        if (result == null || target == null) return

        returnedFilePath = target.sourceFilePath
        pendingScreen = target to result
        // A session that failed never showed the file, so there is no reached state to put back.
        if (result == VrLaunchResult.CompletedNormally || result == VrLaunchResult.CancelledByUser) {
            pendingVideo = target
            pendingPhoto = target.takeIf { it.snapshot.photoZoom > FITTED_ZOOM }
        }
    }

    fun onCurrentFile(path: String) {
        val screen = pendingScreen
        if (screen != null && path == screen.first.sourceFilePath) {
            pendingScreen = null
            arrivedPath = path
            restoreScreenMode(screen.first.snapshot)
            reportFailure(screen.second)
        } else if (arrivedPath != null && path != arrivedPath) {
            arrivedPath = null
            pendingVideo = null
            pendingPhoto = null
        }
    }

    /**
     * Play or pause is decided by the launch intent and the speed by the saved setting, both before
     * this runs, so only the position and the volume are left to restore.
     */
    fun onVideoPlayerBuilt() {
        val snapshot = pendingVideo?.takeIf(::isCurrent)?.snapshot
        val player = activity._videoPlayerManager?.getPlayer()
        if (snapshot == null || player == null) return
        pendingVideo = null
        Timber.d("VR return: position=%d ms volume=%.2f", snapshot.videoPositionMs, snapshot.videoVolume)
        if (snapshot.videoPositionMs != C.TIME_UNSET) player.seekTo(snapshot.videoPositionMs)
        player.volume = snapshot.videoVolume
    }

    /** Glide reports the image before it hands the drawable to the view, hence the post. */
    fun onImageContentLoaded() {
        val snapshot = pendingPhoto?.takeIf(::isCurrent)?.snapshot ?: return
        pendingPhoto = null
        val photoView = activity.activityBinding.photoView
        if (photoView.isVisible) photoView.post { restoreZoom(photoView, snapshot) }
    }

    private fun isCurrent(target: VrPanelReturnTarget.Player): Boolean =
        viewModel.state.value.currentFile?.path == target.sourceFilePath

    private fun restoreScreenMode(snapshot: PlayerStateSnapshot) {
        if (snapshot.commandPanelVisible) {
            viewModel.enterCommandPanelMode()
            activity.isExplicitFullscreenMode = false
        } else {
            viewModel.enterFullscreenMode()
            activity.isExplicitFullscreenMode = snapshot.fullscreen
        }
    }

    private fun reportFailure(result: VrLaunchResult) {
        val message = when (result) {
            is VrLaunchResult.Crashed -> R.string.player_vr_return_crashed
            is VrLaunchResult.Unavailable -> R.string.player_vr_return_unavailable
            VrLaunchResult.CancelledByUser,
            VrLaunchResult.CompletedNormally -> return
        }
        Snackbar.make(activity.activityBinding.root, message, Snackbar.LENGTH_LONG)
            .setAction(R.string.action_retry) { onRetry() }
            .show()
    }

    private fun restoreZoom(photoView: PhotoView, snapshot: PlayerStateSnapshot) {
        val fitted = photoView.displayRect ?: return
        // PhotoView throws for a scale outside its limits, and the limits follow the current settings.
        val scale = snapshot.photoZoom.coerceIn(photoView.minimumScale, photoView.maximumScale)
        if (scale <= FITTED_ZOOM) return
        photoView.setScale(
            scale,
            zoomFocalFor(snapshot.photoPanX, fitted.centerX(), scale),
            zoomFocalFor(snapshot.photoPanY, fitted.centerY(), scale),
            false,
        )
    }

    companion object {
        private const val FITTED_ZOOM = 1.0f

        /**
         * PhotoView takes the point that stays still while it scales; the snapshot holds where the
         * centre of the picture ended up. [scale] must differ from 1, where every point stays still.
         */
        internal fun zoomFocalFor(reachedCenter: Float, fittedCenter: Float, scale: Float): Float =
            (reachedCenter - scale * fittedCenter) / (FITTED_ZOOM - scale)
    }
}
