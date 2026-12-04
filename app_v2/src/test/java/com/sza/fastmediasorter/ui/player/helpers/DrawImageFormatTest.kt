package com.sza.fastmediasorter.ui.player.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** S5124: which names the draw editor may write without the bytes disagreeing with the extension. */
class DrawImageFormatTest {

    @Test
    fun `encodable extensions map to their format whatever the case`() {
        assertEquals(DrawImageFormat.JPEG, DrawImageFormat.of("a.JPEG"))
        assertEquals(DrawImageFormat.PNG, DrawImageFormat.of("a.png"))
        assertEquals(DrawImageFormat.WEBP, DrawImageFormat.of("a.webp"))
    }

    @Test
    fun `other extensions and bare names have no format`() {
        assertNull(DrawImageFormat.of("a.gif"))
        assertNull(DrawImageFormat.of("a.heic"))
        assertNull(DrawImageFormat.of("asset"))
        assertNull(DrawImageFormat.of("asset."))
    }

    @Test
    fun `an encodable name is kept`() {
        assertEquals(
            DrawImageFormat.Target("photo.jpeg", DrawImageFormat.JPEG),
            DrawImageFormat.targetFor("photo.jpeg"),
        )
    }

    @Test
    fun `any other name becomes a png one`() {
        assertEquals("anim.png", DrawImageFormat.targetFor("anim.gif").fileName)
        assertEquals("asset.png", DrawImageFormat.targetFor("asset").fileName)
        assertEquals("asset.png", DrawImageFormat.targetFor("asset.").fileName)
        assertEquals("a.b.png", DrawImageFormat.targetFor("a.b.bmp").fileName)
    }
}
