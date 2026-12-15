package com.sza.fastmediasorter.wear.ui.player.common

import android.net.Uri
import com.sza.fastmediasorter.wear.domain.model.SOURCE_ID_LOCAL
import com.sza.fastmediasorter.wear.domain.model.SOURCE_ID_STREAM
import com.sza.fastmediasorter.wear.domain.model.WearMediaFile
import com.sza.fastmediasorter.wear.domain.model.WearNowPlayingFileTarget
import com.sza.fastmediasorter.wear.domain.repository.SelectedMedia
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WearNowPlayingTargetResolverTest {

    private fun fakeUri(value: String): Uri = mockk {
        every { this@mockk.toString() } returns value
    }

    @Test
    fun `network audio selection preserves sourceId and streamUri`() {
        val uri = fakeUri("smb://192.168.1.5/Music/track.mp3")
        val file = WearMediaFile(1L, "track.mp3", uri, "audio/mpeg", 10L, 1L)
        val selected = SelectedMedia(
            file = file,
            isNetworkSource = true,
            streamUri = "smb://192.168.1.5/Music/track.mp3",
            sourceId = "nas-1"
        )

        val result = resolveNowPlayingFileTarget(file, selected, NOW_PLAYING_AUDIO_MIME)

        assertEquals(
            WearNowPlayingFileTarget(
                uri = "smb://192.168.1.5/Music/track.mp3",
                name = "track.mp3",
                mimeType = "audio/mpeg",
                sourceId = "nas-1"
            ),
            result
        )
    }

    @Test
    fun `local MediaStore file clears sourceId`() {
        val uri = fakeUri("content://media/external/video/media/42")
        val file = WearMediaFile(42L, "clip.mp4", uri, "video/mp4", 10L, 1L)

        val result = resolveNowPlayingFileTarget(file, selected = null, defaultMimeType = NOW_PLAYING_VIDEO_MIME)

        assertEquals(
            WearNowPlayingFileTarget(
                uri = "content://media/external/video/media/42",
                name = "clip.mp4",
                mimeType = "video/mp4",
                sourceId = null
            ),
            result
        )
    }

    @Test
    fun `background service override supplies network sourceId when selection is null`() {
        val uri = fakeUri("ftp://192.168.1.5/audio/song.flac")
        val file = WearMediaFile(7L, "song.flac", uri, null, 10L, 1L)

        val result = resolveNowPlayingFileTarget(
            mediaFile = file,
            selected = null,
            defaultMimeType = NOW_PLAYING_AUDIO_MIME,
            networkSourceIdOverride = "ftp-src"
        )

        assertEquals(
            WearNowPlayingFileTarget(
                uri = "ftp://192.168.1.5/audio/song.flac",
                name = "song.flac",
                mimeType = NOW_PLAYING_AUDIO_MIME,
                sourceId = "ftp-src"
            ),
            result
        )
    }

    @Test
    fun `octet-stream mimeType falls back to player default mimeType`() {
        val uri = fakeUri("file:///storage/emulated/0/Movies/video.mkv")
        val file = WearMediaFile(9L, "video.mkv", uri, "application/octet-stream", 10L, 1L)

        val result = resolveNowPlayingFileTarget(file, selected = null, defaultMimeType = NOW_PLAYING_VIDEO_MIME)

        assertEquals(NOW_PLAYING_VIDEO_MIME, result?.mimeType)
    }

    @Test
    fun `direct stream returns null even with media file present`() {
        val uri = fakeUri("https://radio.example/live")
        val file = WearMediaFile(11L, "Jazz FM", uri, "audio/*", 0L, 0L)
        val selected = SelectedMedia(
            file = file,
            isNetworkSource = true,
            streamUri = "https://radio.example/live",
            sourceId = SOURCE_ID_STREAM,
            isDirectStream = true
        )

        assertNull(resolveNowPlayingFileTarget(file, selected, NOW_PLAYING_AUDIO_MIME))
        assertNull(
            resolveNowPlayingFileTarget(
                mediaFile = file,
                selected = null,
                defaultMimeType = NOW_PLAYING_AUDIO_MIME,
                networkSourceIdOverride = SOURCE_ID_LOCAL,
                isDirectStream = true
            )
        )
    }
}
