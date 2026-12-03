package com.sza.fastmediasorter.domain.streams

import org.junit.Assert.assertEquals
import org.junit.Test

class StreamAddressSchemesTest {

    @Test
    fun `web schemes are recognized in any case`() {
        listOf("http://h/a", "HTTP://h/a", "Https://h/a", "HTTPS://h/a").forEach { address ->
            assertEquals(address, true, StreamAddressSchemes.isHttp(address))
            assertEquals(address, false, StreamAddressSchemes.isRtsp(address))
            assertEquals(address, true, StreamAddressSchemes.isStream(address))
        }
    }

    @Test
    fun `rtsp is recognized in any case`() {
        listOf("rtsp://h/a", "RTSP://h/a", "Rtsp://h/a").forEach { address ->
            assertEquals(address, true, StreamAddressSchemes.isRtsp(address))
            assertEquals(address, false, StreamAddressSchemes.isHttp(address))
            assertEquals(address, true, StreamAddressSchemes.isStream(address))
        }
    }

    @Test
    fun `a local path and another scheme are no stream`() {
        listOf("/storage/emulated/0/a.mp4", "ftp://h/a", "FTP://h/a", "httpd/a").forEach { address ->
            assertEquals(address, false, StreamAddressSchemes.isStream(address))
        }
    }
}
