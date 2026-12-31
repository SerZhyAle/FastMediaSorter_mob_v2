package com.sza.fastmediasorter.ui.browse

import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AdapterFileInfoFormatterSubfolderHintTest {

    @Test
    fun `document in a subfolder is hinted by the subfolder name`() {
        assertEquals("Nested Dir", hint(document("primary%3AWalk11%2FNested%20Dir%2Fa.jpg"), tree("primary%3AWalk11")))
    }

    @Test
    fun `document directly in the tree root has no hint`() {
        assertNull(hint(document("primary%3AWalk11%2Fa.jpg"), tree("primary%3AWalk11")))
    }

    @Test
    fun `first folder under a volume root is hinted`() {
        assertEquals("DCIM", hint(document("ABCD-1234%3ADCIM%2Fa.jpg"), tree("ABCD-1234%3A")))
    }

    @Test
    fun `document at a volume root has no hint`() {
        assertNull(hint(document("ABCD-1234%3Aa.jpg"), tree("ABCD-1234%3A")))
    }

    @Test
    fun `opaque document id has no hint`() {
        assertNull(hint(document("msf%3A1234"), tree("downloads")))
    }

    @Test
    fun `plain path keeps its parent folder name`() {
        assertEquals("sub", hint("/storage/emulated/0/Walk11/sub/a.jpg", "/storage/emulated/0/Walk11"))
    }

    private fun hint(path: String, basePath: String): String? = AdapterFileInfoFormatter.extractSubfolderHint(
        MediaFile(name = "a.jpg", path = path, size = 1L, createdDate = 0L, type = MediaType.IMAGE),
        basePath,
    )

    private fun tree(treeId: String) = "content://com.android.externalstorage.documents/tree/$treeId"

    private fun document(documentId: String) = "${tree("primary%3AWalk11")}/document/$documentId"
}
