package com.sza.fastmediasorter.data.wear

import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.WearWatchFilesItem
import com.sza.fastmediasorter.domain.transfer.WatchFilePath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class WatchFileMapperTest {

    private val media = setOf(MediaType.IMAGE, MediaType.AUDIO)

    @Test
    fun `listed photo becomes a browse row addressed on the watch`() {
        val file = item("photo.jpg", "image/jpeg").toMediaFile(media, sizeFilter = null, showHiddenFiles = false)

        assertEquals("photo.jpg", file?.name)
        assertEquals(MediaType.IMAGE, file?.type)
        assertEquals(SIZE_BYTES, file?.size)
        assertEquals(MODIFIED_AT, file?.lastModified)
        assertEquals("m:photo.jpg", file?.path?.let(WatchFilePath::tokenOf))
    }

    @Test
    fun `kind the resource does not show is dropped`() {
        assertNull(item("clip.mp4", "video/mp4").toMediaFile(media, sizeFilter = null, showHiddenFiles = false))
    }

    @Test
    fun `hidden name is listed only on request`() {
        val hidden = item(".secret.jpg", "image/jpeg")

        assertNull(hidden.toMediaFile(media, sizeFilter = null, showHiddenFiles = false))
        assertNotNull(hidden.toMediaFile(media, sizeFilter = null, showHiddenFiles = true))
    }

    private fun item(name: String, mimeType: String) = WearWatchFilesItem(
        token = "m:$name",
        name = name,
        mimeType = mimeType,
        sizeBytes = SIZE_BYTES,
        modifiedAtMillis = MODIFIED_AT
    )

    private companion object {
        const val SIZE_BYTES = 2_048L
        const val MODIFIED_AT = 1_700_000_000_000L
    }
}
