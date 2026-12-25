package com.sza.fastmediasorter.wear.data.wear

import com.sza.fastmediasorter.wear.domain.model.WearWatchFilesStatus
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WatchFilesPageTest {

    @Test
    fun `both sources are merged newest first and a file indexed twice is listed once`() {
        val received = listOf(file("r:a.jpg", "a.jpg", modifiedAt = 10L))
        val library = listOf(
            file("m:1", "a.jpg", modifiedAt = 10L),
            file("m:2", "song.mp3", modifiedAt = 30L),
            file("m:3", "clip.mp4", modifiedAt = 20L)
        )

        assertEquals(listOf("m:2", "m:3", "r:a.jpg"), mergeSharedFiles(received, library).map { it.token })
    }

    @Test
    fun `pages follow each other and the last one ends the listing`() {
        val files = List(WATCH_FILES_PAGE_SIZE + 1) { index -> file("m:$index", "$index.jpg") }

        val first = watchFilesPage("id", files, offset = 0, hasMediaAccess = true)
        val last = watchFilesPage("id", files, offset = WATCH_FILES_PAGE_SIZE, hasMediaAccess = true)

        assertEquals(WATCH_FILES_PAGE_SIZE, first.items?.size)
        assertEquals(WATCH_FILES_PAGE_SIZE, first.nextOffset)
        assertEquals(listOf("m:$WATCH_FILES_PAGE_SIZE"), last.items?.map { it.token })
        assertNull(last.nextOffset)
    }

    @Test
    fun `an offset past the end is an empty last page`() {
        val page = watchFilesPage("id", listOf(file("m:1", "a.jpg")), offset = 7, hasMediaAccess = true)

        assertEquals(WearWatchFilesStatus.OK, page.status)
        assertEquals(0, page.items?.size)
        assertNull(page.nextOffset)
    }

    @Test
    fun `missing access is named only when there is nothing to show`() {
        val empty = watchFilesPage("id", emptyList(), offset = 0, hasMediaAccess = false)
        val received = watchFilesPage("id", listOf(file("r:a.jpg", "a.jpg")), offset = 0, hasMediaAccess = false)

        assertEquals(WearWatchFilesStatus.MEDIA_ACCESS_MISSING, empty.status)
        assertEquals(WearWatchFilesStatus.OK, received.status)
    }

    private fun file(token: String, name: String, modifiedAt: Long = 0L) = WatchSharedFile(
        token = token,
        name = name,
        mimeType = null,
        sizeBytes = 1L,
        modifiedAtMillis = modifiedAt,
        uri = mockk()
    )
}
