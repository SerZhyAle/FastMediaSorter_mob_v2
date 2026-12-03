package com.sza.fastmediasorter.domain.model.link

/** What a saved stream delivers instead of the requested [MediaQualityPreference]. */
sealed interface QualityFallback {

    /** Every rendition exceeds the requested ceiling; the saved one measures [shortSidePx]. */
    data class LargerVideo(val shortSidePx: Int) : QualityFallback

    /** Audio only was requested, but the stream has no separate audio. */
    data object VideoKept : QualityFallback

    companion object {
        // Coded heights are rounded up to a 16 px macroblock, so 1080p may report 1088.
        private const val CODED_SIZE_ALIGNMENT_PX = 16

        /** Null when the request was honoured; [savedVideoShortSidePx] is null for a file without video. */
        fun of(requested: MediaQualityPreference, savedVideoShortSidePx: Int?): QualityFallback? = when {
            savedVideoShortSidePx == null -> null
            requested.audioOnly -> VideoKept
            savedVideoShortSidePx - requested.maxResolutionPx >= CODED_SIZE_ALIGNMENT_PX ->
                LargerVideo(savedVideoShortSidePx)
            else -> null
        }
    }
}
