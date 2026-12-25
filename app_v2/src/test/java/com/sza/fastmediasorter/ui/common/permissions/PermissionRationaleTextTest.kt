package com.sza.fastmediasorter.ui.common.permissions

import org.junit.Assert.assertEquals
import org.junit.Test

class PermissionRationaleTextTest {

    @Test
    fun `protects Android media path from mid-path line breaks`() {
        val input = "including DCIM, Camera and app folders such as Android/media - and move files"
        val expected = "including DCIM, Camera and app folders such as Android\u2060/\u2060media - and move files"
        assertEquals(expected, keepSlashPathsWhole(input))
    }

    @Test
    fun `protects path token in localized Ukrainian and Russian copy`() {
        val uk = "папки застосунків на кшталт Android/media, і переміщувати"
        val ru = "папки приложений вроде Android/media, и перемещать"
        assertEquals("папки застосунків на кшталт Android\u2060/\u2060media, і переміщувати", keepSlashPathsWhole(uk))
        assertEquals("папки приложений вроде Android\u2060/\u2060media, и перемещать", keepSlashPathsWhole(ru))
    }

    @Test
    fun `leaves spaced slashes unchanged`() {
        val input = "Sun / Daylight and read / write"
        assertEquals(input, keepSlashPathsWhole(input))
    }
}
