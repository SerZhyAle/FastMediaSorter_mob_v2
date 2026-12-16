package com.sza.fastmediasorter.core.xr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * S1218: the table that tells a live channel apart from a local file. Strategic §7 names surviving
 * file assumptions as the risk whose consequence is a blank quad, and this decision is the single
 * place the two kinds are separated.
 */
class VrLaunchUriValidatorTest {

    @Test
    fun `local file uri is accepted for a local source`() {
        assertNull(validateVideoLaunchUri("file:///sdcard/Movies/a.mp4", VrLaunchSourceKind.LOCAL_FILE))
    }

    @Test
    fun `network address is refused for a local source`() {
        assertEquals(
            VrLaunchUnavailableReason.InvalidUri,
            validateVideoLaunchUri("https://cdn.example/live.m3u8", VrLaunchSourceKind.LOCAL_FILE),
        )
    }

    @Test
    fun `hls address is accepted for a network source`() {
        assertNull(
            validateVideoLaunchUri("https://cdn.example/live.m3u8", VrLaunchSourceKind.NETWORK_STREAM)
        )
    }

    @Test
    fun `dash address over plain http is accepted for a network source`() {
        assertNull(
            validateVideoLaunchUri("http://cdn.example/manifest.mpd", VrLaunchSourceKind.NETWORK_STREAM)
        )
    }

    @Test
    fun `rtsp address is not yet supported rather than invalid`() {
        assertEquals(
            VrLaunchUnavailableReason.NotYetSupported,
            validateVideoLaunchUri("rtsp://cam.example/stream", VrLaunchSourceKind.NETWORK_STREAM),
        )
    }

    @Test
    fun `file uri is refused for a network source`() {
        assertEquals(
            VrLaunchUnavailableReason.InvalidUri,
            validateVideoLaunchUri("file:///sdcard/Movies/a.mp4", VrLaunchSourceKind.NETWORK_STREAM),
        )
    }

    @Test
    fun `content uri is accepted for a local source`() {
        assertNull(
            validateVideoLaunchUri(
                "content://com.android.externalstorage.documents/tree/primary%3AMovies/document/1",
                VrLaunchSourceKind.LOCAL_FILE,
            )
        )
    }

    @Test
    fun `smb sftp ftp and cloud uris are refused for a local source`() {
        val unsupported = listOf(
            "smb://nas/share/movie.mp4",
            "sftp://host/media/movie.mp4",
            "ftp://host/media/movie.mp4",
            "cloud://gdrive/file123",
        )
        unsupported.forEach { uri ->
            assertEquals(
                "expected InvalidUri for $uri",
                VrLaunchUnavailableReason.InvalidUri,
                validateVideoLaunchUri(uri, VrLaunchSourceKind.LOCAL_FILE),
            )
        }
    }
}
