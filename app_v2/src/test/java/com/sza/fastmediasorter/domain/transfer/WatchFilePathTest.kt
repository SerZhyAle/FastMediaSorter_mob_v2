package com.sza.fastmediasorter.domain.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class WatchFilePathTest {

    @Test
    fun `token and name survive the path`() {
        val token = "r:Отчёт за май/№1.pdf"
        val path = WatchFilePath.build(token, "report.pdf")

        assertTrue(WatchFilePath.isWatchFile(path))
        assertEquals(token, WatchFilePath.tokenOf(path))
        assertEquals("report.pdf", File(path).name)
    }

    @Test
    fun `path collapsed by File is still a watch file`() {
        val collapsed = File(WatchFilePath.build("m:42", "a b.jpg")).path.replace('\\', '/')

        assertEquals("m:42", WatchFilePath.tokenOf(collapsed))
        assertEquals("m:42", WatchFilePath.tokenOf("/$collapsed"))
    }

    @Test
    fun `the watch resource itself and other schemes are not watch files`() {
        listOf(
            "wear://watch",
            "wear://watch/",
            "smb://watch/bTo0Mg/a.jpg",
            "/storage/wear/watch/a.jpg"
        ).forEach { path ->
            assertFalse(path, WatchFilePath.isWatchFile(path))
            assertNull(path, WatchFilePath.tokenOf(path))
        }
    }
}
