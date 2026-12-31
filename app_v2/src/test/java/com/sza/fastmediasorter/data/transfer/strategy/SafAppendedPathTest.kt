package com.sza.fastmediasorter.data.transfer.strategy

import org.junit.Assert.assertEquals
import org.junit.Test

class SafAppendedPathTest {

    private val tree = "content://com.android.externalstorage.documents/tree/primary%3ADownload"
    private val document = "$tree/document/primary%3ADownload%2Fa.jpg"

    @Test
    fun `canonical addresses are left whole`() {
        assertEquals(tree to emptyList<String>(), splitAppendedSafPath(tree))
        assertEquals(document to emptyList<String>(), splitAppendedSafPath(document))
    }

    @Test
    fun `names appended to a tree address are split off`() {
        assertEquals(tree to listOf("Photos", "a#1.jpg"), splitAppendedSafPath("$tree/Photos/a#1.jpg"))
    }

    @Test
    fun `names appended to a document address are split off`() {
        assertEquals(document to listOf("2026", "05"), splitAppendedSafPath("$document/2026/05"))
    }
}
