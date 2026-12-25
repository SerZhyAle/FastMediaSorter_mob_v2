package com.sza.fastmediasorter.ui.browse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AdapterFileInfoFormatterTest {

    @Test
    fun `single-dot name gains a break before the extension`() {
        assertEquals("DRACULA2.\u200BJPG", build("DRACULA2.JPG"))
    }

    @Test
    fun `multi-dot name gains a break after every dot`() {
        assertEquals(
            "ARCHIVE.\u200B2024.\u200BTAR.\u200BGZ",
            build("ARCHIVE.2024.TAR.GZ")
        )
    }

    @Test
    fun `underscore and hyphen separators keep their breaks`() {
        assertEquals(
            "ONE_\u200BTWO-\u200BTHREE.\u200BJPG",
            build("ONE_TWO-THREE.JPG")
        )
    }

    @Test
    fun `dot-less name is returned unchanged`() {
        assertEquals("README", build("README"))
    }

    @Test
    fun `trailing dot gains no break`() {
        assertEquals("file.", build("file."))
    }

    @Test
    fun `dot followed by whitespace gains no break`() {
        assertEquals("a. b", build("a. b"))
    }

    @Test
    fun `right-to-left stem stays isolated with a whole extension`() {
        assertEquals(
            "\u200E\u2068صورة (2)\u2069.\u200Bjpg",
            build("صورة (2).jpg")
        )
    }

    @Test
    fun `formatResolution omits zero negative and null dimensions`() {
        assertNull(AdapterFileInfoFormatter.formatResolution(0, 0))
        assertNull(AdapterFileInfoFormatter.formatResolution(1200, 0))
        assertNull(AdapterFileInfoFormatter.formatResolution(0, 900))
        assertNull(AdapterFileInfoFormatter.formatResolution(-1, 900))
        assertNull(AdapterFileInfoFormatter.formatResolution(null, 900))
        assertNull(AdapterFileInfoFormatter.formatResolution(1200, null))
    }

    @Test
    fun `formatResolution formats positive dimensions as WxH`() {
        assertEquals("1200x900", AdapterFileInfoFormatter.formatResolution(1200, 900))
    }

    private fun build(name: String): String = AdapterFileInfoFormatter.buildWrappableFileName(name)
}
