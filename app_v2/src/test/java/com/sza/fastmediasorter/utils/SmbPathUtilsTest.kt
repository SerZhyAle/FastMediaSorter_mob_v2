package com.sza.fastmediasorter.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class SmbPathUtilsTest {

    @Test
    fun `share url leaves the default port out`() {
        assertEquals("smb://srv/share", SmbPathUtils.buildShareUrl("srv", "share", 445))
    }

    @Test
    fun `share url keeps a custom port through parsing`() {
        val url = SmbPathUtils.buildShareUrl("srv", "share/sub", 4445)

        assertEquals("smb://srv:4445/share/sub", url)
        val parsed = requireNotNull(SmbPathUtils.parseSmbPath(url))
        assertEquals(4445, parsed.connectionInfo.port)
        assertEquals("share", parsed.connectionInfo.shareName)
        assertEquals("sub", parsed.remotePath)
    }
}
