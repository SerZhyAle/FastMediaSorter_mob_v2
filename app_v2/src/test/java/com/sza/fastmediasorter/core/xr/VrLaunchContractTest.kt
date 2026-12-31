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
            continuation = VrContinuation(slideshow = VrSlideshowSettings(running = true)),
        )
        val input = VrLaunchInput.fromRequest(request)

        assertEquals(snapshot, input.snapshot)
        assertEquals(request.continuation, input.continuation)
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
        assertEquals(listOf(first.path, second.path), entries.map { it.sourcePath })
    }

    @Test
    fun fromRequest_keeps_the_panel_return_a_player_launch_asks_for() {
        val request = StartVrPlaybackRequest(
            launchMode = VrLaunchMode.FILE_URI,
            fileUriString = "file:///sdcard/Movies/test.mp4",
            mediaType = VrMediaType.VIDEO,
            source = VrLaunchPoint.PLAYER_BADGE,
            deliveryMode = VrLaunchDeliveryMode.LEGACY_PANEL_RETURN,
        )

        assertEquals(VrLaunchDeliveryMode.LEGACY_PANEL_RETURN, VrLaunchInput.fromRequest(request).deliveryMode)
        assertEquals(
            VrLaunchDeliveryMode.ACTIVITY_RESULT,
            VrLaunchInput.fromRequest(request.copy(deliveryMode = VrLaunchDeliveryMode.ACTIVITY_RESULT)).deliveryMode,
        )
    }

    @Test
    fun snapshot_describes_its_own_file_whatever_the_scheme() {
        val snapshot = PlayerStateSnapshot(fileUriString = "file:///sdcard/Movies/first.mp4")

        assertTrue(snapshot.describesSource("file:///sdcard/Movies/first.mp4"))
        assertTrue(snapshot.describesSource("/sdcard/Movies/first.mp4"))
    }

    @Test
    fun snapshot_does_not_describe_a_neighbour_or_a_snapshot_without_file() {
        val snapshot = PlayerStateSnapshot(fileUriString = "file:///sdcard/Movies/first.mp4")

        assertTrue(!snapshot.describesSource("file:///sdcard/Movies/second.mp4"))
        assertTrue(!PlayerStateSnapshot().describesSource("file:///sdcard/Movies/first.mp4"))
    }
}