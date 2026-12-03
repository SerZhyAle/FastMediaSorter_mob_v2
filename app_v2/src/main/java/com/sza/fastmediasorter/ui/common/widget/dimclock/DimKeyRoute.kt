package com.sza.fastmediasorter.ui.common.widget.dimclock

import android.view.KeyEvent

/** What a key pressed on the dim clock means (DIM-CLOCK-OVERLAY rule 3). */
internal enum class DimKeyRoute {
    /** Closes the dim layer. */
    EXIT,

    /** Restores full opacity and is swallowed, so no player command runs on a screen the user cannot see. */
    INTERACTION,

    /** Restores full opacity and still reaches the host, so playback control survives the dim layer. */
    PASS_TO_HOST,
}

internal fun dimKeyRouteFor(keyCode: Int): DimKeyRoute = when (keyCode) {
    KeyEvent.KEYCODE_BACK,
    KeyEvent.KEYCODE_ESCAPE,
    KeyEvent.KEYCODE_BUTTON_B,
    -> DimKeyRoute.EXIT

    KeyEvent.KEYCODE_VOLUME_UP,
    KeyEvent.KEYCODE_VOLUME_DOWN,
    KeyEvent.KEYCODE_VOLUME_MUTE,
    KeyEvent.KEYCODE_HEADSETHOOK,
    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
    KeyEvent.KEYCODE_MEDIA_PLAY,
    KeyEvent.KEYCODE_MEDIA_PAUSE,
    KeyEvent.KEYCODE_MEDIA_STOP,
    KeyEvent.KEYCODE_MEDIA_NEXT,
    KeyEvent.KEYCODE_MEDIA_PREVIOUS,
    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
    KeyEvent.KEYCODE_MEDIA_REWIND,
    KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD,
    KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD,
    -> DimKeyRoute.PASS_TO_HOST

    else -> DimKeyRoute.INTERACTION
}
