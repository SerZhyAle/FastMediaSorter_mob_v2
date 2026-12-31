package com.sza.fastmediasorter.ui.xr.helpers

/** The codes `triggerJniInputCallback` raises from `xr_session_render.cpp`; both sides change together. */
internal object XrInputEvent {
    const val NEXT = 1
    const val PREV = 2
    const val HUD_SUMMON = 3
    const val SEEK_FORWARD = 4
    const val SEEK_BACK = 5
    const val MENU_TOGGLE = 6
    const val GRID_LEFT = 7
    const val GRID_RIGHT = 8
    const val GRID_UP = 9
    const val GRID_DOWN = 10
    const val BACK = 11
}
