package com.sza.fastmediasorter.ui.common.widget.dimclock

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Test

/** S5140: only an explicit exit key closes the dim clock; every other key counts as user activity. */
class DimKeyRouteTest {

    @Test
    fun backEscapeAndGamepadBExit() {
        listOf(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_BUTTON_B)
            .forEach { assertEquals(DimKeyRoute.EXIT, dimKeyRouteFor(it)) }
    }

    @Test
    fun volumeAndMediaKeysReachTheHost() {
        listOf(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            .forEach { assertEquals(DimKeyRoute.PASS_TO_HOST, dimKeyRouteFor(it)) }
    }

    @Test
    fun anyOtherKeyIsAnInteraction() {
        listOf(KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_FORWARD_DEL)
            .forEach { assertEquals(DimKeyRoute.INTERACTION, dimKeyRouteFor(it)) }
    }
}
