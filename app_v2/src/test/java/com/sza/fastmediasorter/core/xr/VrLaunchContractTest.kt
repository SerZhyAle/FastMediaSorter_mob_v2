package com.sza.fastmediasorter.core.xr

import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VrLaunchContractTest {

    @Test
    fun fromRequest_preserves_video_snapshot() {
        val snapshot = PlayerStateSnapshot(
            videoPositionMs = 1234L,
            videoPlaybackSpeed = 1.25f,
            videoIsPlaying = true,
            videoVolume = 0.5f,
        )
        val request = StartVrPlaybackRequest(
            launchMode = VrLaunchMode.FILE_URI,
            fileUriString = "file:///sdcard/Movies/test.mp4",
            mediaType = VrMediaType.VIDEO,
            source = VrLaunchPoint.PLAYER_BADGE,
            snapshot = snapshot,
        )
        val input = VrLaunchInput.fromRequest(request)

        assertEquals(snapshot, input.snapshot)
        assertEquals(1234L, input.snapshot?.videoPositionMs)
        assertEquals(1.25f, input.snapshot?.videoPlaybackSpeed ?: 0f, 0.001f)
        assertTrue(input.snapshot?.videoIsPlaying == true)
        assertEquals(0.5f, input.snapshot?.videoVolume ?: 0f, 0.001f)
    }

    @Test
    fun playlist_factory_keeps_content_uris_and_real_display_titles() {
        val first = MediaFile(
            name = "clip_360_sbs.mp4",
            path = "content://com.android.externalstorage.documents/document/1",
            type = MediaType.VIDEO,
            size = 100L,
            createdDate = 0L,
        )
        val second = MediaFile(
            name = "pano_180_ou.jpg",
            path = "content://com.android.externalstorage.documents/document/2",
            type = MediaType.IMAGE,
            size = 50L,
            createdDate = 0L,
        )

        val (entries, index) = VrLaunchPlaylistFactory.build(listOf(first, second), second)

        assertEquals(2, entries.size)
        assertEquals(1, index)
        assertEquals("clip_360_sbs.mp4", entries[0].displayTitle)
        assertEquals("pano_180_ou.jpg", entries[1].displayTitle)
        assertTrue(entries[0].fileUriString.startsWith("content://"))
    }
}