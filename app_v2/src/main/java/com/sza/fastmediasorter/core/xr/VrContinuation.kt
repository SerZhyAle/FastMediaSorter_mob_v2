package com.sza.fastmediasorter.core.xr

import com.sza.fastmediasorter.core.constants.AppConstants
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.PlaybackOrderMode
import com.sza.fastmediasorter.domain.model.ResourceProfile
import java.io.Serializable

/**
 * How viewing goes on after the current file: what the flat player would do with it. The launch
 * carries it because the immersive session has no flat player left to ask.
 */
data class VrContinuation(
    val playbackOrder: PlaybackOrderMode = PlaybackOrderMode.LOOP_LIST,
    val slideshow: VrSlideshowSettings = VrSlideshowSettings(),
) : Serializable {
    companion object {
        private const val serialVersionUID: Long = 1L

        /** The continuation of an entry that has no live player: what is stored for its resource. */
        fun stored(
            playbackOrder: PlaybackOrderMode,
            resource: MediaResource?,
            settings: AppSettings,
        ): VrContinuation = VrContinuation(
            playbackOrder = playbackOrder,
            slideshow = VrSlideshowSettings(
                intervalMs = slideshowIntervalMs(
                    seconds = resource?.slideshowInterval ?: settings.slideshowInterval,
                    profile = resource?.profile,
                ),
                playVideosToEnd = settings.playToEndInSlideshow,
                skipVideos = settings.skipVideosInSlideshow,
                musicResourceId = settings.slideshowMusicResourceId.takeIf { settings.enableSlideshowBackgroundMusic },
            ),
        )

        /** Null for a media library: its files follow each other at their end, never on a timer. */
        fun slideshowIntervalMs(seconds: Int, profile: ResourceProfile?): Long? {
            val isLibrary = profile == ResourceProfile.AUDIO_LIBRARY || profile == ResourceProfile.VIDEO_LIBRARY
            val floored = seconds.coerceAtLeast(AppConstants.MIN_SLIDESHOW_INTERVAL_SECONDS)
            return (floored * MS_PER_SECOND).takeUnless { isLibrary }
        }

        private const val MS_PER_SECOND = 1_000L
    }
}

/**
 * The slideshow the immersive session keeps running, or starts when the viewer asks for one.
 *
 * @property intervalMs null when files never change on a timer.
 * @property musicResourceId null when no music plays beside the photos.
 */
data class VrSlideshowSettings(
    val running: Boolean = false,
    val intervalMs: Long? = AppConstants.DEFAULT_SLIDESHOW_INTERVAL_MS,
    val playVideosToEnd: Boolean = true,
    val skipVideos: Boolean = false,
    val musicResourceId: Long? = null,
) : Serializable {

    /** How long an item of [mediaType] stays, or null when it leaves at its own end. */
    fun timerFor(mediaType: VrMediaType): Long? {
        val leavesAtItsEnd = mediaType == VrMediaType.VIDEO && playVideosToEnd && !skipVideos
        return intervalMs.takeUnless { leavesAtItsEnd }
    }

    companion object {
        private const val serialVersionUID: Long = 1L
    }
}
