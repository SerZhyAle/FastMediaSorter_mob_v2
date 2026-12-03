package com.sza.fastmediasorter.ui.player.helpers

import com.sza.fastmediasorter.domain.model.PrefetchCacheMultiplier
import com.sza.fastmediasorter.ui.player.VideoPlayerManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PrefetchLoadControlFactoryTest {

    @Test
    fun `local audio fallback uses compact audio buffer profile`() {
        val buffer = PrefetchLoadControlFactory.legacyBufferDurations(
            useCloudDefaults = false,
            isAudio = true,
            useNetworkAudioDefaults = false,
        )

        assertEquals(VideoPlayerManager.AUDIO_MIN_BUFFER_MS, buffer.minMs)
        assertEquals(VideoPlayerManager.AUDIO_MAX_BUFFER_MS, buffer.maxMs)
        assertEquals(VideoPlayerManager.AUDIO_BUFFER_FOR_PLAYBACK_MS, buffer.playbackMs)
        assertEquals(VideoPlayerManager.AUDIO_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS, buffer.rebufferMs)
    }

    @Test
    fun `network audio fallback uses larger audio network profile`() {
        val buffer = PrefetchLoadControlFactory.legacyBufferDurations(
            useCloudDefaults = false,
            isAudio = true,
            useNetworkAudioDefaults = true,
        )

        assertEquals(VideoPlayerManager.AUDIO_NETWORK_MIN_BUFFER_MS, buffer.minMs)
        assertEquals(VideoPlayerManager.AUDIO_NETWORK_MAX_BUFFER_MS, buffer.maxMs)
        assertEquals(VideoPlayerManager.AUDIO_NETWORK_BUFFER_FOR_PLAYBACK_MS, buffer.playbackMs)
        assertEquals(VideoPlayerManager.AUDIO_NETWORK_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS, buffer.rebufferMs)
    }

    // S0772: heap-bounded video buffer cap.

    @Test
    fun `quest3 512MB heap caps video buffer at one eighth of heap`() {
        // Quest 3 / canonical emulator report maxHeapMb == 512 exactly (LOW tier).
        val cap = PrefetchLoadControlFactory.videoBufferCapBytesForHeap(maxHeapMb = 512)

        assertEquals(64 * 1024 * 1024, cap)
    }

    @Test
    fun `high heap device keeps unbounded time-priority default`() {
        // > 512 MB heap is not heap-constrained - no explicit byte cap, preserves prior behaviour.
        assertNull(PrefetchLoadControlFactory.videoBufferCapBytesForHeap(maxHeapMb = 513))
        assertNull(PrefetchLoadControlFactory.videoBufferCapBytesForHeap(maxHeapMb = 1024))
    }

    @Test
    fun `very small heap is clamped to the minimum cap`() {
        // 128 MB / 8 = 16 MB < 24 MB floor -> clamp up so the buffer can still hold playback start.
        val cap = PrefetchLoadControlFactory.videoBufferCapBytesForHeap(maxHeapMb = 128)

        assertEquals(24 * 1024 * 1024, cap)
    }

    @Test
    fun `large but still-constrained heap is clamped to the maximum cap`() {
        // A 512 MB-threshold boundary stays at 64 MB, but the ceiling guards any future widening.
        val cap = PrefetchLoadControlFactory.videoBufferCapBytesForHeap(maxHeapMb = 512)

        assertEquals(true, cap!! <= 96 * 1024 * 1024)
    }

    // "Video pre-cache size" multiplier on the per-protocol video defaults.

    private fun standardVideo() = PrefetchLoadControlFactory.legacyBufferDurations(
        useCloudDefaults = false,
        isAudio = false,
        useNetworkAudioDefaults = false,
    )

    private fun cloudVideo() = PrefetchLoadControlFactory.legacyBufferDurations(
        useCloudDefaults = true,
        isAudio = false,
        useNetworkAudioDefaults = false,
    )

    @Test
    fun `auto keeps today's defaults unchanged`() {
        val legacy = standardVideo()

        assertEquals(legacy, PrefetchLoadControlFactory.scaleForMultiplier(legacy, PrefetchCacheMultiplier.AUTO))
    }

    @Test
    fun `less halves min and max and clamps thresholds to the new min`() {
        val scaled = PrefetchLoadControlFactory.scaleForMultiplier(standardVideo(), PrefetchCacheMultiplier.LESS)

        assertEquals(VideoPlayerManager.MIN_BUFFER_MS / 2, scaled.minMs)
        assertEquals(VideoPlayerManager.MAX_BUFFER_MS / 2, scaled.maxMs)
        assertEquals(VideoPlayerManager.BUFFER_FOR_PLAYBACK_MS, scaled.playbackMs)
        assertEquals(scaled.minMs, scaled.rebufferMs)
    }

    @Test
    fun `less on cloud keeps every threshold within the new min`() {
        val scaled = PrefetchLoadControlFactory.scaleForMultiplier(cloudVideo(), PrefetchCacheMultiplier.LESS)

        assertEquals(true, scaled.playbackMs <= scaled.minMs)
        assertEquals(true, scaled.rebufferMs <= scaled.minMs)
        assertEquals(true, scaled.minMs <= scaled.maxMs)
    }

    @Test
    fun `more doubles min and max and keeps thresholds`() {
        val legacy = cloudVideo()
        val scaled = PrefetchLoadControlFactory.scaleForMultiplier(legacy, PrefetchCacheMultiplier.MORE)

        assertEquals(VideoPlayerManager.CLOUD_MIN_BUFFER_MS * 2, scaled.minMs)
        assertEquals(VideoPlayerManager.CLOUD_MAX_BUFFER_MS * 2, scaled.maxMs)
        assertEquals(legacy.playbackMs, scaled.playbackMs)
        assertEquals(legacy.rebufferMs, scaled.rebufferMs)
    }

    @Test
    fun `more on a high heap gets a quarter-heap byte cap up to 256MB`() {
        val more = PrefetchCacheMultiplier.MORE

        assertEquals(128 * 1024 * 1024, PrefetchLoadControlFactory.videoBufferCapBytesForHeap(512L + 1L, more))
        assertEquals(256 * 1024 * 1024, PrefetchLoadControlFactory.videoBufferCapBytesForHeap(4096L, more))
        assertNull(PrefetchLoadControlFactory.videoBufferCapBytesForHeap(4096L, PrefetchCacheMultiplier.AUTO))
        assertEquals(64 * 1024 * 1024, PrefetchLoadControlFactory.videoBufferCapBytesForHeap(512L, more))
    }
}