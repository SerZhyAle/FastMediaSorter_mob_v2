package com.sza.fastmediasorter.domain.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferFailureDigestTest {

    @Test
    fun `reads file names and the first error from joined blocks`() {
        val text = listOf(
            FileOperationError.formatTransferError("a.jpg", "/src/a.jpg", "content://dst", "IOException - first"),
            FileOperationError.formatTransferError("b.jpg", "/src/b.jpg", "content://dst", "IOException - second"),
        ).joinToString("\n")

        val digest = requireNotNull(TransferFailureDigest.parse(text))

        assertEquals(listOf("a.jpg", "b.jpg"), digest.fileNames)
        assertEquals("IOException - first", digest.firstError)
        assertFalse(digest.destinationUnavailable)
    }

    @Test
    fun `flags an unavailable destination by its marker`() {
        val error = "IOException - Failed (${TransferFailureDigest.DESTINATION_UNAVAILABLE_MARKER})"
        val text = FileOperationError.formatTransferError("a.jpg", "/src/a.jpg", "content://dst", error)

        assertTrue(requireNotNull(TransferFailureDigest.parse(text)).destinationUnavailable)
    }

    @Test
    fun `leaves text without transfer blocks alone`() {
        assertNull(TransferFailureDigest.parse("Not enough space"))
    }
}
