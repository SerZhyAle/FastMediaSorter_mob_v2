package com.sza.fastmediasorter.ui.player.helpers

import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.sza.fastmediasorter.domain.model.OffloadOffer
import com.sza.fastmediasorter.domain.model.PrefetchCacheMultiplier
import com.sza.fastmediasorter.domain.model.StreamViabilityState
import com.sza.fastmediasorter.domain.usecase.StreamOffloadUseCase
import com.sza.fastmediasorter.ui.player.PlayerActivity
import com.sza.fastmediasorter.ui.player.reopenCurrentFromLocalCopy
import com.sza.fastmediasorter.ui.player.views.PrefetchOverlayView
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Owns all pre-cache / offload UI concerns inside [PlayerActivity]:
 * - mounts [PrefetchOverlayView] onto the root window decor
 * - observes [PlayerViewModel.prefetchPlan] → pushes plan to [VideoPlayerManager]
 * - observes [PlayerViewModel.prefetchProgress] → drives the overlay
 * - observes [PlayerViewModel.offloadOffer] → shows [StreamOffloadOfferDialog]
 * - observes [PlayerViewModel.offloadProgress] → drives [FileCopyProgressDialog]
 * - observes [PlayerViewModel.cleanupPrompt] → shows [StreamingCacheCleanupHelper]
 *
 * Extracted from [PlayerActivity] to keep it under the 1000-line limit.
 */
internal class PlayerPrefetchManager(private val activity: PlayerActivity) {

    private lateinit var overlayView: PrefetchOverlayView
    private var fileCopyProgressDialog: FileCopyProgressDialog? = null
    private var suppressCleanupPromptForSession = false
    // Mirrors PrefetchCacheMultiplier.LESS setting: suppresses overlay + offload offer.
    private var overlayEnabled = true

    // Position when the offer paused the stream; null while no offer is open or downloading.
    private var pausedForOffloadAtMs: Long? = null

    // File the overlay state belongs to; kept here so a restart of the collectors does not reset it.
    private var overlayMediaPath: String? = null

    // ── Setup ──────────────────────────────────────────────────────────────────

    fun setup() {
        mountOverlay()
        startObserving()
    }

    private fun mountOverlay() {
        overlayView = PrefetchOverlayView(activity)
        overlayView.visibility = View.GONE

        // mediaContentArea is the FrameLayout that hosts the player surface.
        // Adding there keeps the overlay correctly layered above video / inside the media area.
        val container = activity.activityBinding.mediaContentArea
        val params = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = dpToPx(8)
        }
        container.addView(overlayView, params)
        Timber.d("PlayerPrefetchManager: overlay mounted to mediaContentArea")
    }

    // ── Observers ──────────────────────────────────────────────────────────────

    private fun startObserving() {
        val vm = activity.viewModel

        activity.lifecycleScope.launch {
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {

                // prefetchCacheMultiplier → gate overlay + offload offer
                launch {
                    vm.prefetchCacheMultiplier.collect { multiplier ->
                        overlayEnabled = multiplier != PrefetchCacheMultiplier.LESS
                        overlayView.isOverlayEnabled = overlayEnabled
                        if (!overlayEnabled) overlayView.visibility = View.GONE
                    }
                }

                // prefetchPlan → push to VideoPlayerManager (affects next player build)
                launch {
                    vm.prefetchPlan.collect { plan ->
                        activity._videoPlayerManager?.setPrefetchPlan(plan)
                        if (plan != null) {
                            Timber.d(
                                "PlayerPrefetchManager: plan updated " +
                                    "viability=${plan.viability} target=${plan.targetPrefetchSec}s"
                            )
                        }
                    }
                }

                // current file → overlay state, including a tap dismissal, ends with it
                launch {
                    vm.state.map { it.currentFile?.path }.collect(::onMediaPathChanged)
                }

                // prefetchProgress → drive overlay
                launch {
                    vm.prefetchProgress.collect { progress ->
                        overlayView.update(progress)
                        // A Picture-in-Picture window has no room for the pill.
                        if (progress.viability == StreamViabilityState.NOT_VIABLE ||
                            activity.pipManager?.isInPipMode == true
                        ) {
                            overlayView.visibility = View.GONE
                        }
                    }
                }

                // offloadOffer → show dialog
                launch {
                    vm.offloadOffer.collect { offer ->
                        showOffloadOffer(offer)
                    }
                }

                launch {
                    vm.offloadDeclined.collect { resumeStreamAfterOffer() }
                }

                // offloadProgress → drive FileCopyProgressDialog
                launch {
                    vm.offloadProgress.collect { progress ->
                        handleOffloadProgress(progress)
                    }
                }

                // cleanupPrompt → show cleanup dialog
                launch {
                    vm.cleanupPrompt.collect { request ->
                        if (!suppressCleanupPromptForSession) {
                            showCleanupPrompt(request)
                        }
                    }
                }
            }
        }
    }

    // ── Offload offer dialog ───────────────────────────────────────────────────

    private fun showOffloadOffer(offer: OffloadOffer) {
        // LESS mode: user opted for minimal UI - skip the offer entirely
        if (!overlayEnabled) return

        // Dismiss any currently-shown overlay while the dialog is visible
        overlayView.visibility = View.GONE

        val fm = activity.supportFragmentManager
        if (fm.findFragmentByTag(StreamOffloadOfferDialog.TAG) != null) return

        // Stream and download must not share the link; the stream resumes from here on decline.
        activity._videoPlayerManager?.let { manager ->
            pausedForOffloadAtMs = manager.getPlayer()?.currentPosition ?: 0L
            manager.pause()
        }
        StreamOffloadOfferDialog.newInstance(offer)
            .show(fm, StreamOffloadOfferDialog.TAG)
        Timber.d("PlayerPrefetchManager: showing offload offer dialog")
    }

    // ── Offload download progress ──────────────────────────────────────────────

    private fun handleOffloadProgress(progress: StreamOffloadUseCase.OffloadProgress?) {
        when (progress) {
            is StreamOffloadUseCase.OffloadProgress.Starting -> {
                val filename = progress.destinationPath.substringAfterLast("/")
                fileCopyProgressDialog?.dismiss()
                fileCopyProgressDialog = FileCopyProgressDialog(
                    context = activity,
                    fileName = filename,
                    onCancelRequested = { activity.viewModel.cancelOffload() }
                ).also { it.show() }
                Timber.d("PlayerPrefetchManager: offload starting - %s", filename)
            }
            is StreamOffloadUseCase.OffloadProgress.Downloading -> {
                fileCopyProgressDialog?.updateProgress(
                    bytesCopied = progress.bytesTransferred,
                    totalBytes = progress.totalBytes,
                    speedBytesPerSec = progress.speedBytesPerSecond
                )
            }
            is StreamOffloadUseCase.OffloadProgress.Completed -> {
                fileCopyProgressDialog?.dismiss()
                fileCopyProgressDialog = null
                val sizeLabel = Formatter.formatShortFileSize(activity, progress.entry.sizeBytes)
                overlayView.showLocalCopyMode(sizeLabel)
                val resumeAt = pausedForOffloadAtMs ?: 0L
                pausedForOffloadAtMs = null
                activity._videoPlayerManager?.reopenCurrentFromLocalCopy(resumeAt)
                Timber.i("PlayerPrefetchManager: offload completed - playing from local copy")
            }
            is StreamOffloadUseCase.OffloadProgress.Failed -> {
                fileCopyProgressDialog?.dismiss()
                fileCopyProgressDialog = null
                resumeStreamAfterOffer()
                Timber.w("PlayerPrefetchManager: offload failed - reason=%s", progress.reason)
            }
            is StreamOffloadUseCase.OffloadProgress.Cancelled -> {
                fileCopyProgressDialog?.dismiss()
                fileCopyProgressDialog = null
                resumeStreamAfterOffer()
                Timber.d("PlayerPrefetchManager: offload cancelled")
            }
            null -> { /* initial / idle state */ }
        }
    }

    /** Back to the stream at the paused position; a no-op when the offer did not pause it. */
    private fun resumeStreamAfterOffer() {
        val resumeAt = pausedForOffloadAtMs ?: return
        pausedForOffloadAtMs = null
        activity._videoPlayerManager?.let { manager ->
            manager.getPlayer()?.seekTo(resumeAt)
            manager.play()
        }
    }

    // ── Cleanup prompt ─────────────────────────────────────────────────────────

    private fun showCleanupPrompt(
        request: com.sza.fastmediasorter.domain.model.CleanupPromptRequest
    ) {
        StreamingCacheCleanupHelper.showPrompt(
            context = activity,
            request = request,
            onDelete = { entry ->
                activity.viewModel.deleteLocalCopy(entry)
            },
            onKeep = { /* no-op */ },
            onSuppressForSession = { suppressCleanupPromptForSession = true }
        )
    }

    private fun onMediaPathChanged(path: String?) {
        if (path == overlayMediaPath) return
        overlayMediaPath = path
        overlayView.reset()
    }

    // ── Utils ──────────────────────────────────────────────────────────────────

    private fun dpToPx(dp: Int): Int =
        (dp * activity.resources.displayMetrics.density + 0.5f).toInt()
}
