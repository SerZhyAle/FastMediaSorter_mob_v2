package com.sza.fastmediasorter.ui.player.helpers

import com.sza.fastmediasorter.core.xr.VrContinuation
import com.sza.fastmediasorter.core.xr.VrSlideshowSettings
import com.sza.fastmediasorter.ui.player.PlayerViewModel
import java.util.concurrent.TimeUnit

/** What this player would do next, for the immersive session that takes over from it. */
internal fun PlayerViewModel.PlayerState.toVrContinuation(): VrContinuation = VrContinuation(
    playbackOrder = playbackOrderMode,
    slideshow = VrSlideshowSettings(
        // A paused show stays paused in the headset; the viewer starts it again with PLAY.
        running = isSlideShowActive && !isPaused,
        intervalMs = VrContinuation.slideshowIntervalMs(
            seconds = TimeUnit.MILLISECONDS.toSeconds(slideShowInterval).toInt(),
            profile = resource?.profile,
        ),
        playVideosToEnd = playToEndInSlideshow,
        skipVideos = skipVideosInSlideshow,
        musicResourceId = slideshowMusicResourceId.takeIf { enableSlideshowBackgroundMusic },
    ),
)
