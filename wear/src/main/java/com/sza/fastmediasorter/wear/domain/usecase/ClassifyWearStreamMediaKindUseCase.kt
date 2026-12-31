package com.sza.fastmediasorter.wear.domain.usecase

import com.sza.streams.catalog.StreamMediaKindClassifier
import javax.inject.Inject

/**
 * S1708: Scheme/kind classification for stream sources on Wear OS, by the rules the phone uses.
 */
class ClassifyWearStreamMediaKindUseCase @Inject constructor() {

    private val classifier = StreamMediaKindClassifier()

    fun isSupportedScheme(url: String): Boolean = classifier.isSupportedScheme(url)

    /**
     * Returns RTSP / VIDEO / AUDIO. RTSP wins on scheme; a known video/HLS/DASH extension yields
     * VIDEO; otherwise AUDIO is the radio default.
     */
    fun classify(url: String): String = classifier.classify(url)

    /**
     * S3374 (STREAM-BANK 2.1 item M): a declared kind this watch does not act on degrades to the URL
     * classifier exactly as a blank one does, so no unrecognised value reaches a player choice.
     */
    fun resolve(declared: String, url: String): String = classifier.resolve(declared, url)

    companion object {
        const val RTSP = StreamMediaKindClassifier.RTSP
        const val VIDEO = StreamMediaKindClassifier.VIDEO
        const val AUDIO = StreamMediaKindClassifier.AUDIO
    }
}
