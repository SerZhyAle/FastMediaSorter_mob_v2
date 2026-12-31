package com.sza.fastmediasorter.ui.autosort

import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import org.junit.Assert.assertEquals
import org.junit.Test

class AutoSortTemplateSourceTest {

    private val collection = resource(id = 1L, path = "virtual://all_videos")
    private val folder = resource(id = 2L, path = "/storage/emulated/0/Download")

    @Test
    fun `with no source the first real folder is taken, not a virtual collection`() {
        assertEquals(TemplateSource.Folder(2L), resolveTemplateSource(null, listOf(collection, folder)))
    }

    @Test
    fun `with no source and only collections there is no writable folder`() {
        assertEquals(TemplateSource.NoWritableFolder, resolveTemplateSource(null, listOf(collection)))
    }

    @Test
    fun `a chosen virtual collection is not a folder`() {
        assertEquals(TemplateSource.NotAFolder, resolveTemplateSource(1L, listOf(collection, folder)))
    }

    @Test
    fun `a chosen folder is kept`() {
        assertEquals(TemplateSource.Folder(2L), resolveTemplateSource(2L, listOf(collection, folder)))
    }

    private fun resource(id: Long, path: String) = MediaResource(
        id = id,
        name = path,
        path = path,
        type = ResourceType.LOCAL,
        isWritable = true,
    )
}
