package com.sza.fastmediasorter.domain.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SidecarLyricsPathTest {

    @Test
    fun localAndNetworkPathsReplaceTheExtension() {
        assertEquals("/sdcard/Music/my.way.lrc", SidecarLyricsPath.resolve("/sdcard/Music/my.way.mp3"))
        assertEquals("smb://host/share/a/b.lrc", SidecarLyricsPath.resolve("smb://host/share/a/b.flac"))
        assertEquals("ftp://h.example/dir/noext.lrc", SidecarLyricsPath.resolve("ftp://h.example/dir/noext"))
    }

    @Test
    fun externalStorageDocumentKeepsTreeAndReencodesId() {
        val track = "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/" +
            "primary%3AMusic%2Ffrank%20sinatra.mp3"
        val expected = "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/" +
            "primary%3AMusic%2Ffrank%20sinatra.lrc"
        assertEquals(expected, SidecarLyricsPath.resolve(track))
    }

    @Test
    fun opaqueAddressesHaveNoSidecar() {
        assertNull(SidecarLyricsPath.resolve("content://media/external/audio/media/42"))
        assertNull(SidecarLyricsPath.resolve("cloud://google_drive/abc123"))
        assertNull(SidecarLyricsPath.resolve("https://radio.example/stream.mp3"))
    }
}
