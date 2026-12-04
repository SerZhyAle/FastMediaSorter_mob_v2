package com.sza.fastmediasorter.data.remote.ftp

import io.mockk.every
import io.mockk.mockk
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

/**
 * S5196: commons-net answers an empty listing both for a path that holds nothing and for a command
 * the server refused, so the reply code decides whether an empty listing confirms absence.
 */
class FtpExistenceListingTest {

    private fun clientAnswering(code: Int, vararg files: FTPFile): FTPClient = mockk(relaxed = true) {
        every { listFiles(any<String>()) } returns arrayOf(*files)
        every { replyCode } returns code
        every { replyString } returns "$code reply"
    }

    @Test
    fun `an empty listing with a positive or file-unavailable reply confirms absence`() {
        listOf(226, 250, 450, 550).forEach { code ->
            val files = FtpDirectoryScanner.listForExistence(clientAnswering(code), "/dir/a.jpg")

            assertEquals("reply $code", 0, files.size)
        }
    }

    @Test
    fun `an empty listing with any other reply is a failed query`() {
        listOf(421, 425, 426, 451, 502, 530).forEach { code ->
            assertThrows("reply $code", IOException::class.java) {
                FtpDirectoryScanner.listForExistence(clientAnswering(code), "/dir/a.jpg")
            }
        }
    }

    @Test
    fun `a listing that names an entry is returned whatever the last reply was`() {
        val files = FtpDirectoryScanner.listForExistence(clientAnswering(426, FTPFile()), "/dir/a.jpg")

        assertEquals(1, files.size)
    }
}
