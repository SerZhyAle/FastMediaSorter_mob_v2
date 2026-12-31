package com.sza.fastmediasorter.ui.main.helpers

import com.sza.fastmediasorter.domain.port.MediaAddressResolver
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ResumeLocalTargetExistsTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val asked = mutableListOf<String>()

    private fun resolver(answer: Boolean) = object : MediaAddressResolver {
        override suspend fun exists(uri: String): Boolean {
            asked += uri
            return answer
        }
    }

    @Test
    fun `content address is answered by the provider`() = runTest {
        val address = "content://com.android.externalstorage.documents/tree/a/document/b.mp4"

        assertTrue(resumeLocalTargetExists(address, resolver(answer = true)))
        assertFalse(resumeLocalTargetExists(address, resolver(answer = false)))
        assertEquals(listOf(address, address), asked)
    }

    @Test
    fun `plain path is answered by the filesystem`() = runTest {
        val file = folder.newFile("clip #1.mp4")

        assertTrue(resumeLocalTargetExists(file.absolutePath, resolver(answer = false)))
        assertFalse(resumeLocalTargetExists(file.absolutePath + ".gone", resolver(answer = true)))
        assertTrue(asked.isEmpty())
    }
}
