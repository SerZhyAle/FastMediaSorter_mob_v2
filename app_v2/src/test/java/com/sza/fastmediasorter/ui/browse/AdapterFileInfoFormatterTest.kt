package com.sza.fastmediasorter.ui.browse

import android.content.Context
import android.content.res.Resources
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import io.mockk.every
import io.mockk.mockk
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

    @Test
    fun `directory formatting hides count when null and formats zero and positive counts`() {
        val resources = mockk<Resources>()
        val context = mockk<Context>()
        every { context.resources } returns resources
        every { context.getString(R.string.empty_folder) } returns "Empty folder"
        every { resources.getQuantityString(R.plurals.folder_item_count_plural, 4, 4) } returns "4 items"

        val uncounted = folder(childCount = null)
        val empty = folder(childCount = 0)
        val populated = folder(childCount = 4)

        assertEquals("", AdapterFileInfoFormatter.buildFileInfo(context, uncounted))
        assertEquals("", AdapterFileInfoFormatter.buildGridMetaLine(context, uncounted))
        assertEquals("Empty folder", AdapterFileInfoFormatter.buildFileInfo(context, empty))
        assertEquals("Empty folder", AdapterFileInfoFormatter.buildGridMetaLine(context, empty))
        assertEquals("4 items", AdapterFileInfoFormatter.buildFileInfo(context, populated))
        assertEquals("4 items", AdapterFileInfoFormatter.buildGridMetaLine(context, populated))
    }

    private fun folder(childCount: Int?) = MediaFile(
        name = "Docs",
        path = "sftp://host:22/C/Docs",
        size = 0L,
        createdDate = 0L,
        type = MediaType.IMAGE,
        isDirectory = true,
        childCount = childCount,
    )

    private fun build(name: String): String = AdapterFileInfoFormatter.buildWrappableFileName(name)
}
