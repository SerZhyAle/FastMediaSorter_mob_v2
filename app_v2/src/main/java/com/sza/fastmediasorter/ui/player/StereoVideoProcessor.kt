package com.sza.fastmediasorter.ui.player

import com.sza.fastmediasorter.domain.model.StereoMode
import timber.log.Timber

/**
 * Holds the resolved stereo mode of the video on screen.
 *
 * On a standard phone screen SBS and OU content is shown by cropping to one fixed eye (right half for SBS,
 * bottom half for OU) scaled to fill the screen: a normal mono view of one eye's perspective. The crop is
 * drawn by `PanelStereoCropApplier`; this class only owns which mode applies. In panel mode equirect content
 * is not sphere-projected, so it takes the same half-frame crop as flat stereo.
 *
 * Thread safety: [setStereoMode] is called from the main thread.
 */
class StereoVideoProcessor {

    @Volatile
    private var currentMode: StereoMode = StereoMode.MONO

    /**
     * Whether a stereo layout has been requested.
     *
     * This reflects the selected mode, not proof that the renderer has switched to a
     * dual-surface stereo pipeline. With the current single PlayerView implementation,
     * SBS/OU content is preserved as-is for VR viewers.
     */
    val isStereoActive: Boolean
        get() = currentMode == StereoMode.SBS_FULL || currentMode == StereoMode.SBS_HALF

    /**
     * Update the desired stereo mode.
     *
     * [StereoMode.AUTO] and [StereoMode.UNKNOWN] must be resolved by the caller
     * (via [StereoDetector]) before calling this method.
     */
    fun setStereoMode(mode: StereoMode) {
        require(mode != StereoMode.AUTO && mode != StereoMode.UNKNOWN) {
            "setStereoMode: caller must resolve AUTO/UNKNOWN via StereoDetector first"
        }

        if (currentMode == mode) return

        val previous = currentMode
        currentMode = mode
        Timber.i("StereoVideoProcessor: mode changed $previous → $mode")
    }

    /**
     * Returns the currently active mode (resolved - never AUTO or UNKNOWN).
     */
    fun getCurrentMode(): StereoMode = currentMode

    /** Return to [StereoMode.MONO]. Call when the player is destroyed. */
    fun release() {
        currentMode = StereoMode.MONO
        Timber.d("StereoVideoProcessor: released")
    }
}
