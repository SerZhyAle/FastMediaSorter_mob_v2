package com.sza.fastmediasorter.ui.player.standalone

import org.junit.Assert.assertEquals
import org.junit.Test

class StandaloneToolbarFitTest {

    @Test
    fun `a scrolling row gives up the part of a button that does not fit`() {
        assertEquals(72, wholeButtonRemainder(viewport = 828, content = 1008, button = 126))
    }

    @Test
    fun `a row that fits keeps the whole viewport`() {
        assertEquals(0, wholeButtonRemainder(viewport = 828, content = 756, button = 126))
    }

    @Test
    fun `an unmeasured button changes nothing`() {
        assertEquals(0, wholeButtonRemainder(viewport = 828, content = 1008, button = 0))
    }
}
