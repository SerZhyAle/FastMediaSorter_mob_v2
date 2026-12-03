package com.sza.fastmediasorter.data.link.streaming

import android.net.Uri
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import com.sza.fastmediasorter.domain.usecase.link.streaming.PipelineOutcome
import com.sza.fastmediasorter.domain.usecase.link.streaming.StreamRefusal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HlsRefusalTest {

    private fun refusal(body: String): PipelineOutcome? {
        val text = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n$body"
        val playlist = HlsPlaylistParser().parse(Uri.parse("https://cdn/media.m3u8"), text.byteInputStream())
        return hlsRefusal(playlist as HlsMediaPlaylist)
    }

    @Test
    fun `a finished playlist is accepted`() {
        assertNull(refusal("#EXTINF:6,\nseg0.ts\n#EXT-X-ENDLIST\n"))
    }

    @Test
    fun `a playlist without an end tag is live`() {
        assertEquals(PipelineOutcome.Refused(StreamRefusal.LIVE), refusal("#EXTINF:6,\nseg0.ts\n"))
    }

    @Test
    fun `encrypted segments are protected content`() {
        val body = "#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"\n#EXTINF:6,\nseg0.ts\n#EXT-X-ENDLIST\n"
        assertEquals(PipelineOutcome.DrmBlocked, refusal(body))
    }
}
