package com.sza.fastmediasorter.ui.player.helpers

import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.ui.player.PlayerActivity
import com.sza.fastmediasorter.ui.player.model.TouchZoneHintType
import timber.log.Timber

/**
 * Sets up deprecated view-based touch zone listeners and hint overlays.
 *
 * Responsibilities:
 * - Wire legacy 2-zone and 3-zone click listeners (permanently hidden views, preserved for
 *   backward compatibility - actual navigation is handled by TouchZoneGestureManager)
 * - Show context-aware hint overlays (9-zone grid, 3-zone text, media-bottom-reserved)
 * - Dismiss overlays on first tap, or without a tap once a photo slideshow starts
 * - Hold video playback while the first-run hint covers it
 *
 * The view-based overlays (touchZonesOverlay, touchZones3Overlay) are always hidden.
 * All real touch zone detection uses TouchZoneGestureManager gesture callbacks.
 */
class PlayerTouchZoneSetupManager(
    private val activity: PlayerActivity
) {
    private val safeViews get() = activity.safeViews
    private val navigationManager get() = activity.navigationManager

    /** True only while the pause is ours, so dismissing a hint never undoes a pause the user made. */
    private var playbackHeldByHint = false
    private var firstRunInsetsApplied = false

    /**
     * Wire legacy 2-zone and 3-zone click listeners.
     * Views are always hidden - listeners preserved for backward compatibility only.
     */
    fun setupLegacyTouchZoneListeners() {
        safeViews.touchZonePrevious.setOnClickListener {
            navigationManager.navigatePreviousFromTouchZone()
        }
        safeViews.touchZoneNext.setOnClickListener {
            navigationManager.navigateNextFromTouchZone()
        }
        safeViews.touchZone3Previous.setOnClickListener {
            navigationManager.navigatePreviousFromTouchZone()
        }
        safeViews.touchZone3Next.setOnClickListener {
            navigationManager.navigateNextFromTouchZone()
        }
        // Center gesture zone - no click handler, handled by TouchZoneGestureManager
    }

    /**
     * Show context-aware touch zone hint overlay based on current mode.
     * - FULLSCREEN_9ZONE: 9-zone grid overlay (audioTouchZonesOverlay)
     * - COMMAND_PANEL_3ZONE: text overlay describing 3-zone layout
     * - MEDIA_BOTTOM_RESERVED: text overlay describing reserved bottom area
     * Dismissed on first tap.
     */
    /**
     * Take down whatever hint is up without the tap that normally dismisses it. Runs once a photo
     * slideshow starts, whichever way it was started: the pictures must not sit under a hint that
     * waits for a tap. The always-on grid is left alone: [PlayerUiStateCoordinator.syncTouchZonesOverlay]
     * re-derives it on the same pass.
     */
    fun isHintOverlayVisible(): Boolean =
        safeViews.firstRunHintOverlay.isVisible || safeViews.audioTouchZonesOverlay.isVisible

    fun dismissHintOverlay(resumePlayback: Boolean = true) {
        safeViews.firstRunHintOverlay.setOnClickListener(null)
        safeViews.btnDismissFirstRunHint.setOnClickListener(null)
        safeViews.firstRunHintOverlay.isVisible = false
        safeViews.audioTouchZonesOverlay.setOnClickListener(null)
        safeViews.audioTouchZonesOverlay.isVisible = false
        if (resumePlayback) {
            releasePlaybackHold()
        } else {
            playbackHeldByHint = false
        }
    }

    private fun ensureFirstRunOverlayInsets() {
        if (firstRunInsetsApplied) return
        firstRunInsetsApplied = true
        val overlay = safeViews.firstRunHintOverlay
        val baseLeft = overlay.paddingLeft
        val baseTop = overlay.paddingTop
        val baseRight = overlay.paddingRight
        val baseBottom = overlay.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(overlay) { view, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            view.updatePadding(
                left = baseLeft + safe.left,
                top = baseTop + safe.top,
                right = baseRight + safe.right,
                bottom = baseBottom + safe.bottom,
            )
            insets
        }
        ViewCompat.requestApplyInsets(overlay)
    }

    /**
     * The hint nobody asked for: a short clip must not play out underneath it. A video slideshow is
     * left running, because it advances without waiting for a tap.
     */
    fun showFirstRunHint(type: TouchZoneHintType) {
        if (activity.isPlaybackErrorActive()) return
        showHintOverlay(type)
        val state = activity.viewModel.state.value
        val playingVideo = state.currentFile?.type == MediaType.VIDEO && !state.isPaused
        if (!isHintOverlayVisible() || !playingVideo || state.isSlideShowActive) return
        playbackHeldByHint = true
        activity.viewModel.setPaused(true)
        activity.updatePlayPauseButton()
    }

    /** A network source builds its player after the hint is up, still carrying the earlier play intent. */
    fun reapplyPlaybackHold() {
        if (playbackHeldByHint) activity.updatePlayPauseButton()
    }

    private fun releasePlaybackHold() {
        if (!playbackHeldByHint) return
        playbackHeldByHint = false
        activity.viewModel.setPaused(false)
        activity.updatePlayPauseButton()
    }

    fun showHintOverlay(type: TouchZoneHintType) {
        // Touch-zone tap hints do not apply to TV remote-only devices or while an error is shown.
        if (activity.isTvExperience() || activity.isPlaybackErrorActive()) return
        Timber.d("PlayerTouchZoneSetupManager: showHintOverlay($type)")
        when (type) {
            TouchZoneHintType.FULLSCREEN_9ZONE -> {
                // The always-on grid labels the same cells; it yields while the hint is up.
                val persistentGridVisible = safeViews.touchZonesOverlayNew.isVisible
                safeViews.touchZonesOverlayNew.isVisible = false
                safeViews.audioTouchZonesOverlay.isVisible = true
                safeViews.audioTouchZonesOverlay.alpha = 1.0f
                safeViews.audioTouchZonesOverlay.requestFocus()
                safeViews.audioTouchZonesOverlay.setOnClickListener {
                    safeViews.audioTouchZonesOverlay.isVisible = false
                    safeViews.touchZonesOverlayNew.isVisible = persistentGridVisible
                    safeViews.audioTouchZonesOverlay.setOnClickListener(null)
                    releasePlaybackHold()
                }
            }
            TouchZoneHintType.COMMAND_PANEL_3ZONE -> {
                ensureFirstRunOverlayInsets()
                safeViews.ivFirstRunHintDiagram?.setImageResource(R.drawable.illus_player_hint_3zone)
                safeViews.tvFirstRunHintText.setText(R.string.hint_touch_zone_3zone)
                safeViews.firstRunHintOverlay.isVisible = true
                safeViews.btnDismissFirstRunHint.requestFocus()
                safeViews.btnDismissFirstRunHint.setOnClickListener { dismissHintOverlay() }
                safeViews.firstRunHintOverlay.setOnClickListener { dismissHintOverlay() }
            }
            TouchZoneHintType.MEDIA_BOTTOM_RESERVED -> {
                ensureFirstRunOverlayInsets()
                safeViews.ivFirstRunHintDiagram?.setImageResource(R.drawable.illus_player_hint_media)
                safeViews.tvFirstRunHintText.setText(R.string.hint_touch_zone_media)
                safeViews.firstRunHintOverlay.isVisible = true
                safeViews.btnDismissFirstRunHint.requestFocus()
                safeViews.btnDismissFirstRunHint.setOnClickListener { dismissHintOverlay() }
                safeViews.firstRunHintOverlay.setOnClickListener { dismissHintOverlay() }
            }
        }
    }
}
