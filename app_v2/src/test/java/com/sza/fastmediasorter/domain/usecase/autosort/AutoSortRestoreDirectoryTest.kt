package com.sza.fastmediasorter.domain.usecase.autosort

import org.junit.Assert.assertEquals
import org.junit.Test

class AutoSortRestoreDirectoryTest {

    private val tree = "content://com.android.externalstorage.documents/tree/primary%3ASrc"

    @Test
    fun `plain path returns its parent`() {
        assertEquals("/sdcard/Src", restoreDirectoryOf("/sdcard/Src/a.png", null))
    }

    @Test
    fun `document at the tree root returns the tree`() {
        assertEquals(tree, restoreDirectoryOf("$tree/document/primary%3ASrc%2Fa.png", null))
    }

    @Test
    fun `nested document returns the tree with appended folders`() {
        assertEquals(
            "$tree/My Sub+1",
            restoreDirectoryOf("$tree/document/primary%3ASrc%2FMy%20Sub+1%2Fa.png", null),
        )
    }

    @Test
    fun `opaque document id falls back to the source root`() {
        val downloads = "content://com.android.providers.downloads.documents/tree/downloads"
        assertEquals(downloads, restoreDirectoryOf("$downloads/document/msf%3A12", downloads))
    }
}
