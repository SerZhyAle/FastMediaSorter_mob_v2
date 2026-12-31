package com.sza.fastmediasorter.ui.player.helpers

/**
 * Single decision point that maps device orientation to a player display mode (S0667 ADR-1).
 *
 * Shared by both player hosts so they behave identically: landscape implies fullscreen,
 * portrait implies the command panel. Hosts supply their own gate inputs; the only state held
 * is the last seen display rotation, which tells a device rotation from a window reshape.
 */
class PlayerOrientationModeManager {

    private var lastDisplayRotation: Int? = null

    /**
     * Record [displayRotation] (a `Surface.ROTATION_*` value) and report whether the display made a
     * quarter turn since the previous call. The first call only seeds the value.
     *
     * A window reshape (desktop resize, split-screen, display size override) flips the configuration
     * orientation without turning the display. Half turns are ignored: they deliver no
     * configuration change, so the stored value may lag behind by one.
     */
    fun consumeQuarterTurn(displayRotation: Int): Boolean {
        val previous = lastDisplayRotation
        lastDisplayRotation = displayRotation
        return previous != null && (previous - displayRotation) % 2 != 0
    }

    /**
     * Resolve the display mode the player should adopt for the current orientation.
     *
     * @param isDeviceRotation result of [consumeQuarterTurn]; false means the user's mode is kept.
     * @param followsDevice whether rotation currently follows the device (OS auto-rotate or app
     *   sensor); false means orientation is locked/forced and no auto switch must happen (§6.1).
     * @param isVisualMedia whether the active media is visual (video or image); audio/text/document
     *   are out of scope.
     * @param isPhotoSlideshow a running photo show owns the screen; rotating must not bring the
     *   command panels back over it.
     * @return the target mode, or null when no auto switch should be applied.
     */
    fun resolve(
        isLandscape: Boolean,
        isDeviceRotation: Boolean,
        followsDevice: Boolean,
        isVisualMedia: Boolean,
        isPhotoSlideshow: Boolean = false,
    ): PlayerDisplayMode? {
        val rotationDecides = isDeviceRotation && followsDevice
        if (!rotationDecides || !isVisualMedia || isPhotoSlideshow) return null
        // Rotation always dictates the mode - last word goes to orientation (§6.2).
        return if (isLandscape) PlayerDisplayMode.FULLSCREEN else PlayerDisplayMode.COMMAND_PANEL
    }
}

enum class PlayerDisplayMode {
    FULLSCREEN,
    COMMAND_PANEL
}
