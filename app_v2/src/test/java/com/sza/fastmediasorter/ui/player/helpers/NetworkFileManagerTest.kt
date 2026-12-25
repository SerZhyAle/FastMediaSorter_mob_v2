package com.sza.fastmediasorter.ui.player.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NetworkFileManagerTest {

    @Test
    fun `resolveLocalPath returns absolute path unchanged`() {
        assertEquals(
            "/sdcard/Download/note.txt",
            NetworkFileManager.resolveLocalPath("/sdcard/Download/note.txt"),
        )
    }

    @Test
    fun `resolveLocalPath resolves standard file uri`() {
        assertEquals(
            "/sdcard/Download/FMS_EdgeCases/ro/readonly_note.txt",
            NetworkFileManager.resolveLocalPath("file:///sdcard/Download/FMS_EdgeCases/ro/readonly_note.txt"),
        )
        assertEquals(
            "/system/etc/hosts",
            NetworkFileManager.resolveLocalPath("file:///system/etc/hosts"),
        )
    }

    @Test
    fun `resolveLocalPath resolves localhost authority and uppercase scheme`() {
        assertEquals(
            "/sdcard/Download/doc.pdf",
            NetworkFileManager.resolveLocalPath("file://localhost/sdcard/Download/doc.pdf"),
        )
        assertEquals(
            "/sdcard/Download/doc.pdf",
            NetworkFileManager.resolveLocalPath("FILE:///sdcard/Download/doc.pdf"),
        )
    }

    @Test
    fun `resolveLocalPath decodes percent-encoded characters and strips query and fragment`() {
        assertEquals(
            "/sdcard/My Files/note #1.txt",
            NetworkFileManager.resolveLocalPath("file:///sdcard/My%20Files/note%20%231.txt?v=1#top"),
        )
    }

    @Test
    fun `resolveLocalPath handles unencoded spaces via fallback`() {
        assertEquals(
            "/sdcard/My Files/note.txt",
            NetworkFileManager.resolveLocalPath("file:///sdcard/My Files/note.txt?raw=1#end"),
        )
    }

    @Test
    fun `resolveLocalPath rejects remote authority and non-file schemes`() {
        assertNull(NetworkFileManager.resolveLocalPath("file://example.com/share/note.txt"))
        assertNull(NetworkFileManager.resolveLocalPath("content://com.android.providers.downloads/document/1"))
        assertNull(NetworkFileManager.resolveLocalPath("http://example.com/note.txt"))
        assertNull(NetworkFileManager.resolveLocalPath("smb://server/share/note.txt"))
        assertNull(NetworkFileManager.resolveLocalPath("ftp://server/note.txt"))
        assertNull(NetworkFileManager.resolveLocalPath("file://"))
    }
}
