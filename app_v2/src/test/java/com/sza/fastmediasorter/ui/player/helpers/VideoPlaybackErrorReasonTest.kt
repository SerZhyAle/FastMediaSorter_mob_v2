package com.sza.fastmediasorter.ui.player.helpers

import androidx.media3.common.PlaybackException
import com.sza.fastmediasorter.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoPlaybackErrorReasonTest {

    @Test
    fun `classifyPlaybackError maps decoder error 4003 to DECODER_UNAVAILABLE`() {
        val reason = VideoPlaybackErrorReason.classifyPlaybackError(
            errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
            isUnrecognizedInput = false,
        )
        assertEquals(VideoPlaybackErrorReason.DECODER_UNAVAILABLE, reason)
    }

    @Test
    fun `classifyPlaybackError maps decoder init failure to DECODER_UNAVAILABLE`() {
        val reason = VideoPlaybackErrorReason.classifyPlaybackError(
            errorCode = PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            isUnrecognizedInput = false,
        )
        assertEquals(VideoPlaybackErrorReason.DECODER_UNAVAILABLE, reason)
    }

    @Test
    fun `classifyPlaybackError maps unsupported format codes to UNSUPPORTED_FORMAT`() {
        assertEquals(
            VideoPlaybackErrorReason.UNSUPPORTED_FORMAT,
            VideoPlaybackErrorReason.classifyPlaybackError(
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                isUnrecognizedInput = false,
            ),
        )
        assertEquals(
            VideoPlaybackErrorReason.UNSUPPORTED_FORMAT,
            VideoPlaybackErrorReason.classifyPlaybackError(
                PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                isUnrecognizedInput = false,
            ),
        )
    }

    @Test
    fun `classifyPlaybackError maps malformed container and unrecognized input to MALFORMED_OR_CORRUPT`() {
        assertEquals(
            VideoPlaybackErrorReason.MALFORMED_OR_CORRUPT,
            VideoPlaybackErrorReason.classifyPlaybackError(
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                isUnrecognizedInput = false,
            ),
        )
        assertEquals(
            VideoPlaybackErrorReason.MALFORMED_OR_CORRUPT,
            VideoPlaybackErrorReason.classifyPlaybackError(
                PlaybackException.ERROR_CODE_UNSPECIFIED,
                isUnrecognizedInput = true,
            ),
        )
    }

    @Test
    fun `classifyPlaybackError maps other codes to GENERIC`() {
        val reason = VideoPlaybackErrorReason.classifyPlaybackError(
            errorCode = PlaybackException.ERROR_CODE_UNSPECIFIED,
            isUnrecognizedInput = false,
        )
        assertEquals(VideoPlaybackErrorReason.GENERIC, reason)
    }

    @Test
    fun `fromMediaPlayerExtra maps unsupported and malformed codes`() {
        assertEquals(
            VideoPlaybackErrorReason.UNSUPPORTED_FORMAT,
            VideoPlaybackErrorReason.fromMediaPlayerExtra(EXTRA_UNSUPPORTED),
        )
        assertEquals(
            VideoPlaybackErrorReason.MALFORMED_OR_CORRUPT,
            VideoPlaybackErrorReason.fromMediaPlayerExtra(EXTRA_MALFORMED),
        )
        assertEquals(
            VideoPlaybackErrorReason.GENERIC,
            VideoPlaybackErrorReason.fromMediaPlayerExtra(EXTRA_IO),
        )
    }

    @Test
    fun `messageResId uses network string for remote files and specific string for local`() {
        assertEquals(
            R.string.player_video_error_decoder,
            VideoPlaybackErrorReason.DECODER_UNAVAILABLE.messageResId(isLocalFile = true),
        )
        assertEquals(
            R.string.player_video_error_unsupported,
            VideoPlaybackErrorReason.UNSUPPORTED_FORMAT.messageResId(isLocalFile = true),
        )
        assertEquals(
            R.string.player_video_error_corrupt,
            VideoPlaybackErrorReason.MALFORMED_OR_CORRUPT.messageResId(isLocalFile = true),
        )
        assertEquals(
            R.string.player_video_error_generic,
            VideoPlaybackErrorReason.GENERIC.messageResId(isLocalFile = true),
        )
        assertEquals(
            R.string.player_video_error_network_unsupported,
            VideoPlaybackErrorReason.DECODER_UNAVAILABLE.messageResId(isLocalFile = false),
        )
    }

    @Test
    fun `isAudioPath distinguishes audio from video paths including SAF URIs`() {
        assertTrue(VideoPlaybackErrorReason.isAudioPath("/storage/emulated/0/Music/song.flac"))
        assertTrue(
            VideoPlaybackErrorReason.isAudioPath(
                "content://com.android.externalstorage.documents/" +
                    "tree/primary%3AMusic/document/primary%3AMusic%2Ftrack.MP3"
            )
        )
        assertFalse(VideoPlaybackErrorReason.isAudioPath("/storage/emulated/0/Movies/video_sample.mp4"))
        assertFalse(
            VideoPlaybackErrorReason.isAudioPath(
                "content://com.android.externalstorage.documents/document/primary%3Astest_video2.mov"
            )
        )
    }

    @Test
    fun `isLocalPlayablePath accepts filesystem and SAF URIs and rejects remote schemes`() {
        assertTrue(VideoPlaybackErrorReason.isLocalPlayablePath("/storage/emulated/0/video_sample.mp4"))
        assertTrue(
            VideoPlaybackErrorReason.isLocalPlayablePath(
                "content://com.android.externalstorage.documents/document/primary%3Avideo_sample.mp4"
            )
        )
        assertFalse(VideoPlaybackErrorReason.isLocalPlayablePath("smb://nas/movies/clip.mp4"))
        assertFalse(VideoPlaybackErrorReason.isLocalPlayablePath("sftp://host/clip.mp4"))
        assertFalse(VideoPlaybackErrorReason.isLocalPlayablePath("https://example.com/stream.m3u8"))
        assertFalse(VideoPlaybackErrorReason.isLocalPlayablePath("gdrive://file-id/clip.mp4"))
    }

    companion object {
        private const val EXTRA_UNSUPPORTED = -1010
        private const val EXTRA_MALFORMED = -1007
        private const val EXTRA_IO = -1004
    }
}
